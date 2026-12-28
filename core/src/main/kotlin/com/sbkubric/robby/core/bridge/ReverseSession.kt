package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.NotDialledReason
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialState
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Dialling
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Line
import kotlinx.coroutines.CompletableDeferred
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * Joins SIP, the engine and the module for calls from the phone, one at a time. Any thread may call. Everything that has
 * happened outside has to be delivered in its order; see [ReverseCall] about [wake].
 */
class ReverseSession(private val ports: Ports, private val nowMillis: () -> Long, private val time: () -> Instant) {
    /** A call at the module. Its `sid` begins anew with each [channel] and means nothing without it. */
    data class Target(val channel: Long, val sid: Long)

    /** Snapshots and queues only: nothing may wait or call back. All but [phoneCalm] are called under a lock. */
    interface Ports {
        fun configured(): Boolean
        fun mayCall(login: String): Boolean
        /** The same number as the module dials, or null if it is none. */
        fun canonical(number: String): String?
        fun allowed(canonical: String): Boolean
        /** Asks Android, so never under a lock. Not knowing is a no. */
        fun phoneCalm(): Boolean
        fun reserve(owner: Long): Line
        fun free(owner: Long)
        /** The line is free at this time whatever becomes of the owner. An earlier limit stays. */
        fun limit(owner: Long, until: Long)
        fun moduleReady(): Boolean
        fun moduleQuiet(): Boolean
        fun dialling(): Dialling
        /** For the next call of the present channel. */
        fun bind(): Target?
        fun release(target: Target)
        /** Only to this very channel. An accepted [Effect.HangUpGsm] either leaves or ends the channel. */
        fun toModule(channel: Long, effect: Effect): Boolean
        fun toSip(effect: Effect): Boolean
        /** [sid]: for a refusal only if a 180 has been taken. */
        fun reply(dialog: SipDialog, sid: Long?, status: Int): Boolean
        fun close(dialog: SipDialog)
        fun isLive(dialog: SipDialog): Boolean
        /** [wake] at this time, after everything that came before it, from this [channel] as well. */
        fun schedule(channel: Long?, deadline: Long)
        /** Offers the event to the scenarios. [decided] is due afterwards, whatever becomes of it. */
        fun decide(offer: LiveSip)
        fun update(run: Run)
        fun record(run: Run)
    }

    private class Attempt(val offer: LiveSip, val owner: Long, var number: String) {
        val call = ReverseCall(offer.receivedAtMs)
        val told = CompletableDeferred<Unit>()
        val sipOver = CompletableDeferred<Unit>()
        @Volatile var target: Target? = null
        val sid get() = target?.sid
        var sipSid: Long? = null // Since SIP has taken the 180.
        var run: Run? = null
        var result: ReverseCall.Result? = null
        var rowDone = false // Or left to the engine.
            set(value) {
                field = value
                told.complete(Unit)
            }
        var deadline = 0L // The last one it has asked for.
        var holdsLine = true
        var denied: ReverseOutcome? = null
        val dialog get() = offer.dialog
    }

    private var current: Attempt? = null
    private val undecided = mutableMapOf<SipDialog, Attempt>() // Until the scenarios have had their say, over or not.
    @Volatile private var last: Attempt? = null
    @Volatile private var audio: Pair<Target, SipDialog>? = null

    fun offer(offer: LiveSip) {
        val calm = ports.phoneCalm()
        synchronized(this) {
            val number = ports.canonical(offer.number)
            val owner = owners.decrementAndGet() // Runs have positive numbers, and the line is one for both bridges.
            var reserved = false
            val refusal = ports.run {
                forbidden(offer, number) ?: when {
                    !configured() -> ReverseOutcome.OFF
                    else -> when (reserve(owner).also { reserved = it == Line.GRANTED }) {
                        Line.BUSY -> ReverseOutcome.BUSY
                        Line.UPDATING -> ReverseOutcome.UPDATING
                        Line.GRANTED -> when {
                            !moduleReady() -> ReverseOutcome.NOT_CONNECTED
                            !calm || !moduleQuiet() -> ReverseOutcome.NOT_QUIET
                            else -> undialable()
                        }
                    }
                }
            }
            if (refusal != null || number == null) {
                val outcome = refusal ?: ReverseOutcome.BAD_NUMBER
                if (reserved) ports.free(owner)
                ports.reply(offer.dialog, null, outcome.sip)
                return ports.record(row(offer, number, ReverseCall.Result(outcome, 0, unconfirmed = false)))
            }
            // The line's own clock may be ahead of whatever still holds up the last call's.
            current?.let { drive(it, ReverseCall.Event.Wake(it.deadline)) }
            val attempt = Attempt(offer, owner, number)
            current = attempt
            last = attempt
            undecided[offer.dialog] = attempt
            perform(attempt, attempt.call.start())
            ports.decide(offer)
        }
    }

