package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.MediaWait
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.SipAccount
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/** Provisioned by the service, never persisted or logged by this adapter. */
class SipConfig(val caFile: File, internal val password: String) {
    init { require(password.isNotBlank()) { "Missing SIP password" } }
}

/** One non-restartable client. Callbacks run on its SIP thread; they must enqueue and return. */
class SipAdapter internal constructor(
    config: SipConfig,
    private val listener: Listener,
    private val newDriver: () -> SipDriver,
) : AutoCloseable {
    interface Listener {
        fun onRegistrationChanged(registered: Boolean)
        fun onEvent(event: Event)
        /** SIP only, scoped to a confirmed dialog; not HFP or CallBridge.Event.AudioReady. */
        fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean)
        /** Result of StartAudio; true only after both conference edges exist. */
        fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean)
        /** Counters of this call's audio, or null once it is over. Must not block. */
        fun audioCounters(callId: Long): BridgeAudioCounters?
    }

    private enum class State { NEW, RUNNING, CLOSING, CLOSED }
    private val lifecycle = Any()
    private var startupConfig: SipConfig? = config
    private val commands = LinkedBlockingQueue<Effect>(256)
    private val terminated = CompletableFuture<Void>()
    @Volatile private var state = State.NEW
    @Volatile private var activeAudio: Attachment? = null
    @Volatile private var registered = false
    @Volatile private var running: SipDriver? = null
    /** Confirmed dialogs that can carry sound, with their calls. Withdrawn before anything else is done about a loss. */
    private val usable = ConcurrentHashMap<SipDialog, Long>()
    val isRegistered: Boolean get() = state == State.RUNNING && registered
    val termination: CompletionStage<Void> get() = terminated.thenRun {}

    /** Enqueue endpoint startup and registration, without waiting for either. */
    fun start(): Boolean = synchronized(lifecycle) {
        if (state != State.NEW) return false
        state = State.RUNNING
        try {
            Thread(::run, "robby-pjsua2").start()
            true
        } catch (_: RuntimeException) {
            startupConfig = null
            state = State.CLOSED
            terminated.completeExceptionally(IllegalStateException("SIP thread startup failed"))
            false
        }
    }

    /** Nonblocking. False means not running, unsupported effect, or a full command queue. */
    fun dispatch(effect: Effect): Boolean = synchronized(lifecycle) {
        if (state != State.RUNNING) return false
        when (effect) {
            is Effect.Invite, is Effect.CancelInvite, is Effect.CloseSip,
            is Effect.StartAudio, is Effect.StopAudio -> commands.offer(effect)
            else -> false
        }
    }

    /** Module-to-SIP PCM16 little-endian, one or more frames from [slot] on. The adapter copies the caller's bytes. */
    fun offerPcm(callId: Long, dialog: SipDialog, slot: Long, pcm: ByteArray): Boolean =
        audioFor(callId, dialog)?.pcm?.offerFromModule(slot, pcm) ?: false

    /** One SIP-to-module frame (owned by the caller), or null when there is none. */
    fun pollPcm(callId: Long, dialog: SipDialog): ByteArray? = audioFor(callId, dialog)?.pcm?.pollForModule()

    /** For any thread; ahead of the events that report the same change, and of the driver's notices as well. */
    fun isUsable(callId: Long, dialog: SipDialog): Boolean =
        state == State.RUNNING && usable[dialog] == callId && running?.canCarrySound(dialog.id) == true

    private fun audioFor(callId: Long, dialog: SipDialog): Attachment? = activeAudio?.takeIf {
        state == State.RUNNING && it.leg.callId == callId && it.leg.dialog == dialog
    }

    /** Reject new work now; the SIP thread hangs up, unregisters and destroys the stack. */
    override fun close() {
        val neverStarted = synchronized(lifecycle) {
            when (state) {
                State.NEW -> { startupConfig = null; state = State.CLOSED; true }
                State.RUNNING -> { state = State.CLOSING; false }
                else -> false
            }
        }
        if (neverStarted) terminated.complete(null)
    }

    private fun run() {
        var driver: SipDriver? = null
        var session: Session? = null
        var failed = false
        try {
            val settings = synchronized(lifecycle) {
                startupConfig?.takeIf { state == State.RUNNING }.also { startupConfig = null }
            }
            if (settings != null) {
                driver = newDriver().also { running = it }
                session = Session(driver)
                driver.start(settings)
                val registrationDeadline = System.nanoTime() + FIRST_REGISTRATION_NS
                while (state == State.RUNNING) {
                    var processed = 0
                    while (state == State.RUNNING && processed++ < 32) {
                        session.execute(commands.poll() ?: break)
                    }
                    if (state != State.RUNNING) break
                    for (notice in driver.poll()) {
                        if (state != State.RUNNING) break
                        session.receive(notice)
                    }
                    if (state == State.RUNNING && System.nanoTime() - registrationDeadline >= 0) {
                        session.registrationTimedOut()
                    }
                }
            }
        } catch (_: Exception) {
            failed = true
        } catch (_: LinkageError) {
            failed = true
        } finally {
            synchronized(lifecycle) {
                state = State.CLOSING
                commands.clear()
            }
            try {
                session?.finish()
            } catch (_: Exception) {
                failed = true
            } catch (_: LinkageError) {
                failed = true
            } finally {
                try {
                    driver?.close()
                } catch (_: Exception) {
                    failed = true
                } catch (_: LinkageError) {
                    failed = true
                } finally {
                    state = State.CLOSED
                    if (failed) terminated.completeExceptionally(IllegalStateException("SIP stack unavailable"))
                    else terminated.complete(null)
                }
            }
        }
    }

    private fun notify(block: Listener.() -> Unit) {
        // Never leak native exception text (SIP/SDP may include credentials or SDES keys).
        try { listener.block() } catch (_: RuntimeException) { /* keep the SIP loop alive */ }
    }

    private class Leg(val callId: Long, val dialog: SipDialog) {
        var confirmed = false
        var closing = false
        var media = false
        var announcedMedia = false
    }

    private class Attachment(val leg: Leg, val pcm: SipPcm)

    private inner class Session(private val driver: SipDriver) {
        private val legs = mutableMapOf<String, Leg>()
        private val attempted = mutableSetOf<String>()
        private var newestCall = 0L
        private var registrationKnown = false
        private var attachment: Attachment? = null

        fun registrationTimedOut() {
            if (!registrationKnown) receive(SipDriver.Notice.Registration(false))
        }

        fun execute(effect: Effect) {
            when (effect) {
                is Effect.Invite -> invite(effect)
                is Effect.CancelInvite -> legs.values.firstOrNull {
                    it.callId == effect.callId && it.dialog.recipient == effect.recipient
                }?.let(::hangup)
                is Effect.CloseSip -> find(effect.callId, effect.dialog)?.let(::hangup)
                is Effect.StartAudio -> startAudio(effect)
                is Effect.StopAudio -> attachment?.takeIf { it.leg.callId == effect.callId }?.let(::detach)
                else -> Unit
            }
        }

        private fun invite(effect: Effect.Invite) {
            val (callId, recipient) = effect
            if (callId < newestCall || callId <= 0) return
            if (callId > newestCall) {
                newestCall = callId
                attempted.clear()
                attachment?.let(::detach)
            }
            if (!attempted.add(recipient)) return
            if (!isRegistered || recipient == "robby" || !validRecipient(recipient)) {
                notify { onEvent(Event.InviteFailed(callId, recipient)) }
                return
            }
            val dialog = SipDialog(recipient, UUID.randomUUID().toString())
            legs[dialog.id] = Leg(callId, dialog)
            try {
                driver.invite(dialog.id, recipient)
            } catch (_: Exception) {
                legs.remove(dialog.id)
                notify { onEvent(Event.InviteFailed(callId, recipient)) }
            }
        }

        private fun find(id: Long, dialog: SipDialog): Leg? =
            legs[dialog.id]?.takeIf { it.callId == id && it.dialog == dialog }

        private fun hangup(leg: Leg) {
            if (leg.closing) return
            leg.closing = true
            detachLeg(leg)
            publishMedia(leg)
            driver.hangup(leg.dialog.id)
        }

        private fun startAudio(effect: Effect.StartAudio) {
            val leg = find(effect.callId, effect.dialog)
            val current = attachment
            if (leg == null || !leg.announcedMedia || leg.callId != newestCall || current != null) {
                val same = current != null && leg === current.leg && leg.callId == newestCall
                if (!same || current === activeAudio) notify { onAudioStarted(effect.callId, effect.dialog, same) }
                return
            }
            val requested = Attachment(leg, SipPcm(listener.audioCounters(leg.callId)))
            attachment = requested
            try {
                driver.attach(leg.dialog.id, requested.pcm)
            } catch (_: Exception) {
                detach(requested)
                notify { onAudioStarted(leg.callId, leg.dialog, false) }
            }
        }

        private fun detachLeg(leg: Leg) {
            usable.remove(leg.dialog)
            attachment?.takeIf { it.leg === leg }?.let(::detach)
        }

        private fun detach(path: Attachment) {
            path.pcm.close()
            activeAudio = null
            attachment = null
            driver.detach(path.leg.dialog.id, path.pcm)
        }

        fun receive(notice: SipDriver.Notice) {
            if (notice is SipDriver.Notice.Registration) {
                if (!registrationKnown || registered != notice.ready) {
                    registrationKnown = true
                    registered = notice.ready
                    notify { onRegistrationChanged(notice.ready) }
                }
                return
            }
            val leg = legs[(notice as SipDriver.LegNotice).token] ?: return
            when (notice) {
                is SipDriver.Notice.Provisional -> if (!leg.closing && !leg.confirmed) {
                    notify { onEvent(Event.SipProvisional(leg.callId, leg.dialog.recipient)) }
                }
                is SipDriver.Notice.Confirmed -> if (leg.closing) {
                    // A final answer can cross a cancellation; only this dialog may be closed.
                    driver.hangup(leg.dialog.id)
                } else if (!leg.confirmed) {
                    leg.confirmed = true
                    notify { onEvent(Event.SipConfirmed(leg.callId, leg.dialog)) }
                    publishMedia(leg)
                }
                is SipDriver.Notice.Pending -> if (leg.confirmed && !leg.closing && !leg.media) {
                    notify { onEvent(Event.SipMediaPending(leg.callId, leg.dialog, notice.reason)) }
                }
                is SipDriver.Notice.Media -> {
                    leg.media = notice.ready
                    if (!leg.media) detachLeg(leg)
                    publishMedia(leg)
                }
                is SipDriver.Notice.Ended -> {
                    detachLeg(leg)
                    legs.remove(leg.dialog.id)
                    if (!leg.closing) notify {
                        onEvent(if (leg.confirmed) Event.SipEnded(leg.callId, leg.dialog)
                        else Event.InviteFailed(leg.callId, leg.dialog.recipient, notice.status?.takeIf { it in 300..699 }))
                    }
                    leg.media = false
                    publishMedia(leg)
                }
                is SipDriver.Notice.Attached -> {
                    val path = attachment?.takeIf { it.leg === leg && it.pcm === notice.pcm } ?: return
                    val started = notice.ready && leg.announcedMedia && !leg.closing && leg.callId == newestCall
                    if (started && activeAudio !== path) {
                        path.pcm.open()
                        activeAudio = path
                        notify { onAudioStarted(leg.callId, leg.dialog, true) }
                    } else if (!started) {
                        val wasActive = activeAudio === path
                        detach(path)
                        if (wasActive) {
                            leg.media = false
                            publishMedia(leg)
                        } else notify { onAudioStarted(leg.callId, leg.dialog, false) }
                    }
                }
            }
        }

        private fun publishMedia(leg: Leg) {
            val ready = leg.confirmed && !leg.closing && leg.media
            if (ready != leg.announcedMedia) {
                leg.announcedMedia = ready
                if (ready) usable[leg.dialog] = leg.callId else usable.remove(leg.dialog)
                notify { onMediaReady(leg.callId, leg.dialog, ready) }
            }
        }

        fun finish() {
            attachment?.pcm?.close() // driver.close() owns all remaining native resources.
            attachment = null
            activeAudio = null
            val changed = !registrationKnown || registered
            registered = false
            if (changed) notify { onRegistrationChanged(false) }
            for (token in legs.keys.toList()) receive(SipDriver.Notice.Ended(token))
        }
    }

    companion object {
        private const val FIRST_REGISTRATION_NS = 10_000_000_000L

        /** The Android libraries are loaded later by [start], on the SIP owner thread. */
        fun pjsua2(config: SipConfig, listener: Listener): SipAdapter = SipAdapter(config, listener, ::Pjsua2Driver)

        private fun validRecipient(login: String): Boolean = try {
            SipAccount(login, "recipient")
            true
        } catch (_: IllegalArgumentException) { false }
    }
}

/** Internal boundary exercised without loading any native libraries on the JVM. */
internal interface SipDriver : AutoCloseable {
    sealed interface Notice {
        data class Registration(val ready: Boolean) : Notice
        data class Provisional(override val token: String) : LegNotice
        data class Confirmed(override val token: String) : LegNotice
        data class Pending(override val token: String, val reason: MediaWait) : LegNotice
        data class Media(override val token: String, val ready: Boolean) : LegNotice
        data class Attached(override val token: String, val pcm: SipPcm, val ready: Boolean) : LegNotice
        data class Ended(override val token: String, val status: Int? = null) : LegNotice
    }
    sealed interface LegNotice : Notice { val token: String }
    fun start(config: SipConfig)
    fun invite(token: String, recipient: String)
    fun poll(): List<Notice>
    fun hangup(token: String)
    fun attach(token: String, pcm: SipPcm)
    fun detach(token: String, pcm: SipPcm)
    /** Any thread: whether the call's sound can flow at this very moment, ahead of any notice about it. */
    fun canCarrySound(token: String): Boolean
}
