package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialEnd
import com.sbkubric.robby.core.module.DialRefusal
import com.sbkubric.robby.core.module.DialState

/** What becomes of a call from the phone: for the activity log, and for SIP as long as it has not been answered. */
enum class ReverseOutcome(val status: RunStatus, val sip: Int, val text: String) {
    ENDED(RunStatus.DONE, 480, "Звонок завершён."),
    FORBIDDEN(RunStatus.FAILED, 403, "Учётке запрещено звонить через телефон-сервер."),
    BAD_NUMBER(RunStatus.FAILED, 403, "Номер не разрешён."),
    OFF(RunStatus.FAILED, 480, "Мост выключен или не настроен."),
    BUSY(RunStatus.FAILED, 486, "Линия занята."),
    UPDATING(RunStatus.FAILED, 480, "Обновляется прошивка модуля."),
    NOT_CONNECTED(RunStatus.FAILED, 480, "Внешний модуль не подключён."),
    NOT_READY(RunStatus.FAILED, 480, "Внешний модуль не готов."),
    OUTDATED(RunStatus.FAILED, 480, "Нужна прошивка модуля не ниже 0.2.0-rc1."),
    NOT_QUIET(RunStatus.FAILED, 480, "Не удалось подтвердить, что линия свободна."),
    NO_SCENARIO(RunStatus.SKIPPED, 404, "Нет подходящего сценария для звонка с SIM."),
    UNAVAILABLE(RunStatus.FAILED, 480, "Абонент временно недоступен."),
    PARTY_BUSY(RunStatus.FAILED, 486, "Абонент занят."),
    NO_ANSWER(RunStatus.FAILED, 480, "Абонент не отвечает."),
    EXPIRED(RunStatus.FAILED, 480, "Истекло время ожидания ответа абонента."),
    CANCELLED(RunStatus.CANCELLED, 480, "Звонящий отменил вызов."),
    REVOKED(RunStatus.CANCELLED, 480, "Обратный мост отменён настройкой или сценарием."),
    NOT_CONFIRMED(RunStatus.FAILED, 480, "Внешний модуль не подтвердил вызов."),
    UNPROVED(RunStatus.FAILED, 480, "Не удалось подтвердить свой вызов; GSM-вызов не тронут."),
    SOUND_TAKEN(RunStatus.FAILED, 480, "Звук ушёл на телефон; GSM-вызов оставлен."),
    SIP_FAILED(RunStatus.FAILED, 480, "Не удалось установить SIP-вызов."),
    NO_SOUND(RunStatus.FAILED, 480, "Звук моста не запустился."),
    LOST(RunStatus.FAILED, 480, "Управление вызовом потеряно."),
}

/**
 * One call from the phone: a SIP call that has got the line, up to the moment the line may go to someone else. Pure, for one
 * sequential owner; reads no clock. All times are of one monotonic clock and say when a thing happened, not when it is heard
 * of here: a deadline is over only with [Event.Wake], which the owner delivers after everything that had come before it.
 */
class ReverseCall(receivedAt: Long) {
    sealed interface Event {
        /** A live scenario has the permitted number, and the module is bound. */
        data class Chosen(val at: Long) : Event
        /** The owner gives up before it has asked for the number to be dialled. */
        data class Refused(val outcome: ReverseOutcome, val at: Long) : Event
        data class Replied(val status: Int, val sent: Boolean, val at: Long) : Event
        data class Dialled(val at: Long) : Event
        /** Null: the SIP call is gone, and the reason is still to come. */
        data class NotDialled(val outcome: ReverseOutcome?, val at: Long) : Event
        data class Progress(val state: DialState, val at: Long) : Event
        data class SipEnded(val reason: SipEnd, val at: Long) : Event
        /** The SIP call has turned out to be gone instead of taking our 180 or 200. Its [SipEnded] is still to come and tells why. */
        data class SipGone(val at: Long) : Event
        data class SipMedia(val ready: Boolean, val at: Long) : Event
        data class GsmMedia(val ready: Boolean) : Event
        data class SipStarted(val started: Boolean, val at: Long) : Event
        data class GsmStarted(val started: Boolean) : Event
        /** A second GSM call. Which one a hangup would end is anybody's guess. */
        data class OtherCall(val at: Long) : Event
        data class ModuleLost(val at: Long) : Event
        data class Revoked(val at: Long) : Event
        data class Wake(val deadline: Long) : Event
    }