    private fun forbidden(offer: LiveSip, number: String?): ReverseOutcome? = when {
        !ports.mayCall(offer.caller) -> ReverseOutcome.FORBIDDEN
        number == null || !ports.allowed(number) -> ReverseOutcome.BAD_NUMBER
        else -> null
    }

    private fun undialable(): ReverseOutcome? = when (ports.dialling()) {
        Dialling.READY -> null
        Dialling.UNKNOWN -> ReverseOutcome.NOT_READY
        Dialling.OUTDATED -> ReverseOutcome.OUTDATED
    }

    /** The only place that gives the right to dial. A refusal is written by the engine, everything after it here. */
    @Synchronized
    fun tryStart(offer: LiveSip, run: Run): LiveStart {
        val attempt = undecided[offer.dialog]?.takeIf { it.run == null && !it.rowDone }
            ?: return LiveStart.Rejected(refusal(offer, ports.canonical(offer.number), ReverseOutcome.BUSY))
        val action = run.actions.singleOrNull()?.takeIf { it.id == DIAL && run.id > 0 && !run.test && !run.late }
        val number = action?.params?.get(NUMBER)?.let(ports::canonical)
        if (attempt.result == null) {
            val refusal = when {
                !ports.configured() -> ReverseOutcome.OFF
                else -> forbidden(offer, attempt.number) ?: forbidden(offer, number)
            } ?: if (nowMillis() >= offer.receivedAtMs + ReverseCall.DECISION_MS) null else {
                attempt.target = ports.bind()
                if (attempt.target == null) ReverseOutcome.NOT_CONNECTED else null
            }
            if (refusal != null) {
                attempt.rowDone = true
                drive(attempt, ReverseCall.Event.Refused(refusal, nowMillis()))
                return LiveStart.Rejected(refusal(offer, attempt.number, refusal))
            }
            if (attempt.target != null) attempt.number = checkNotNull(number)
        }
        attempt.run = run
        if (attempt.result == null) drive(attempt, ReverseCall.Event.Chosen(nowMillis())) else tell(attempt)
        return LiveStart.Accepted
    }

    @Synchronized
    fun decided(dialog: SipDialog, runs: List<Run>) {
        val attempt = undecided.remove(dialog) ?: return
        if (attempt.run != null || attempt.rowDone) return
        // The engine may have chosen a scenario and still not have come here with it.
        val guard = runs.firstOrNull { run -> run.actions.any { it.id == DIAL } }
        val refused = guard?.message?.startsWith(PREFIX) == true
        if (attempt.result == null) drive(attempt, ReverseCall.Event.Refused(when {
            guard == null -> ReverseOutcome.NO_SCENARIO
            refused -> ReverseOutcome.OFF
            guard.status == RunStatus.CANCELLED -> ReverseOutcome.REVOKED
            else -> ReverseOutcome.SIP_FAILED
        }, nowMillis()))
        attempt.rowDone = true
        val result = checkNotNull(attempt.result)
        if (guard == null) ports.record(row(attempt.offer, attempt.number, result))
        else if (!refused) ports.update(guard.with(attempt, result))
    }

    @Synchronized
    fun replied(dialog: SipDialog, status: Int, sent: Boolean, at: Long) = drive(
        dialog, if (sent || status >= 300) ReverseCall.Event.Replied(status, sent, at) else unsent(dialog, status, at),
    )

    /** Why 180 or 200 has not left. The word of either reason may still be on its way here. */
    private fun unsent(dialog: SipDialog, status: Int, at: Long) = when {
        !ports.isLive(dialog) -> ReverseCall.Event.SipGone(at)
        !ports.configured() -> ReverseCall.Event.Revoked(at)
        else -> ReverseCall.Event.Replied(status, false, at)
    }

    @Synchronized
    fun sipEnded(dialog: SipDialog, reason: SipEnd, at: Long) {
        last?.takeIf { it.dialog == dialog }?.sipOver?.complete(Unit)
        drive(dialog, ReverseCall.Event.SipEnded(reason, at))
    }

