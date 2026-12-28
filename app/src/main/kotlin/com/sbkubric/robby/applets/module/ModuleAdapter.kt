package com.sbkubric.robby.applets.module

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.sbkubric.robby.applets.call.TelephonyCallState
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge
import com.sbkubric.robby.core.bridge.ReverseSession.Target
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Keeps one channel to the configured HFP device: Bluetooth SPP, opened by the phone while the headset is connected. */
@SuppressLint("MissingPermission") // Runtime checks on the supervisor and before connecting/answering.
class ModuleAdapter internal constructor(
    context: Context, private val address: String, private val listener: Listener, private val tuning: ModuleTuning,
    /** Null: the channels offer no updates. */
    private val firmware: ModuleFirmware?,
) : AutoCloseable {
    constructor(context: Context, address: String, listener: Listener, tuning: ModuleTuning) : this(context, address, listener, tuning, null)

    /** Callbacks run on the link worker. Post events to the bridge owner; do not block this worker. */
    interface Listener {
        /** False is repeated after every failed attempt: [problem] may have changed. [channel]: see [readyChannel]. */
        fun onReady(ready: Boolean, channel: Long)
        /** Once: the module's firmware does not know the window, so the channel works with the first one. */
        fun onWindowRefused()
        fun onEvent(event: CallBridge.Event)
        fun onMediaReady(callId: Long, ready: Boolean)
        fun onAudioStarted(callId: Long, started: Boolean)
        /** The frames of one record. [slot]: number of the first one, 20 ms each, since the start of the call's audio. */
        fun onPcm(callId: Long, slot: Long, pcm: ByteArray)
        fun pollPcm(callId: Long): ByteArray?
        fun mayAnswer(callId: Long): Boolean
        /** Whether an update may still begin on this owner's channel. It must not wait: a lock is held. */
        fun mayUpdate(): Boolean
        /** Whether the number of this call may still leave. */
        fun mayDial(callId: Long, channel: Long): Boolean = false
        /** Counters of this call's audio, or null once it is over. */
        fun audioCounters(callId: Long): BridgeAudioCounters?

        // What the adapter really calls. A call from the phone has a number of its own on each channel, see [readyChannel].
        fun onEvent(event: CallBridge.Event, channel: Long) = onEvent(event)
        fun onMediaReady(callId: Long, ready: Boolean, channel: Long) = onMediaReady(callId, ready)
        fun onAudioStarted(callId: Long, started: Boolean, channel: Long) = onAudioStarted(callId, started)
        fun onPcm(callId: Long, slot: Long, pcm: ByteArray, channel: Long) = onPcm(callId, slot, pcm)
        fun pollPcm(callId: Long, channel: Long): ByteArray? = pollPcm(callId)
    }

    private val app = context.applicationContext ?: context
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val supervisor = ScheduledThreadPoolExecutor(1) { work ->
        Thread(work, "Robby module supervisor").apply { isDaemon = true }
    }.apply { setExecuteExistingDelayedTasksAfterShutdownPolicy(false) }
    private val headset = AtomicReference<BluetoothHeadset?>()
    @Volatile private var profileUsable = false
    @Volatile private var attempt: Attempt? = null
    private var bluetooth: BluetoothAdapter? = null // Supervisor only.
    private var receiverRegistered = false
    private var profileRequested = false
    private var channels = 0L
    private val release = ChannelRelease(RELEASE_LIMIT_MS)
    private val calls = TelephonyCallState(app)
    private val health = ModuleHealth()
    private val bindingLock = Any()
    private var latestBoundId = 0L
    private var latestBoundLink: Any? = null

    val isReady: Boolean get() = readyChannel != null

    /** Channels are numbered from 1 in the order they were opened; null while there is none to use. */
    val readyChannel: Long? get() = attempt?.takeIf { !closed.get() && it.readyLink() != null }?.channel

    /** Why the module is not ready, if it is known. */
    val problem: ModuleClosure? get() = health.problem

    fun start() {
        if (!ADDRESS.matches(address) || closed.get() || !started.compareAndSet(false, true)) return
        firmware?.updates?.chosen(address)
        try {
            supervisor.scheduleWithFixedDelay(::tick, 0, 250, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // close() won the race.
        }
    }

    @JvmOverloads
    fun bind(callId: Long, phoneIdle: Long = Long.MIN_VALUE): Boolean = synchronized(bindingLock) {
        if (closed.get() || callId <= 0 || callId < latestBoundId) return false
        val link = attempt?.readyLink() ?: return false
        if (callId == latestBoundId && link.identity !== latestBoundLink) return false
        if (!link.bind(callId, phoneIdle)) return false
        latestBoundId = callId
        latestBoundLink = link.identity
        true
    }

    /** See [ModuleLink.bindOutgoing]: these numbers begin anew with each channel, so everything about them names it. */
    fun bindOutgoing(): Target? {
        val current = attempt?.takeUnless { closed.get() } ?: return null
        return current.readyLink()?.bindOutgoing()?.let { Target(current.channel, it) }
    }

    private fun link(channel: Long): ModuleLink? = attempt?.takeIf { it.channel == channel }?.link

    fun release(target: Target) { link(target.channel)?.release(target.sid) }

    /** Without a look at [isReady]: the link knows better what it can still take. If there is none, its channel is closed. */
    fun dispatch(effect: CallBridge.Effect, channel: Long): Boolean = link(channel)?.dispatch(effect) == true

    fun quiet(): Boolean = attempt?.readyLink()?.quiet() == true

    fun holdsBack(channel: Long, deadline: Long): Boolean = link(channel)?.holdsBack(deadline) == true

    fun release(callId: Long) {
        attempt?.link?.release(callId)
    }

    fun dispatch(effect: CallBridge.Effect): Boolean =
        !closed.get() && attempt?.readyLink()?.dispatch(effect) == true

    suspend fun awaitGsmDrain() { attempt?.readyLink()?.awaitGsmDrain() }

    /** Does not wait: see [awaitReleased]. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        attempt?.life?.stop()
        supervisor.execute {
            val last = attempt
            try {
                last?.cancel()
                synchronized(bindingLock) { latestBoundLink = null }
                val registered = receiverRegistered
                release.run(last?.life) {
                    if (registered) runCatching { app.unregisterReceiver(bluetoothChanged) }
                    headset.getAndSet(null)?.let { closeHeadset(it) }
                }
                attempt = null
            } finally {
                supervisor.shutdown()
            }
        }
    }

    /** After [close]: false if the module's only channel is not free for someone else in time; then see [released]. */
    suspend fun awaitReleased(): Boolean = release.await()
    val released: StateFlow<Boolean> get() = release.done

    private fun tick() {
        if (closed.get()) return
        try {
            if (!hasPermission()) {
                attempt?.cancel()
                return
            }
            observePlatform()
            val adapter = bluetooth ?: return
            val selected = if (adapter.isEnabled && profileUsable) adapter.getRemoteDevice(address) else null
            val device = selected?.takeIf(::hasHfp)
            // Without the profile's proxy nothing is known about the headset, so nothing has changed either.
            if (device == null && (!adapter.isEnabled || profileUsable)) firmware?.updates?.headsetLost(address)
            val now = SystemClock.elapsedRealtime()
            val current = attempt
            if (current != null) {
                val ends = current.life.stopped || device == null || (!current.connected && now >= current.connectDeadline)
                if (current.life.over || ends && current.finish(now)) attempt = null
                else if (!ends && current.readyLink()?.quiet() == true) {
                    firmware?.let { it.updates.probe(address, now, it.calm) { current.life.stop() } }
                }
                return
            }
            if (device == null || !health.mayOpen(now) || closed.get()) return
            val next = Attempt(++channels, device, now + 12_000)
            attempt = next
            thread(isDaemon = true, name = "Robby module link") { next.run() }
        } catch (_: RuntimeException) {
            // Service/permission changes may race any platform call. Revoke rather than proceed.
            attempt?.cancel()
        }
    }

    /** Without the permission to know, which the call trigger needs as well, the phone counts as idle. */
    private fun phoneIdle(): Boolean = calls.callState().let { it == null || it == CallState.IDLE }

    private fun hasPermission(): Boolean =
        app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasHfp(device: BluetoothDevice): Boolean = profileUsable && device.bondState == BluetoothDevice.BOND_BONDED &&
        headset.get()?.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED

    private fun observePlatform() {
        val adapter = bluetooth ?: app.getSystemService(BluetoothManager::class.java)?.adapter?.also { bluetooth = it }
        if (adapter != null && !receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            // Bluetooth broadcasts can originate outside the system UID. This receiver only
            // revokes; it cannot grant permission or choose a peer based on an Intent.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(bluetoothChanged, filter, Manifest.permission.BLUETOOTH_CONNECT, null, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(bluetoothChanged, filter, Manifest.permission.BLUETOOTH_CONNECT, null)
            }
            receiverRegistered = true
        }
        if (adapter != null && adapter.isEnabled && !profileRequested) {
            profileRequested = adapter.getProfileProxy(app, profileListener, BluetoothProfile.HEADSET)
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HEADSET || proxy !is BluetoothHeadset) return
            headset.set(proxy)
            profileUsable = true
            if (closed.get() && headset.compareAndSet(proxy, null)) {
                thread(isDaemon = true, name = "Robby module profile close") { closeHeadset(proxy) }
            }
        }
        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HEADSET) {
                profileUsable = false
                attempt?.life?.stop()
            }
        }
    }

    private fun closeHeadset(proxy: BluetoothHeadset) {
        runCatching { app.getSystemService(BluetoothManager::class.java)?.adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
    }

    private val bluetoothChanged = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            // It may connect again before the next tick could notice.
            if (intent.action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED &&
                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.address == address
            ) firmware?.updates?.headsetLost(address)
            val current = attempt ?: return
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) != BluetoothAdapter.STATE_ON) current.life.stop()
                return
            }
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (device != current.device) return
            when (intent.action) {
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ->
                    if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED) current.life.stop()
                BluetoothDevice.ACTION_BOND_STATE_CHANGED ->
                    if (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) != BluetoothDevice.BOND_BONDED) current.life.stop()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> current.life.stop()
            }
        }
    }

    private inner class Attempt(val channel: Long, val device: BluetoothDevice, val connectDeadline: Long) {
        val life = ChannelLife {
            // Whatever has become of the attempt's threads, an update does not keep the line without a channel.
            lastLink?.transportClosed() ?: updates?.closed(SystemClock.elapsedRealtime())
        }
        private val idleAtStart = phoneIdle()
        private val window = health.window(tuning.window)
        private val updates = firmware?.let {
            it.updates.open(address, extended = it.updates.offers(address, it.calm), SystemClock.elapsedRealtime()) {
                lastLink?.updateExpired()
            }
        }
        @Volatile var link: ModuleLink? = null
            private set
        @Volatile private var lastLink: ModuleLink? = null // Stays when [link] is let go.
        @Volatile var connected = false
            private set
        private var explained = false // Link worker only.
        private var stuckTold = false // Supervisor only.

        // Doze ignores it unless the app is exempt from battery optimisation; the call settings insist on that.
        private val processor = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Robby:module").apply { setReferenceCounted(false) }

        private fun trusted() = !closed.get() && !life.stopped
        private fun allowed() = trusted() && hasPermission() && hasHfp(device)
        fun readyLink(): ModuleLink? = link?.takeIf { trusted() && it.isReady }
        fun cancel() {
            life.stop()
            link?.close()
            life.closeTransport()
        }

        fun run() = life.run(::serve, ::release, ::tellLoss)
        private fun tellLoss() { if (!closed.get()) listener.onReady(false, channel) }

        /** On the supervisor, at every tick from the moment the attempt has to end. True: the next one may begin. */
        fun finish(now: Long): Boolean {
            cancel()
            when (life.finish(now, RELEASE_LIMIT_MS)) {
                ChannelLife.End.WAIT -> return false
                ChannelLife.End.OVER -> return true
                ChannelLife.End.ABANDONED -> {
                    health.closed(ModuleClosure.NOT_OPENED, greeted = false, now)
                    tellLoss()
                    return true
                }
                ChannelLife.End.STUCK -> {
                    if (!stuckTold) {
                        stuckTold = true
                        health.stuck()
                        tellLoss()
                    }
                    return false
                }
            }
        }

        private fun serve() {
            try {
                if (!allowed()) return explain(ModuleClosure.HEADSET_LOST, greeted = false)
                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                if (!life.open(socket::close, probe = { socket.inputStream.available() }, connect = socket::connect)) return
                connected = true
                if (!allowed()) return explain(ModuleClosure.HEADSET_LOST, greeted = false)
                lateinit var opened: ModuleLink
                opened = ModuleLink(
                    socket.inputStream, socket.outputStream, closeTransport = life::closeTransport, clock = SystemClock::elapsedRealtime,
                    onReady = { ready ->
                        life.report {
                            if (ready && health.ready()) listener.onWindowRefused()
                            listener.onReady(ready, channel)
                        }
                    },
                    onEvent = { event -> life.report { listener.onEvent(event, channel) } },
                    mayAnswer = { id -> allowed() && listener.mayAnswer(id) },
                    trusted = ::trusted,
                    onMediaReady = { id, ready -> life.report { listener.onMediaReady(id, ready, channel) } },
                    onAudioStarted = { id, started -> life.report { listener.onAudioStarted(id, started, channel) } },
                    onPcm = { id, slot, pcm -> life.report { listener.onPcm(id, slot, pcm, channel) } },
                    pollPcm = { id -> listener.pollPcm(id, channel) },
                    mayHangup = ::allowed,
                    audioCounters = listener::audioCounters,
                    onClosed = { reason -> explain(reason, opened.greeted) },
                    keepAwake = ::keepAwake,
                    window = window,
                    toGsm = tuning::toGsm,
                    prepareThread = { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } },
                    firmware = updates,
                    phoneCalm = { firmware?.calm?.invoke() == true },
                    mayUpdate = { trusted() && listener.mayUpdate() },
                    mayDial = { id -> allowed() && listener.mayDial(id, channel) },
                )
                lastLink = opened
                link = opened
                opened.serve()
            } catch (_: IOException) {
                // No settings, device addresses, CLIP or audio in logs.
            } catch (_: RuntimeException) {
                // A permission change, removed device or shutting-down Android service aborts the attempt.
            }
        }

        private fun release() {
            if (!explained) explain(ModuleClosure.NOT_OPENED, greeted = false)
            cancel()
            link = null
        }

        private fun explain(reason: ModuleClosure, greeted: Boolean) {
            explained = true
            val headsetKept = !life.stopped && runCatching { hasHfp(device) }.getOrDefault(false)
            life.report {
                val offerRefused = health.closed(
                    reason, greeted, SystemClock.elapsedRealtime(), idleAtStart && phoneIdle(), window,
                    extended = updates?.extended == true, headsetKept,
                )
                if (offerRefused) firmware?.updates?.refused(address)
            }
        }

        /** The link renews it with every ping, so a lost release cannot drain the battery. */
        private fun keepAwake(on: Boolean) {
            if (on) processor.acquire(WAKE_LIMIT_MS) else if (processor.isHeld) processor.release()
        }
    }

    private companion object {
        val ADDRESS = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        const val WAKE_LIMIT_MS = 30_000L
        const val RELEASE_LIMIT_MS = 5_000L
    }
}