    sealed interface Effect {
        /** 180, 200 or the refusal of a call that has not been answered. */
        data class Reply(val status: Int) : Effect
        data class Dial(val before: Long) : Effect
        /** The only command of its kind for this call. */
        data object EndGsm : Effect
        /** Again after SCO has come back before the module had started; [sip] only the first time. */
        data class StartAudio(val sip: Boolean) : Effect
        data object StopAudio : Effect
        data object CloseSip : Effect
        data class WakeAt(val deadline: Long) : Effect
        /** Once. */
        data class Finished(val result: Result) : Effect
        /** Once, with or after [Finished]: the line is no longer needed. */
        data object Free : Effect
    }

    /** [seconds]: from the answer to the first thing that ended the call. [unconfirmed]: the GSM call may go on. */
    data class Result(val outcome: ReverseOutcome, val seconds: Long, val unconfirmed: Boolean) {
        val status: RunStatus get() = if (unconfirmed && outcome == ReverseOutcome.ENDED) RunStatus.FAILED else outcome.status
        val text: String get() = if (unconfirmed) outcome.text + " Отбой GSM не подтверждён." else outcome.text
    }

    private enum class Phase {
        /** For a scenario; for `180` to leave; for the writer's decision about the number. */
        DECIDING, RINGING, DIALLING,
        /** SIP was gone before the number left. Only the reason is still to come: see [Event.SipGone]. */
        GONE,
        DIALLED, STARTED, OWNED, ANSWERED,
        /** SIP is over, and the module has been asked to end the GSM call. */
        STOPPING,
        /** Told already, but the lost module may still be ending the GSM call. */
        HELD,
        OVER,
    }

    private var phase = Phase.DECIDING
    private var deadline = receivedAt + DECISION_MS
    private var answerBy = Long.MAX_VALUE
    private var answeredAt: Long? = null
    private var result: Result? = null
    private var sipOver = false
    // SIP has been stopped by a sign of its end, so its reason comes only with [Event.SipEnded]. [result] says what it is without one.
    private var sipReasonOpen = false
    private var gsmVerdict: Boolean? = null // Meanwhile the GSM call is over; true: unconfirmed.
    private var gsmLost = false // Its module has gone, so the line has to wait.
    private var goneOutcome = ReverseOutcome.SIP_FAILED
    private var otherCall = false
    private var sipMedia = false
    private var gsmMedia = false
    private var audioAsked = false
    private var sipStarted = false
    private var gsmStarted = false
    private var gsmEverStarted = false

    /** The number may still leave. */
    val dialling: Boolean get() = phase == Phase.DIALLING

    /** It has been told to end or has lost its module, and only waits for the line. */
    val draining: Boolean get() = phase == Phase.STOPPING || phase == Phase.HELD

    /** Whether sound may pass. */
    val flows: Boolean get() = phase == Phase.ANSWERED && sipStarted && gsmStarted

    fun start(): List<Effect> = listOf(Effect.WakeAt(deadline))

    fun onEvent(event: Event): List<Effect> = when (phase) {
        Phase.OVER -> emptyList()
        Phase.HELD -> if (event == Event.Wake(deadline)) free() else emptyList()
        Phase.STOPPING -> stopping(event)
        Phase.GONE -> gone(event)
        else -> {
            val at = when (event) {
                is Event.Chosen -> event.at
                is Event.Replied -> event.at
                is Event.Progress -> event.at
                else -> Long.MIN_VALUE
            }
            // Whatever came earlier has been heard of already, so the deadline is over even if its Wake is still to come.
            if (at >= deadline) expire() + onEvent(event) else going(event)
        }
    }

