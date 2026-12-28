package com.sbkubric.robby.applets.sip

import android.os.SystemClock
import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.MediaWait
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.DialRules
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.bridge.SipEnd
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Provisioned by the service, never persisted or logged by this adapter. */
class SipConfig(val caFile: File, internal val password: String) {
    init { require(password.isNotBlank()) { "Missing SIP password" } }
}

/**
 * One non-restartable client. Callbacks run on its SIP thread; they must enqueue and return.
 *
 * It rings the accounts out for the bridge and, for the reverse bridge, takes the calls that come to Robby's own
 * account. Such a call is let in only if it came over the TLS connection of the current registration, from an account
 * of [directory] that may call through the server phone's SIM, to a number that [dialRules] allow, while [configured]
 * says that these settings are still in force. Anyone else is refused here, with a line in the activity log written
 * through [record]; the bridge never hears of them.
 */
class SipAdapter internal constructor(
    config: SipConfig,
    private val listener: Listener,
    private val directory: SipDirectory = SipDirectory(emptyList()),
    private val dialRules: DialRules = DialRules(),
    private val configured: () -> Boolean = { false },
    private val record: suspend (Run) -> Run = { it },
    /** Monotonic milliseconds, the clock of every `atMs` and of [LiveSip.receivedAtMs]. */
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val now: () -> Instant = Instant::now,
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

        /**
         * A call for the reverse bridge: the caller has the right and the number is allowed. Nothing has been answered
         * yet; answer with [replyIncoming]. Exactly one [onIncomingEnded] follows, whatever happens.
         */
        fun onIncoming(offer: LiveSip) {}

        /**
         * The call is over, and nothing more can be sent for it. Comes once, after every other callback about [dialog].
         * [SipEnd.LOCAL_END] is an end that Robby asked for itself: it is not a reason of its own.
         */
        fun onIncomingEnded(dialog: SipDialog, reason: SipEnd, atMs: Long) {}

        /**
         * What became of an answer that [replyIncoming] took. [sent]: handed to the SIP stack for this very call.
         * False: the call was over by then, or, for 180 and 200, the settings or the registration's connection were
         * no longer the ones that let the call in.
         */
        fun onIncomingReply(dialog: SipDialog, status: Int, sent: Boolean, atMs: Long) {}
    }

    private enum class State { NEW, RUNNING, CLOSING, CLOSED }
    private val lifecycle = Any()
    private var startupConfig: SipConfig? = config
    private val commands = LinkedBlockingQueue<Command>(256)
    private val terminated = CompletableFuture<Void>()
    @Volatile private var state = State.NEW
    @Volatile private var activeAudio: Attachment? = null
    @Volatile private var registered = false
    @Volatile private var running: SipDriver? = null
    /** Confirmed dialogs that can carry sound, with their calls. Withdrawn before anything else is done about a loss. */
    private val usable = ConcurrentHashMap<SipDialog, Long>()
    /** Incoming calls that were offered to the listener and are not over. */
    private val offered = ConcurrentHashMap<SipDialog, Uas>()
    /** Refusals whose lines the activity log has not got: they did not fit into the queue, or the log did not take them. */
    private val unrecorded = AtomicInteger()
    /**
     * Writes refusals to the activity log in order, off the SIP thread, which never waits for it. A line beyond the
     * queue is not written, but it is counted: see [tellUnrecorded].
     */
    private val journal = ThreadPoolExecutor(
        1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(JOURNAL_QUEUE),
        { task -> Thread(task, "robby-sip-log").apply { isDaemon = true } }, { _, _ -> unrecorded.incrementAndGet() },
    ).apply { allowCoreThreadTimeOut(true) }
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
            journal.shutdown()
            terminated.completeExceptionally(IllegalStateException("SIP thread startup failed"))
            false
        }
    }

    /** Nonblocking. False means not running, unsupported effect, or a full command queue. */
    fun dispatch(effect: Effect): Boolean = synchronized(lifecycle) {
        if (state != State.RUNNING) return false
        when (effect) {
            is Effect.Invite, is Effect.CancelInvite, is Effect.CloseSip,
            is Effect.StartAudio, is Effect.StopAudio -> commands.offer(Command.Perform(effect))
            else -> false
        }
    }

    /**
     * Answers the incoming call [dialog], without waiting. True: the answer is queued, and one [Listener.onIncomingReply]
     * will say whether it was sent. False: nothing is queued and nothing will be said.
     *
     * - `180`, once: [wireSid], not null and not 0, becomes the id of the line of this call, as for its sound later.
     * - `200`, once, after a 180 that was sent, with the same [wireSid].
     * - `403`, `404`, `480` or `486`, once and instead of 200: with the [wireSid] of the 180, or `null` if there was none.
     *   From this moment the call is not live.
     *
     * Any other status or id, a call that is over or being closed, and a second outcome are refused.
     */
    fun replyIncoming(dialog: SipDialog, wireSid: Long?, status: Int): Boolean = synchronized(lifecycle) {
        if (state != State.RUNNING) return false
        val uas = offered[dialog] ?: return false
        // The stack's own end of the call comes before anything that is still in a queue.
        if (running?.isAlive(dialog.id) != true) return false
        uas.ask(wireSid, status) { commands.offer(Command.Reply(uas, status)) }
    }

    /**
     * Ends the incoming call [dialog], this one only: `480` if it has no final answer yet, a BYE after `200`.
     * True while the call is there, however many times it is asked; false if it is over or was never offered.
     */
    fun closeIncoming(dialog: SipDialog): Boolean = synchronized(lifecycle) {
        if (state != State.RUNNING) return false
        val uas = offered[dialog] ?: return false
        uas.close { commands.offer(Command.Close(uas)) }
    }

    /**
     * Whether the incoming call [dialog] is there and nothing has ended it: neither the caller, nor the stack, nor a
     * refusal or a close of ours, sent or only asked for. For any thread, without I/O, ahead of every callback.
     */
    fun isIncomingLive(dialog: SipDialog): Boolean =
        state == State.RUNNING && offered[dialog]?.live == true && running?.isAlive(dialog.id) == true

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
        if (neverStarted) {
            journal.shutdown()
            terminated.complete(null)
        }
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
                session?.finish(failed)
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
                    journal.shutdown() // What is already queued is still written.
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

    /**
     * One line of the activity log for a call that was refused before the bridge heard of it. [caller] is a login
     * that was confirmed, [number] the canonical number asked for: what was not read as one is never written.
     */
    private fun refused(caller: String?, number: String?, why: String) {
        val run = Run(
            scenarioId = REVERSE_BRIDGE_ID, scenarioName = REVERSE_BRIDGE_NAME, time = now(), status = RunStatus.FAILED,
            message = "$REVERSE_BRIDGE_NAME: ${caller ?: "не установлен"} → ${number ?: "не указан"}; 0 с. $why",
        )
        // The call has been refused whatever becomes of its line.
        journal.execute { if (write(run)) tellUnrecorded() else unrecorded.incrementAndGet() }
    }

    /** On the log's own thread. False: the log did not take the line. */
    private fun write(run: Run): Boolean = try {
        runBlocking { record(run) }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Once the log takes lines again: one line for all the refusals that it has not got, with their number only.
     * Who called and what number was asked for went with the lines that were lost.
     */
    private fun tellUnrecorded() {
        val count = unrecorded.getAndSet(0)
        if (count == 0) return
        val line = Run(
            scenarioId = REVERSE_BRIDGE_ID, scenarioName = REVERSE_BRIDGE_NAME, time = now(), status = RunStatus.FAILED,
            message = "$REVERSE_BRIDGE_NAME: отклонено входящих вызовов — $count; записать подробности не удалось.",
        )
        if (!write(line)) unrecorded.addAndGet(count)
    }

    private sealed interface Command {
        class Perform(val effect: Effect) : Command
        class Reply(val uas: Uas, val status: Int) : Command
        class Close(val uas: Uas) : Command
    }

    /** [callId] of a call that came to Robby is the id of its line, known from its 180 on; 0 before. */
    private class Leg(@Volatile var callId: Long, val dialog: SipDialog, val incoming: Boolean = false) {
        var confirmed = false
        var closing = false
        var media = false
        var announcedMedia = false
    }

    /** An incoming call that was offered to the listener. What any thread may ask for is guarded by the object itself. */
    private class Uas(val leg: Leg) {
        private var sid: Long? = null
        /** The last answer taken: 0, 180, 200 or the refusal. */
        private var asked = 0
        private var closing = false
        /** Taken and neither sent nor given up yet. */
        private val unsent = mutableListOf<Int>()

        /** Nothing has ended the call, and nothing was asked for that will. */
        @Volatile var live = true
            private set

        /** The 180 was sent. Set by the SIP thread. */
        @Volatile var rang = false

        // The SIP thread only.
        /** The 200 was sent: from now on the call is a dialog. */
        var answered = false
        /** A refusal, a close or a BYE of ours was sent: the end that follows is ours. */
        var finished = false
        var closed = false
        var ended = false

        @Synchronized fun line(): Long = sid ?: 0L

        @Synchronized fun ask(wireSid: Long?, status: Int, queue: () -> Boolean): Boolean {
            if (!live || closing) return false
            val allowed = when (status) {
                180 -> asked == 0 && wireSid != null && wireSid != 0L
                200 -> asked == 180 && rang && wireSid == sid
                in REFUSALS -> asked < 200 && wireSid == sid
                else -> false
            }
            if (!allowed || !queue()) return false
            if (status == 180) sid = wireSid
            asked = status
            if (status in REFUSALS) live = false
            unsent += status
            return true
        }

        @Synchronized fun close(queue: () -> Boolean): Boolean {
            if (closing) return true
            if (!queue()) return false
            closing = true
            live = false
            return true
        }

        /**
         * The SIP thread is about to send [status]. False: the close or the end of the call has given it up, and it is
         * reported as not sent by whoever took it away ([drop]). A close that is only asked for is enough.
         */
        @Synchronized fun take(status: Int): Boolean = !closing && unsent.remove(status)

        /** The call is being closed or is over: the answers that were taken and will never be sent. */
        @Synchronized fun drop(): List<Int> {
            live = false
            closing = true
            return unsent.toList().also { unsent.clear() }
        }
    }

    private class Attachment(val leg: Leg, val pcm: SipPcm)

    private inner class Session(private val driver: SipDriver) {
        private val legs = mutableMapOf<String, Leg>()
        /** Incoming calls that were offered, by the driver's mark. */
        private val received = mutableMapOf<String, Uas>()
        private val attempted = mutableSetOf<String>()
        // Calls that Robby rings out and calls that come to it are told apart: neither id makes the other stale.
        private var newestCall = 0L
        private var newestReceived = 0L
        private var registrationKnown = false
        private var attachment: Attachment? = null

        fun registrationTimedOut() {
            if (!registrationKnown) receive(SipDriver.Notice.Registration(false))
        }

        fun execute(command: Command) {
            when (command) {
                is Command.Perform -> perform(command.effect)
                is Command.Reply -> reply(command.uas, command.status)
                is Command.Close -> close(command.uas)
            }
        }

        private fun perform(effect: Effect) {
            when (effect) {
                is Effect.Invite -> invite(effect)
                is Effect.CancelInvite -> legs.values.firstOrNull {
                    it.callId == effect.callId && it.dialog.recipient == effect.recipient
                }?.let(::hangup)
                is Effect.CloseSip -> find(effect.callId, effect.dialog)?.let { leg ->
                    val uas = received[leg.dialog.id]
                    if (uas == null) hangup(leg) else if (uas.close { true }) close(uas)
                }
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
                attachment?.takeIf { !it.leg.incoming }?.let(::detach)
            }
            if (!attempted.add(recipient)) return
            if (!isRegistered || SipDirectory.isReserved(recipient) || !validRecipient(recipient)) {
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

        /** A call that came to Robby has no id of a line before its 180, and cannot be found by one. */
        private fun find(id: Long, dialog: SipDialog): Leg? =
            (legs[dialog.id] ?: received[dialog.id]?.leg?.takeIf { it.callId != 0L })?.takeIf { it.callId == id && it.dialog == dialog }

        private fun hangup(leg: Leg) {
            if (leg.closing) return
            leg.closing = true
            detachLeg(leg)
            publishMedia(leg)
            driver.hangup(leg.dialog.id)
        }

        /** Whether [leg] is the call of its direction that may have the sound now. */
        private fun isNewest(leg: Leg) = leg.incoming || leg.callId == newestCall

        private fun startAudio(effect: Effect.StartAudio) {
            val leg = find(effect.callId, effect.dialog)
            val current = attachment
            if (leg == null || !leg.announcedMedia || !isNewest(leg) || current != null) {
                val same = current != null && leg === current.leg && isNewest(leg)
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

        /**
         * A new INVITE, once for each mark of the driver. The checks are in the order of the contract: who calls,
         * whether that account has the right, the number; then whether these settings are still in force.
         */
        private fun offer(notice: SipDriver.Notice.Incoming) {
            val token = notice.token
            val serial = token.takeIf { it.startsWith(RECEIVED_PREFIX) }?.substring(RECEIVED_PREFIX.length)?.toLongOrNull() ?: return
            if (serial <= newestReceived) return
            newestReceived = serial
            val at = elapsedMs()
            // The login is the caller's own only over the registration's connection: the SIP server sees to that.
            val caller = notice.invite.caller.takeIf { notice.onRegistration }
            val number = notice.invite.number?.let(dialRules::normalize)
            val refusal = when {
                caller == null -> FORBIDDEN to "Личность звонящего не подтверждена."
                !directory.canCallViaSim(caller) -> FORBIDDEN to "Учётке запрещено звонить через телефон-сервер."
                number == null || !dialRules.allows(number) -> FORBIDDEN to "Номер не разрешён."
                !configured() -> UNAVAILABLE to "Мост выключен или не настроен."
                else -> null
            }
            if (refusal != null || caller == null || number == null) {
                refusal?.let { refused(caller, number, it.second) }
                try {
                    driver.answer(token, refusal?.first ?: FORBIDDEN)
                } catch (_: Exception) {
                    // The stack ends a call that it cannot answer.
                }
                return
            }
            val dialog = SipDialog(caller, token)
            val uas = Uas(Leg(0, dialog, incoming = true))
            received[token] = uas
            offered[dialog] = uas
            notify { onIncoming(LiveSip(dialog, at, caller, number)) }
        }

        private fun reply(uas: Uas, status: Int) {
            if (!uas.take(status)) return // The call was closed or ended first: this answer is reported as not sent.
            val leg = uas.leg
            // What let the call in must still hold for 180 and 200; a refusal needs no right.
            val allowed = status in REFUSALS || (configured() && (status != 200 || uas.rang))
            val sent = allowed && try {
                driver.answer(leg.dialog.id, status)
            } catch (_: Exception) {
                false
            }
            if (sent) {
                when (status) {
                    180 -> {
                        leg.callId = uas.line()
                        uas.rang = true
                    }
                    200 -> uas.answered = true
                    else -> uas.finished = true
                }
            }
            val at = elapsedMs()
            notify { onIncomingReply(leg.dialog, status, sent, at) }
        }

        private fun close(uas: Uas) {
            if (uas.ended || uas.closed) return
            uas.closed = true
            val leg = uas.leg
            leg.closing = true
            detachLeg(leg)
            publishMedia(leg)
            // An answer that was still in the queue is never sent after this: a 200 would be a call answered and hung up.
            giveUp(uas)
            try {
                if (uas.answered) {
                    driver.hangup(leg.dialog.id)
                    uas.finished = true
                } else if (!uas.finished && driver.answer(leg.dialog.id, UNAVAILABLE)) {
                    uas.finished = true
                }
            } catch (_: Exception) {
                // The end of the call will say what became of it.
            }
        }

        /** Says of every answer that was taken and not sent that it will not be: once for each. */
        private fun giveUp(uas: Uas) {
            val unsent = uas.drop()
            val at = elapsedMs()
            for (answer in unsent) notify { onIncomingReply(uas.leg.dialog, answer, false, at) }
        }

        /**
         * The registration's connection that brought the call is the registration's no more, or there is no
         * registration: nobody is let in by this call any longer, whatever the stack still knows of it. It ends here,
         * once, and the stack is told to let it go.
         */
        private fun lose(uas: Uas) {
            val ours = uas.finished // Robby has refused or closed it itself, and that was sent.
            end(uas, null, if (ours) SipEnd.LOCAL_END else SipEnd.TRANSPORT_LOST)
            if (ours) return
            try {
                if (uas.answered) driver.hangup(uas.leg.dialog.id) else driver.answer(uas.leg.dialog.id, UNAVAILABLE)
            } catch (_: Exception) {
                // The stack ends a call that it cannot answer.
            }
        }

        /** [status] is the last one of the call as the stack knows it; [because] overrules it. */
        private fun end(uas: Uas, status: Int?, because: SipEnd? = null) {
            val leg = uas.leg
            received.remove(leg.dialog.id)
            offered.remove(leg.dialog, uas)
            uas.ended = true
            detachLeg(leg)
            leg.media = false
            publishMedia(leg)
            giveUp(uas)
            val at = elapsedMs()
            val reason = because ?: when {
                uas.finished -> SipEnd.LOCAL_END
                status == REQUEST_TIMEOUT || status == SERVICE_UNAVAILABLE -> SipEnd.TRANSPORT_LOST
                uas.answered -> SipEnd.REMOTE_BYE
                status == REQUEST_TERMINATED -> SipEnd.CANCEL_BEFORE_200
                else -> SipEnd.TRANSPORT_LOST
            }
            notify { onIncomingEnded(leg.dialog, reason, at) }
        }

        fun receive(notice: SipDriver.Notice) {
            if (notice is SipDriver.Notice.Registration) {
                if (!registrationKnown || registered != notice.ready) {
                    registrationKnown = true
                    registered = notice.ready
                    notify { onRegistrationChanged(notice.ready) }
                }
                // Without the registration no connection is the caller's: every call that came is over.
                if (!notice.ready) for (uas in received.values.toList()) lose(uas)
                return
            }
            if (notice is SipDriver.Notice.Incoming) {
                offer(notice)
                return
            }
            val token = (notice as SipDriver.LegNotice).token
            val uas = received[token]
            val leg = uas?.leg ?: legs[token] ?: return
            when (notice) {
                is SipDriver.Notice.Provisional -> if (uas == null && !leg.closing && !leg.confirmed) {
                    notify { onEvent(Event.SipProvisional(leg.callId, leg.dialog.recipient)) }
                }
                is SipDriver.Notice.Confirmed -> if (uas != null) {
                    // The caller's ACK of our 200: only now can the dialog carry sound.
                    if (uas.answered && !leg.closing && !leg.confirmed) {
                        leg.confirmed = true
                        publishMedia(leg)
                    }
                } else if (leg.closing) {
                    // A final answer can cross a cancellation; only this dialog may be closed.
                    driver.hangup(leg.dialog.id)
                } else if (!leg.confirmed) {
                    leg.confirmed = true
                    notify { onEvent(Event.SipConfirmed(leg.callId, leg.dialog)) }
                    publishMedia(leg)
                }
                is SipDriver.Notice.Pending -> if (uas == null && leg.confirmed && !leg.closing && !leg.media) {
                    notify { onEvent(Event.SipMediaPending(leg.callId, leg.dialog, notice.reason)) }
                }
                is SipDriver.Notice.Media -> {
                    leg.media = notice.ready
                    if (!leg.media) detachLeg(leg)
                    publishMedia(leg)
                }
                is SipDriver.Notice.Ended -> if (uas != null) {
                    end(uas, notice.status)
                } else {
                    detachLeg(leg)
                    legs.remove(leg.dialog.id)
                    if (!leg.closing) notify {
                        onEvent(if (leg.confirmed) Event.SipEnded(leg.callId, leg.dialog)
                        else Event.InviteFailed(leg.callId, leg.dialog.recipient, notice.status?.takeIf { it in 300..699 }))
                    }
                    leg.media = false
                    publishMedia(leg)
                }
                is SipDriver.Notice.Incoming -> Unit
                is SipDriver.Notice.Unbound -> if (uas != null) lose(uas)
                is SipDriver.Notice.Attached -> {
                    val path = attachment?.takeIf { it.leg === leg && it.pcm === notice.pcm } ?: return
                    val started = notice.ready && leg.announcedMedia && !leg.closing && isNewest(leg)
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

        /** [failed]: the SIP stack is lost, not stopped by its owner. */
        fun finish(failed: Boolean) {
            attachment?.pcm?.close() // driver.close() owns all remaining native resources.
            attachment = null
            activeAudio = null
            val changed = !registrationKnown || registered
            registered = false
            if (changed) notify { onRegistrationChanged(false) }
            for (token in legs.keys.toList()) receive(SipDriver.Notice.Ended(token))
            for (uas in received.values.toList()) end(uas, null, if (failed) SipEnd.TRANSPORT_LOST else SipEnd.LOCAL_END)
        }
    }

    companion object {
        private const val FIRST_REGISTRATION_NS = 10_000_000_000L
        private const val JOURNAL_QUEUE = 64

        /** The activity log's line for a call that no scenario's run stands for (the contract, E). */
        private const val REVERSE_BRIDGE_ID = "reverse-bridge"
        private const val REVERSE_BRIDGE_NAME = "Обратный мост"

        /** The driver marks each INVITE once, `rx:1`, `rx:2`, …: the id of its dialog. It is not the SIP Call-ID. */
        internal const val RECEIVED_PREFIX = "rx:"

        private const val FORBIDDEN = 403
        private const val UNAVAILABLE = 480
        private val REFUSALS = setOf(FORBIDDEN, 404, UNAVAILABLE, 486)
        // How the stack names the end of a call that the caller cancelled, and of one it has lost.
        private const val REQUEST_TERMINATED = 487
        private const val REQUEST_TIMEOUT = 408
        private const val SERVICE_UNAVAILABLE = 503

        /**
         * The Android libraries are loaded later by [start], on the SIP owner thread. [directory] and [dialRules] are
         * those of one revision of the call settings, and [configured] says whether that revision is still in force.
         * Every `atMs` is `SystemClock.elapsedRealtime()`.
         */
        fun pjsua2(
            config: SipConfig, listener: Listener, directory: SipDirectory,
            dialRules: DialRules, configured: () -> Boolean, record: suspend (Run) -> Run,
        ): SipAdapter = SipAdapter(
            config, listener, directory, dialRules, configured, record, SystemClock::elapsedRealtime, Instant::now, ::Pjsua2Driver,
        )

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

        /**
         * A call has come: [token] is the driver's own new mark for it, [SipAdapter.RECEIVED_PREFIX] and a growing
         * number. [onRegistration]: it can only have come over the TLS connection of the current registration.
         */
        data class Incoming(override val token: String, val invite: SipInvite, val onRegistration: Boolean) : LegNotice

        /**
         * The connection that brought the call [token] is not the registration's any more: the registration has moved,
         * is lost, or its connection cannot be told from another one. [isAlive] is false from that moment, before this
         * notice. The stack still has the call.
         */
        data class Unbound(override val token: String) : LegNotice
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

    /**
     * Answers the call that came as [token] with 180, 200 or a final refusal. False: nothing was sent, because the
     * call is over or, for 180 and 200, the registration is no longer the one, over the same connection, that brought it.
     */
    fun answer(token: String, status: Int): Boolean = false

    /**
     * Any thread: whether the call that came as [token] has not ended and the registration's connection that brought
     * it is still the registration's, ahead of any notice about either.
     */
    fun isAlive(token: String): Boolean = false
}
