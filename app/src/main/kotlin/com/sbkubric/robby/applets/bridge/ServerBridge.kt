package com.sbkubric.robby.applets.bridge

import android.content.Context
import android.os.SystemClock
import com.sbkubric.robby.applets.module.ModuleAdapter
import com.sbkubric.robby.applets.module.ModuleFirmware
import com.sbkubric.robby.applets.module.ModuleTuning
import com.sbkubric.robby.applets.sip.SipAdapter
import com.sbkubric.robby.applets.sip.SipConfig
import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applets.BuiltInApplets
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.applets.LiveCall
import com.sbkubric.robby.core.applets.SipApplet
import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.BridgeSession
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.bridge.ReverseSession.Target
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.bridge.SipEnd
import com.sbkubric.robby.core.engine.Event as TriggerEvent
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialWire
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Owns exactly one registration and one external module for the lifetime of an enabled configuration. */
internal class ServerBridge private constructor(
    context: Context,
    private val config: CallSettings,
    private val configured: () -> Boolean,
    private val isCurrent: (LiveCall) -> Boolean,
    private val publish: (CallStatus) -> Unit,
    private val complete: (Run) -> Unit,
    private val windowRefused: () -> Unit,
    tuning: ModuleTuning,
    private val firmware: ModuleFirmware,
    handleSipEvent: suspend (TriggerEvent) -> List<Run>,
    record: suspend (Run) -> Run,
    trust: File,
) : RunningBridge, ModuleAdapter.Listener, SipAdapter.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = Channel<() -> Unit>(Channel.UNLIMITED)
    private val directory = SipDirectory(config.accounts)
    private val sip = SipAdapter.pjsua2(SipConfig(trust, config.sipPassword), this, directory, config.dialRules, { !closed && configured() }, record)
    private val updates = BridgeUpdates(firmware.updates, firmware.view, configured)
    private val module = ModuleAdapter(context, config.address, this, tuning, firmware)
    private val moduleLeg = ModuleLeg(module::dispatch, { module.isReady }, { module.problem })
    private val lastPhoneIdle = AtomicLong(Long.MIN_VALUE)
    private val session = BridgeSession(
        directory, config.timeoutSeconds * 1_000L, SystemClock::elapsedRealtime,
        { !closed && configured() && isCurrent(it) }, { sip.isRegistered }, sip::isUsable, { module.isReady }, ::bind, module::release,
        sip::dispatch, moduleLeg::send, ::schedule, { finish(moduleLeg.describe(it)) },
    )
    private val reverse = ServerBridgeReverse(
        scope, events,
        object : ReverseModule {
            override val ready get() = module.isReady
            override fun quiet() = module.quiet()
            override fun bind() = module.bindOutgoing()
            override fun release(target: Target) = module.release(target)
            override fun dispatch(channel: Long, effect: Effect) = module.dispatch(effect, channel)
            override fun holdsBack(channel: Long, deadline: Long) = module.holdsBack(channel, deadline)
        },
        object : ReverseSip {
            override fun reply(dialog: SipDialog, sid: Long?, status: Int) = sip.replyIncoming(dialog, sid, status)
            override fun close(dialog: SipDialog) { sip.closeIncoming(dialog) }
            override fun isLive(dialog: SipDialog) = sip.isIncomingLive(dialog)
            override fun dispatch(effect: Effect) = sip.dispatch(effect)
        },
        firmware.updates, ReverseRights(directory::canCallViaSim, config.dialRules::normalize, config.dialRules::allows),
        { !closed && configured() }, firmware.calm, SystemClock::elapsedRealtime, handleSipEvent, record, complete,
    )
    private var pending: Run? = null
    private var holder = 0L // The last run that has asked for the line.
    private var newestCall = 0L
    @Volatile private var closed = false

    override fun phoneIdle(atMillis: Long) { lastPhoneIdle.accumulateAndGet(atMillis, ::maxOf) }

    private fun bind(callId: Long): Boolean = module.bind(callId, lastPhoneIdle.get())

    /** Every accepted run ends here; the line is free for an update as far as this run is concerned. */
    private fun finish(run: Run) {
        firmware.updates.bridgeOver(run.id)
        complete(run)
    }

    private fun start() {
        scope.launch { firmware.view.collect { readiness { false } } }
        scope.launch {
            for (event in events) {
                try {
                    event()
                } catch (_: Exception) {
                    session.cancel()
                    reverse.session.cancel()
                    publish(CallStatus(problem = "Ошибка обработки звонка."))
                }
            }
        }
        check(sip.start())
        module.start() // Last: a bridge that has failed to start has not touched the module's channel.
    }

    private fun schedule(alarm: Effect.WakeAt) {
        scope.launch {
            delay((alarm.deadlineMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            onEvent(Event.Wake(alarm.callId))
        }
    }

    @Synchronized
    override fun tryStart(event: TriggerEvent, run: Run): LiveStart {
        event.liveSip?.let { return reverse.session.tryStart(it, run) }
        if (!closed && configured() && firmware.updates.missedByReverse()) {
            complete(notServed(run, FirmwareUpdate.REVERSED))
            return LiveStart.Accepted
        }
        val call = event.liveCall ?: return LiveStart.Rejected("Нет входящего звонка.")
        if (closed || !configured() || !isCurrent(call) || call.id <= newestCall) return LiveStart.Rejected("Звонок устарел.")
        newestCall = call.id
        // Before anything else: the module may well be away because of the update.
        if (firmware.updates.bridge(run.id) == Turn.SUPPRESSED) {
            complete(notServed(run))
            return LiveStart.Accepted
        }
        val channel = module.readyChannel
        val refusal = when {
            !sip.isRegistered -> "SIP недоступен."
            channel == null -> moduleLeg.refusal()
            pending != null -> "Линия занята."
            else -> firmware.updates.bridgeRefusal()
        }
        if (refusal != null || channel == null) {
            firmware.updates.bridgeOver(run.id)
            return LiveStart.Rejected(refusal ?: moduleLeg.refusal())
        }
        moduleLeg.begin(channel)
        pending = run
        holder = run.id
        // The Android broadcast can precede HFP RING. Wait for this call only, never for a reconnect.
        scope.launch {
            val wait = LineWait(firmware.updates, run.id, SystemClock.elapsedRealtime())
            while (true) {
                synchronized(this@ServerBridge) {
                    if (pending !== run) return@launch
                    val over = closed || !configured() || !isCurrent(call)
                    val turn = if (over) null else wait.turn(SystemClock.elapsedRealtime())
                    val refused = when {
                        over -> "Звонок завершён."
                        turn == Turn.SUPPRESSED -> {
                            pending = null
                            finish(notServed(run))
                            return@launch
                        }
                        !module.isReady -> moduleLeg.refusal()
                        !sip.isRegistered -> "SIP недоступен."
                        // The module has not said yet whether it begins an update. Its ring keeps meanwhile.
                        turn == Turn.WAIT -> null
                        bind(call.id) -> {
                            pending = null
                            val result = session.tryStart(event, run)
                            if (result is LiveStart.Rejected) {
                                module.release(call.id)
                                finish(run.copy(message = result.reason))
                            }
                            return@launch
                        }
                        wait.over(SystemClock.elapsedRealtime()) -> "Модуль не подтвердил входящий звонок."
                        else -> null
                    }
                    if (refused != null) {
                        pending = null
                        finish(run.copy(message = refused))
                        return@launch
                    }
                }
                delay(30)
            }
        }
        return LiveStart.Accepted
    }

    @Synchronized
    override fun cancel(scenarioId: String?) {
        cancelIncoming(scenarioId)
        reverse.session.cancel(scenarioId)
    }

    private fun cancelIncoming(scenarioId: String?) {
        pending?.takeIf { scenarioId == null || scenarioId == it.scenarioId }?.let {
            pending = null
            finish(it.copy(status = RunStatus.CANCELLED, message = "Мост отменён."))
        }
        session.cancel(scenarioId)
    }

    /** The call that still waits for the module's ring: say why it cannot go on, as the wait itself would. */
    @Synchronized
    private fun refusePending() {
        val run = pending ?: return
        pending = null
        finish(run.copy(message = if (module.isReady) "SIP недоступен." else moduleLeg.refusal()))
    }

    /** [concerned]: whether the call of this moment, if any, has lost what it stands on. */
    private fun readiness(concerned: () -> Boolean) {
        events.trySend {
            synchronized(this) {
                if (concerned()) {
                    refusePending()
                    cancelIncoming(null)
                }
            }
            if (!closed) publish(callStatus(sip.isRegistered, module.isReady, module.problem, firmware.view.value))
        }
    }

    override fun onReady(ready: Boolean, channel: Long) {
        if (!ready) reverse.onLost(channel)
        readiness { !ready && moduleLeg.concerns(channel) }
    }
    override fun onWindowRefused() = windowRefused()
    override fun onRegistrationChanged(registered: Boolean) = readiness { !registered }
    override fun onEvent(event: Event) { events.trySend { session.onEvent(event) } }
    override fun onEvent(event: Event, channel: Long) = if (DialWire.outgoing(event.callId)) reverse.onEvent(channel, event) else onEvent(event)
    override fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean) {
        events.trySend { if (DialWire.outgoing(callId)) reverse.session.sipMedia(callId, dialog, ready) else session.sipMedia(callId, dialog, ready) }
    }
    override fun onMediaReady(callId: Long, ready: Boolean) { events.trySend { session.moduleMedia(callId, ready) } }
    override fun onMediaReady(callId: Long, ready: Boolean, channel: Long) =
        if (DialWire.outgoing(callId)) reverse.onMediaReady(Target(channel, callId), ready) else onMediaReady(callId, ready)
    override fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean) {
        events.trySend { if (DialWire.outgoing(callId)) reverse.session.sipStarted(callId, dialog, started) else session.sipStarted(callId, dialog, started) }
    }
    override fun onAudioStarted(callId: Long, started: Boolean) { events.trySend { session.moduleStarted(callId, started) } }
    override fun onAudioStarted(callId: Long, started: Boolean, channel: Long) =
        if (DialWire.outgoing(callId)) reverse.onAudioStarted(Target(channel, callId), started) else onAudioStarted(callId, started)
    override fun onIncoming(offer: LiveSip) = reverse.onIncoming(offer)
    override fun onIncomingEnded(dialog: SipDialog, reason: SipEnd, atMs: Long) = reverse.onEnded(dialog, reason, atMs)
    override fun onIncomingReply(dialog: SipDialog, status: Int, sent: Boolean, atMs: Long) = reverse.onReply(dialog, status, sent, atMs)
    override fun mayAnswer(callId: Long) = !closed && configured() && session.mayAnswer(callId)
    override fun mayUpdate() = updates.mayBegin()
    override fun mayDial(callId: Long, channel: Long) = reverse.session.mayDial(Target(channel, callId))

    override fun onPcm(callId: Long, slot: Long, pcm: ByteArray) = offerPcm(callId, session.audioDialog(callId), slot, pcm)
    override fun onPcm(callId: Long, slot: Long, pcm: ByteArray, channel: Long) =
        if (DialWire.outgoing(callId)) offerPcm(callId, reverse.session.audioDialog(Target(channel, callId)), slot, pcm) else onPcm(callId, slot, pcm)

    private fun offerPcm(callId: Long, dialog: SipDialog?, slot: Long, pcm: ByteArray) {
        if (dialog != null && !closed && configured()) sip.offerPcm(callId, dialog, slot, pcm)
    }

    override fun pollPcm(callId: Long): ByteArray? = pollPcm(callId, session.audioDialog(callId))
    override fun pollPcm(callId: Long, channel: Long): ByteArray? =
        if (DialWire.outgoing(callId)) pollPcm(callId, reverse.session.audioDialog(Target(channel, callId))) else pollPcm(callId)

    private fun pollPcm(callId: Long, dialog: SipDialog?): ByteArray? =
        if (dialog == null || closed || !configured()) null else sip.pollPcm(callId, dialog)

    override fun audioCounters(callId: Long): BridgeAudioCounters? = session.audioCounters(callId)

    override fun serve() = updates.start()
    override fun retire() {
        updates.retire()
        reverse.limitLease()
    }

    override suspend fun close() {
        closed = true
        retire()
        try {
            reverse.retire()
            drainGsmOnShutdown(session, { cancel(null) }, {
                module.awaitGsmDrain()
                events.awaitHandled() // The log is still to hear the verdict.
            }, closeModule = { if (!firmware.updates.transferring()) module.close() })
        } finally {
            firmware.updates.bridgeOver(holder) // A call that could not be drained must not keep the line for ever.
            try {
                sip.close()
                updates.awaitTransfer() // What the module has accepted goes on to its end, just without a bridge.
            } finally {
                module.close()
                events.close()
                scope.cancel()
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { sip.termination.toCompletableFuture().get(6, TimeUnit.SECONDS) }
                    // The next bridge or the test stand wants the channel. If it is not free in time, [released] says so.
                    module.awaitReleased()
                }
            }
        }
    }

    override val released: StateFlow<Boolean> get() = module.released

    companion object {
        val catalog = AppletCatalog(BuiltInApplets.catalog.applets + ExternalModuleApplet.applet + SipApplet.applet)

        suspend fun open(
            context: Context, config: CallSettings, configured: () -> Boolean, isCurrent: (LiveCall) -> Boolean,
            publish: (CallStatus) -> Unit, windowRefused: () -> Unit, tuning: ModuleTuning, firmware: ModuleFirmware,
            handleSipEvent: suspend (TriggerEvent) -> List<Run>, record: suspend (Run) -> Run, complete: (Run) -> Unit,
        ): ServerBridge {
            val trust = withContext(Dispatchers.IO) {
                firmware.prepare()
                trustFile(context.noBackupFilesDir)
            }
            val pair = ServerBridge(context, config, configured, isCurrent, publish, complete, windowRefused, tuning, firmware, handleSipEvent, record, trust)
            try {
                pair.start()
                return pair
            } catch (e: Exception) {
                pair.close()
                throw e
            }
        }

        /** Native TLS does not read Android's trust manager directly. Export only its public CA certificates. */
        internal fun trustFile(directory: File): File {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val certificates = factory.trustManagers.filterIsInstance<X509TrustManager>().single().acceptedIssuers
            check(certificates.isNotEmpty())
            val pem = File(directory, "sip-trust.pem")
            val encoder = Base64.getMimeEncoder(64, byteArrayOf(10))
            pem.bufferedWriter(Charsets.US_ASCII).use { writer ->
                for (cert in certificates) {
                    writer.write("-----BEGIN CERTIFICATE-----\n")
                    writer.write(encoder.encodeToString(cert.encoded))
                    writer.write("\n-----END CERTIFICATE-----\n")
                }
            }
            return pem
        }
    }
}

/** Until everything that is in the queue now has been handled. */
internal suspend fun SendChannel<() -> Unit>.awaitHandled() {
    val handled = CompletableDeferred<Unit>()
    if (trySend { handled.complete(Unit) }.isSuccess) handled.await()
}

/** Keep control callbacks, wakeups and the original trusted transport alive during retirement. */
internal suspend fun drainGsmOnShutdown(
    session: BridgeSession, cancel: () -> Unit, awaitHangup: suspend () -> Unit, closeModule: () -> Unit,
) {
    try {
        cancel()
        // Existing setup deadline (up to 5 s) plus time for the resulting CHUP and CALL update.
        withTimeoutOrNull(7_000L) {
            session.awaitIdle()
            awaitHangup()
        }
    } finally {
        closeModule()
    }
}