    /** The module's news about a call of this [channel]. */
    @Synchronized
    fun onEvent(channel: Long, event: Event) {
        val attempt = current?.takeIf { it.target == Target(channel, event.callId) } ?: return
        val now = nowMillis()
        drive(attempt, when (event) {
            is Event.Dialled -> ReverseCall.Event.Dialled(event.atMillis)
            is Event.NotDialled -> ReverseCall.Event.NotDialled(when {
                event.reason != NotDialledReason.REFUSED -> ReverseOutcome.LOST
                attempt.denied == null && !ports.isLive(attempt.dialog) -> null
                else -> attempt.denied ?: ReverseOutcome.NOT_QUIET
            }, now)
            is Event.DialProgress -> {
                // A setting that has been withdrawn may still be on its way here.
                if (event.state.phase == DialState.Phase.ANSWERED && !ports.configured()) drive(attempt, ReverseCall.Event.Revoked(now))
                ReverseCall.Event.Progress(event.state, event.atMillis)
            }
            is Event.CallWaiting -> ReverseCall.Event.OtherCall(now)
            is Event.ModuleLost -> ReverseCall.Event.ModuleLost(now)
            else -> return
        })
    }

    @Synchronized
    fun sipMedia(sid: Long, dialog: SipDialog, ready: Boolean) = bound({ it.sid == sid && it.dialog == dialog }, ReverseCall.Event.SipMedia(ready, nowMillis()))

    @Synchronized
    fun sipStarted(sid: Long, dialog: SipDialog, started: Boolean) = bound({ it.sid == sid && it.dialog == dialog }, ReverseCall.Event.SipStarted(started, nowMillis()))

    @Synchronized
    fun moduleMedia(target: Target, ready: Boolean) = bound({ it.target == target }, ReverseCall.Event.GsmMedia(ready))

    @Synchronized
    fun moduleStarted(target: Target, started: Boolean) = bound({ it.target == target }, ReverseCall.Event.GsmStarted(started))

    /** The channel is gone, whether or not it has said so about its call. */
    @Synchronized
    fun moduleLost(channel: Long) = bound({ it.target?.channel == channel }, ReverseCall.Event.ModuleLost(nowMillis()))

    /** At once and without the lock: from the loss of its channel on, a call keeps the line only for the module's own hangup. */
    fun limitLost(channel: Long) {
        last?.takeIf { it.target?.channel == channel }?.let { ports.limit(it.owner, nowMillis() + ReverseCall.DRAIN_MS) }
    }

    @Synchronized
    fun wake(deadline: Long) { current?.let { drive(it, ReverseCall.Event.Wake(deadline)) } }

    @Synchronized
    fun cancel(scenarioId: String? = null) {
        val attempt = current ?: return
        if (scenarioId == null || scenarioId == attempt.run?.scenarioId) drive(attempt, ReverseCall.Event.Revoked(nowMillis()))
    }

    /** The writer's last question before the number leaves. */
    fun mayDial(target: Target): Boolean {
        val calm = ports.phoneCalm()
        return synchronized(this) {
            val attempt = current?.takeIf { it.target == target && it.call.dialling } ?: return false
            val denied = when {
                !ports.configured() -> ReverseOutcome.REVOKED
                !ports.isLive(attempt.dialog) -> return false // Its own event tells why.
                !calm -> ReverseOutcome.NOT_QUIET
                else -> forbidden(attempt.offer, ports.canonical(attempt.offer.number)) ?: forbidden(attempt.offer, attempt.number) ?: undialable()
            }
            attempt.denied = denied
            denied == null
        }
    }

    /** Null unless sound may pass. For the media threads: takes no lock. */
    fun audioDialog(target: Target): SipDialog? = audio?.takeIf { it.first == target }?.second

    /** Until the last call has got its row. After [cancel] it takes no longer than the module and the scenarios may need. */
    suspend fun awaitTold() { last?.told?.await() }

    /** Until SIP has heard the end of the last call. */
    suspend fun awaitSipOver() { last?.sipOver?.await() }

    private fun drive(dialog: SipDialog, event: ReverseCall.Event) { current?.takeIf { it.dialog == dialog }?.let { drive(it, event) } }