    private fun going(event: Event): List<Effect> = when (event) {
        is Event.Chosen -> if (phase == Phase.DECIDING) {
            phase = Phase.RINGING
            listOf(Effect.Reply(180))
        } else emptyList()
        is Event.Refused -> stop(event.outcome, event.at)
        is Event.Replied -> when {
            event.status == 180 && phase == Phase.RINGING -> if (event.sent) {
                phase = Phase.DIALLING
                listOf(Effect.Dial(event.at + DIAL_MS), wakeAt(event.at + DIAL_MS))
            } else stop(ReverseOutcome.SIP_FAILED, event.at)
            event.status == 200 && !event.sent -> stop(ReverseOutcome.SIP_FAILED, event.at)
            else -> emptyList()
        }
        is Event.Dialled -> if (phase == Phase.DIALLING) {
            phase = Phase.DIALLED
            listOf(wakeAt(event.at + PROOF_MS))
        } else emptyList()
        is Event.NotDialled -> {
            phase = if (event.outcome == null) Phase.GONE else Phase.RINGING // Nothing to end, only SIP.
            if (event.outcome == null) emptyList() else stop(event.outcome, event.at)
        }
        is Event.Progress -> progress(event.state, event.at)
        is Event.SipEnded -> {
            sipOver = true
            stop(event.reason.outcome(own = ReverseOutcome.SIP_FAILED), event.at)
        }
        is Event.SipGone -> if (phase == Phase.RINGING) {
            phase = Phase.GONE
            emptyList()
        } else {
            sipOver = true
            stopBySign(ReverseOutcome.SIP_FAILED, event.at)
        }
        is Event.SipMedia -> {
            sipMedia = event.ready
            if (!sipMedia && sipStarted) stopBySign(ReverseOutcome.LOST, event.at) else startAudio()
        }
        is Event.GsmMedia -> {
            gsmMedia = event.ready
            startAudio()
        }
        is Event.SipStarted -> {
            sipStarted = event.started
            if (!sipStarted) stopBySign(if (gsmEverStarted) ReverseOutcome.LOST else ReverseOutcome.NO_SOUND, event.at) else sounding()
        }
        is Event.GsmStarted -> {
            gsmStarted = event.started
            if (gsmStarted) gsmEverStarted = true
            sounding()
        }
        is Event.OtherCall -> {
            otherCall = true // Whether the GSM call has been left alone is for the module to say.
            stop(ReverseOutcome.LOST, event.at, endGsm = false)
        }
        is Event.ModuleLost -> lost(event.at)
        is Event.Revoked -> stop(ReverseOutcome.REVOKED, event.at)
        is Event.Wake -> if (event.deadline == deadline) expire() else emptyList()
    }

    private fun progress(state: DialState, at: Long): List<Effect> = when (state.phase) {
        DialState.Phase.STARTED -> {
            phase = Phase.STARTED // It proves nothing, so the deadline of the first proof stays.
            answerBy = at + ANSWER_MS
            emptyList()
        }
        DialState.Phase.OWNED -> {
            phase = Phase.OWNED
            listOf(wakeAt(answerBy))
        }
        DialState.Phase.ANSWERED -> {
            phase = Phase.ANSWERED
            answeredAt = at
            listOf(Effect.Reply(200), wakeAt(at + SOUND_MS)) + startAudio()
        }
        DialState.Phase.REFUSED -> ended(checkNotNull(state.refusal).outcome(), false, at)
        DialState.Phase.END -> {
            val end = checkNotNull(state.end)
            ended(end.outcome(), end == DialEnd.UNCONFIRMED, at)
        }
    }