    private fun bound(concerned: (Attempt) -> Boolean, event: ReverseCall.Event) { current?.takeIf(concerned)?.let { drive(it, event) } }

    private fun drive(attempt: Attempt, event: ReverseCall.Event) {
        val effects = attempt.call.onEvent(event)
        // Before anything else is done about a loss.
        audio = attempt.target?.takeIf { attempt.call.flows }?.let { it to attempt.dialog }
        perform(attempt, effects)
    }

    private fun perform(attempt: Attempt, effects: List<ReverseCall.Effect>) {
        val failures = mutableListOf<ReverseCall.Event>()
        val sid = attempt.sid
        fun toModule(effect: Effect) = ports.toModule(checkNotNull(attempt.target).channel, effect)
        for (effect in effects) when (effect) {
            // The caller may have gone, and SIP's word of it still be on its way here.
            is ReverseCall.Effect.Reply -> if (effect.status == 200 && !ports.isLive(attempt.dialog)) {
                failures += ReverseCall.Event.SipGone(nowMillis())
            } else {
                val taken = ports.reply(attempt.dialog, if (effect.status < 300) sid else attempt.sipSid, effect.status)
                if (taken && effect.status == 180) attempt.sipSid = sid
                if (!taken && effect.status < 300) failures += unsent(attempt.dialog, effect.status, nowMillis())
            }
            is ReverseCall.Effect.Dial -> if (!toModule(Effect.Dial(checkNotNull(sid), attempt.number, effect.before))) {
                failures += ReverseCall.Event.NotDialled(ReverseOutcome.LOST, nowMillis())
            }
            ReverseCall.Effect.EndGsm -> toModule(Effect.HangUpGsm(checkNotNull(sid)))
            is ReverseCall.Effect.StartAudio -> {
                val start = Effect.StartAudio(checkNotNull(sid), attempt.dialog)
                if (effect.sip && !ports.toSip(start)) failures += ReverseCall.Event.SipStarted(false, nowMillis())
                toModule(start)
            }
            ReverseCall.Effect.StopAudio -> Effect.StopAudio(checkNotNull(sid)).let {
                ports.toSip(it)
                toModule(it)
            }
            ReverseCall.Effect.CloseSip -> ports.close(attempt.dialog)
            is ReverseCall.Effect.WakeAt -> {
                if (attempt.call.draining) ports.limit(attempt.owner, effect.deadline)
                attempt.deadline = effect.deadline
                ports.schedule(attempt.target?.channel, effect.deadline)
            }
            is ReverseCall.Effect.Finished -> {
                attempt.result = effect.result
                attempt.target?.let(ports::release)
                tell(attempt)
            }
            ReverseCall.Effect.Free -> free(attempt)
        }
        for (failure in failures) drive(attempt, failure)
    }

    private fun free(attempt: Attempt) {
        if (current === attempt) current = null
        if (attempt.holdsLine) ports.free(attempt.owner)
        attempt.holdsLine = false
    }

    /** Once, as soon as both the row and the outcome are known. */
    private fun tell(attempt: Attempt) {
        val run = attempt.run ?: return
        val result = attempt.result ?: return
        if (attempt.rowDone) return
        attempt.rowDone = true
        ports.update(run.with(attempt, result))
    }

    private fun Run.with(attempt: Attempt, result: ReverseCall.Result) = copy(
        status = result.status, message = text(attempt.offer, attempt.number, result), reason = null,
        actions = actions.map { if (it.id == DIAL) it.copy(done = result.status == RunStatus.DONE) else it },
    )

    private fun row(offer: LiveSip, number: String?, result: ReverseCall.Result) =
        Run("reverse-bridge", "Обратный мост", time(), result.status, text(offer, number, result))

    companion object {
        /** One line for the whole process, and the lost call of an earlier bridge may still have it. */
        private val owners = AtomicLong()
        const val DIAL = "module.dial"
        const val NUMBER = "number"
        private const val PREFIX = "Обратный мост: "

        private fun text(offer: LiveSip, number: String?, result: ReverseCall.Result) =
            "$PREFIX${offer.caller} → ${number ?: "не указан"}; ${result.seconds} с. ${result.text}"

        /** The text of the row for a call that has never begun. [number]: only a canonical one. */
        fun refusal(offer: LiveSip, number: String?, outcome: ReverseOutcome): String =
            text(offer, number, ReverseCall.Result(outcome, 0, unconfirmed = false))
    }
}