    /** [own]: what the end that we have asked for ourselves is a part of. It is no reason. */
    private fun SipEnd.outcome(own: ReverseOutcome) = when (this) {
        SipEnd.CANCEL_BEFORE_200 -> ReverseOutcome.CANCELLED
        SipEnd.REMOTE_BYE -> if (answeredAt == null) ReverseOutcome.CANCELLED else ReverseOutcome.ENDED
        SipEnd.TRANSPORT_LOST -> ReverseOutcome.LOST
        SipEnd.LOCAL_END -> own
    }

    private fun DialRefusal.outcome() = when (this) {
        DialRefusal.BUSY -> ReverseOutcome.BUSY
        DialRefusal.UPDATING -> ReverseOutcome.UPDATING
        DialRefusal.NUMBER -> ReverseOutcome.BAD_NUMBER
        DialRefusal.NOT_IDLE -> ReverseOutcome.NOT_QUIET
        DialRefusal.NOT_ACCEPTED -> ReverseOutcome.UNAVAILABLE
    }

    /** Of a call that nobody here has stopped. */
    private fun DialEnd.outcome(): ReverseOutcome {
        val answered = answeredAt != null
        return when (this) {
            DialEnd.ENDED, DialEnd.UNAVAILABLE -> if (answered) ReverseOutcome.ENDED else ReverseOutcome.UNAVAILABLE
            DialEnd.BUSY -> if (answered) ReverseOutcome.ENDED else ReverseOutcome.PARTY_BUSY
            DialEnd.NO_ANSWER -> if (answered) ReverseOutcome.ENDED else ReverseOutcome.NO_ANSWER
            DialEnd.CANCELLED -> ReverseOutcome.LOST
            DialEnd.EXPIRED -> ReverseOutcome.EXPIRED
            DialEnd.UNPROVED -> ReverseOutcome.UNPROVED
            DialEnd.SOUND_TAKEN -> ReverseOutcome.SOUND_TAKEN
            DialEnd.UNCONFIRMED -> ReverseOutcome.LOST
            DialEnd.NO_SOUND -> ReverseOutcome.NO_SOUND
        }
    }

    private fun startAudio(): List<Effect> {
        if (phase != Phase.ANSWERED || !sipMedia || !gsmMedia || gsmEverStarted) return emptyList()
        return listOf(Effect.StartAudio(sip = !audioAsked)).also { audioAsked = true }
    }

    private fun sounding(): List<Effect> {
        if (flows) deadline = Long.MAX_VALUE
        return emptyList()
    }

    private fun wakeAt(time: Long): Effect {
        deadline = time
        return Effect.WakeAt(time)
    }

    private fun expire(): List<Effect> = stop(when (phase) {
        Phase.DECIDING -> ReverseOutcome.NO_SCENARIO
        Phase.RINGING -> ReverseOutcome.SIP_FAILED
        Phase.DIALLING -> ReverseOutcome.LOST
        Phase.DIALLED, Phase.STARTED -> ReverseOutcome.NOT_CONFIRMED
        Phase.OWNED -> ReverseOutcome.EXPIRED
        else -> ReverseOutcome.NO_SOUND
    }, deadline)

    private fun decide(outcome: ReverseOutcome, at: Long) {
        result = Result(outcome, answeredAt?.let { (at - it).coerceAtLeast(0) / 1_000 } ?: 0, unconfirmed = false)
    }

    /** The first reason stays, and SIP does not wait for GSM. */
    private fun closeSip(outcome: ReverseOutcome, at: Long): List<Effect> = buildList {
        decide(outcome, at)
        if (audioAsked) add(Effect.StopAudio)
        if (!sipOver) add(if (answeredAt == null) Effect.Reply(outcome.sip) else Effect.CloseSip)
    }

    private fun stop(outcome: ReverseOutcome, at: Long, endGsm: Boolean = true): List<Effect> {
        val closing = closeSip(outcome, at)
        if (phase == Phase.DECIDING || phase == Phase.RINGING || phase == Phase.GONE) return closing + finished(false) + free()
        phase = Phase.STOPPING
        return closing + listOfNotNull(Effect.EndGsm.takeIf { endGsm }, wakeAt(at + DRAIN_MS))
    }

    /** SIP tells of its end piece by piece: the sound may stop before the dialog is over. */
    private fun stopBySign(outcome: ReverseOutcome, at: Long): List<Effect> {
        sipReasonOpen = true
        return stop(outcome, at)
    }

    private fun gone(event: Event): List<Effect> = when (event) {
        is Event.SipEnded -> {
            sipOver = true
            stop(event.reason.outcome(own = goneOutcome), event.at)
        }
        is Event.Revoked -> {
            goneOutcome = ReverseOutcome.REVOKED // Whoever has ended SIP was the first, unless it was us.
            emptyList()
        }
        is Event.Wake -> if (event.deadline == deadline) stop(goneOutcome, deadline) else emptyList()
        else -> emptyList()
    }

    private fun ended(outcome: ReverseOutcome, unconfirmed: Boolean, at: Long): List<Effect> =
        closeSip(outcome, at) + finished(unconfirmed) + free()

    private fun lost(at: Long): List<Effect> {
        if (phase == Phase.DECIDING || phase == Phase.RINGING) return stop(ReverseOutcome.NOT_CONNECTED, at)
        val closing = closeSip(ReverseOutcome.LOST, at)
        phase = Phase.HELD
        return closing + finished(true) + wakeAt(at + DRAIN_MS)
    }

    private fun stopping(event: Event): List<Effect> = when (event) {
        is Event.SipEnded -> {
            sipOver = true
            if (sipReasonOpen) result = result?.let { it.copy(outcome = event.reason.outcome(own = it.outcome)) }
            sipReasonOpen = false
            gsmVerdict?.let { gsmOver(it, gsmLost) } ?: emptyList()
        }
        is Event.NotDialled -> gsmOver(unconfirmed = false)
        is Event.Progress -> when (event.state.phase) {
            DialState.Phase.REFUSED -> gsmOver(unconfirmed = false)
            DialState.Phase.END -> {
                if (otherCall && event.state.end == DialEnd.UNPROVED) result = result?.copy(outcome = ReverseOutcome.UNPROVED)
                gsmOver(event.state.end in UNCONFIRMING)
            }
            else -> emptyList()
        }
        is Event.ModuleLost -> gsmOver(unconfirmed = true, lost = true)
        is Event.Wake -> if (event.deadline == deadline) finished(gsmVerdict ?: true) + free() else emptyList()
        else -> emptyList()
    }

    /** The first word about it counts, and it waits for the reason of SIP's end. */
    private fun gsmOver(unconfirmed: Boolean, lost: Boolean = false): List<Effect> {
        if (sipReasonOpen) {
            if (gsmVerdict == null) {
                gsmVerdict = unconfirmed
                gsmLost = lost
            }
            return emptyList()
        }
        if (!lost) return finished(unconfirmed) + free()
        phase = Phase.HELD
        return listOf(finished(unconfirmed))
    }

    private operator fun Effect.plus(others: List<Effect>) = listOf(this) + others

    private fun finished(unconfirmed: Boolean): Effect {
        val known = checkNotNull(result)
        // These two say already that the GSM call has been left alone.
        val news = unconfirmed && known.outcome != ReverseOutcome.UNPROVED && known.outcome != ReverseOutcome.SOUND_TAKEN
        return Effect.Finished(known.copy(unconfirmed = news))
    }

    private fun free(): List<Effect> {
        phase = Phase.OVER
        return listOf(Effect.Free)
    }

    companion object {
        internal const val DECISION_MS = 2_000L
        private const val DIAL_MS = 1_000L
        private const val PROOF_MS = 22_000L
        private const val ANSWER_MS = 60_000L
        private const val SOUND_MS = 5_000L
        /** How long a call that has been stopped or has lost its module may keep the line. */
        const val DRAIN_MS = 33_000L
        private val UNCONFIRMING = setOf(DialEnd.UNPROVED, DialEnd.SOUND_TAKEN, DialEnd.UNCONFIRMED)
    }
}
