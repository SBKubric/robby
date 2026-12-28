package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.module.DialState

/**
 * One forward bridge, driven by one sequential owner. This class does not read clocks or run I/O.
 * Sample `nowMillis` when dispatching, not when a callback was queued. Dispatch in monotonic order.
 * Consume each effect list in order without waiting for network replies. Keep callbacks and effects
 * scoped to the original attempt (`callId`); never re-label a late callback with the current ID.
 * The owner checks the live incoming marker and trusted module before [start].
 */
class CallBridge(
    private val ringTimeoutMillis: Long = 25_000,
    private val setupTimeoutMillis: Long = 5_000,
) {
    init {
        require(ringTimeoutMillis > 0 && setupTimeoutMillis > 0) { "Bridge timeouts must be positive" }
    }

    enum class StartRejection { STALE_ID, BUSY, NO_RECIPIENTS, INVALID_TIME, EXPIRED }

    enum class Outcome {
        RING_TIMEOUT, SETUP_TIMEOUT, GSM_ENDED, GSM_TAKEN_LOCALLY, CALL_WAITING, MODULE_LOST, SIP_ENDED, CANCELLED,
        NO_ACCEPTED_INVITE, AUDIO_LOST, ATA_REJECTED, CHECK_REJECTED, CHECK_EXPIRED,
        SOUND_TAKEN,
    }

    /** A specific established dialog, not the recipient's INVITE transaction. */
    data class SipDialog(val recipient: String, val id: String) {
        override fun toString() = "SipDialog($id)" // A login has no place in a trace.
    }

    /** Fixed diagnostic categories only. Never pass a native dump or remote reason phrase to the log. */
    enum class MediaWait {
        STREAM, SRTP, CODEC, PROBE,
        /** The transport report has no ICE line for the audio stream. */
        ICE_ABSENT, ICE_RUNNING, ICE_FAILED, ICE_UNEXPECTED, SRTP_INACTIVE,
        /** The path is usable, but no protected audio arrived: after ICE, or after an answer without ICE. */
        NO_RTP, NO_RTP_PLAIN,
    }

    /** [REFUSED]: by the owner's last check or because the module has reported a call. */
    enum class NotDialledReason { REFUSED, LATE, CHANNEL_LOST }

    sealed interface Event {
        val callId: Long

        data class Wake(override val callId: Long) : Event
        data class SipProvisional(override val callId: Long, val recipient: String) : Event
        /** Final failure of the recipient's invitation, not failure of just one fork. */
        data class InviteFailed(override val callId: Long, val recipient: String, val status: Int? = null) : Event
        /** Established dialog, not 180/183. PJSIP handles ACKs even for losing or late dialogs. */
        data class SipConfirmed(override val callId: Long, val dialog: SipDialog) : Event
        data class SipMediaPending(override val callId: Long, val dialog: SipDialog, val reason: MediaWait) : Event
        data class SipEnded(override val callId: Long, val dialog: SipDialog) : Event
        /** Fresh reply to [Effect.CheckIncoming]: HFP sees this exact call ringing, with no competitor. */
        data class IncomingConfirmed(override val callId: Long) : Event
        data class IncomingCheckFailed(override val callId: Long, val expired: Boolean) : Event
        /** Correlated proof that ATA took effect and made this exact GSM call active. Not OK or OFFHOOK alone. */
        data class GsmAnswered(override val callId: Long) : Event
        /** ATA was not executed. An unknown outcome or missing reply is not a rejection. */
        data class GsmAnswerRejected(override val callId: Long) : Event
        /** Readiness of the current attempt's audio path, not just an unscoped SCO notification. */
        data class AudioReady(override val callId: Long, val ready: Boolean) : Event
        data class GsmEnded(override val callId: Long) : Event
        /** The module has confirmed a late CHUP, see [Effect.HangUpGsm.late]. May come after [GsmEnded]. */
        data class GsmHungUp(override val callId: Long) : Event
        /** The module has not sent CHUP, late or not: the call may go on, and it is the owner's now. */
        data class GsmHangupRefused(override val callId: Long) : Event
        /** Local answer or loss of the exact GSM target (e.g. the user switched to another call). */
        data class GsmTakenLocally(override val callId: Long) : Event
        /** The sound of our own GSM call has left the module: someone goes on talking on the phone, or the call is ending. */
        data class SoundTaken(override val callId: Long) : Event
        /** Another call is waiting; does not by itself change which call is active. */
        data class CallWaiting(override val callId: Long) : Event
        /** Trusted control was lost. Any previous proof of ownership can no longer authorize CHUP. */
        data class ModuleLost(override val callId: Long) : Event
        data class Cancel(override val callId: Long) : Event

        // Only for calls from the phone, see [ReverseCall]. Each accepted [Effect.Dial] is followed by exactly one of the
        // first two, before anything else about this call.
        /** The number may have reached the module. */
        data class Dialled(override val callId: Long, val atMillis: Long) : Event
        data class NotDialled(override val callId: Long, val reason: NotDialledReason) : Event
        /** [atMillis]: when the record came, however late it is applied. */
        data class DialProgress(override val callId: Long, val state: DialState, val atMillis: Long) : Event
    }

    sealed interface Effect {
        val callId: Long

        data class StartRejected(override val callId: Long, val reason: StartRejection) : Effect
        data class Invite(override val callId: Long, val recipient: String) : Effect
        /** Schedule a [Event.Wake] at this absolute deadline; no need to deliver after completion. */
        data class WakeAt(override val callId: Long, val deadlineMillis: Long) : Effect
        data class CancelInvite(override val callId: Long, val recipient: String) : Effect
        /** Idempotent BYE by (callId, dialog), including for attempts already finished. */
        data class CloseSip(override val callId: Long, val dialog: SipDialog) : Effect
        data class CheckIncoming(override val callId: Long) : Effect
        /** At execution, recheck trust, exact ringing target, no competitor and `now < beforeMillis`. */
        data class AnswerGsm(override val callId: Long, val beforeMillis: Long) : Effect
        /** Attach only to this confirmed GSM target and SIP dialog while both and the audio path are current. */
        data class StartAudio(override val callId: Long, val dialog: SipDialog) : Effect
        data class StopAudio(override val callId: Long) : Effect
        /**
         * At execution, require a trusted link and proof CHUP targets only this owned call. Otherwise do nothing.
         * [late]: the attempt is over, so also require the sound to be with the module, and keep to a time limit.
         */
        data class HangUpGsm(override val callId: Long, val late: Boolean = false) : Effect
        /** Leaves only if the owner still permits it, the line is quiet and `now < beforeMillis`. [HangUpGsm] ends such a call. */
        data class Dial(override val callId: Long, val number: String, val beforeMillis: Long) : Effect {
            override fun toString() = "Dial($callId)"
        }
        /** Terminal result of an accepted attempt, not an acknowledgement that effects executed. */
        data class Finished(override val callId: Long, val outcome: Outcome) : Effect
    }

    private enum class Phase { RINGING, CHECKING, ANSWERING, OWNED, BRIDGED, DRAINING }

    private class Session(val callId: Long, val ringDeadline: Long, val pending: MutableSet<String>) {
        var phase = Phase.RINGING
        var winner: SipDialog? = null
        var setupDeadline = Long.MAX_VALUE
        var audioReady = false
        var drainOutcome: Outcome? = null
        val ownsGsm: Boolean get() = phase == Phase.OWNED || phase == Phase.BRIDGED
    }

    private var session: Session? = null
    private var latestCallId = 0L
    // The last attempt, if it has ended while its ATA might have been under way. Should the answer be proved after all,
    // nobody but us would put GSM down. The module's link holds the time limit and the exact target.
    private var unprovedAnswer: Long? = null

    /** [sinceMillis] is the first ring in the same clock as [nowMillis]; [recipients] is validated by SipDirectory. */
    fun start(callId: Long, sinceMillis: Long, nowMillis: Long, recipients: Set<String>): List<Effect> {
        if (callId <= latestCallId) return listOf(Effect.StartRejected(callId, StartRejection.STALE_ID))
        latestCallId = callId
        if (session != null) return listOf(Effect.StartRejected(callId, StartRejection.BUSY))
        if (recipients.isEmpty()) return listOf(Effect.StartRejected(callId, StartRejection.NO_RECIPIENTS))
        if (nowMillis < sinceMillis) return listOf(Effect.StartRejected(callId, StartRejection.INVALID_TIME))
        val ringDeadline = deadline(sinceMillis, ringTimeoutMillis)
        if (nowMillis >= ringDeadline) return listOf(Effect.StartRejected(callId, StartRejection.EXPIRED))

        val call = Session(callId, ringDeadline, recipients.sorted().toMutableSet())
        session = call
        unprovedAnswer = null // Another call: the previous one has ended.
        return call.pending.map { Effect.Invite(callId, it) } + Effect.WakeAt(callId, call.ringDeadline)
    }

    fun onEvent(event: Event, nowMillis: Long): List<Effect> {
        val call = session?.takeIf { it.callId == event.callId } ?: return closeLateSip(event) + releaseLateGsm(event)

        // Clear invalid ownership before checking a timeout that could otherwise request CHUP.
        val invalidated = when (event) {
            is Event.GsmEnded -> Outcome.GSM_ENDED
            is Event.GsmTakenLocally -> Outcome.GSM_TAKEN_LOCALLY
            is Event.CallWaiting -> if (call.ownsGsm) null else Outcome.CALL_WAITING
            is Event.ModuleLost -> Outcome.MODULE_LOST
            is Event.SoundTaken -> if (call.ownsGsm) Outcome.SOUND_TAKEN else null
            else -> null
        }
        if (invalidated != null) return finish(call, invalidated)
        timeout(call, nowMillis)?.let { outcome ->
            val effects = finish(call, call.drainOutcome ?: outcome, releaseGsm = true)
            if (call.phase == Phase.ANSWERING || call.phase == Phase.DRAINING) unprovedAnswer = call.callId
            if (event is Event.SipConfirmed && event.dialog == call.winner) return effects
            return effects + closeLateSip(event) + releaseLateGsm(event)
        }
        if (call.phase == Phase.DRAINING) return when (event) {
            is Event.GsmAnswered -> {
                call.phase = Phase.OWNED
                finish(call, checkNotNull(call.drainOutcome), releaseGsm = true)
            }
            is Event.GsmAnswerRejected -> finish(call, checkNotNull(call.drainOutcome))
            else -> closeLateSip(event)
        }

        return when (event) {
            is Event.SipConfirmed -> confirmSip(call, event, nowMillis)
            is Event.Cancel -> stop(call, Outcome.CANCELLED)
            is Event.InviteFailed -> if (call.pending.remove(event.recipient) && call.pending.isEmpty()) {
                finish(call, Outcome.NO_ACCEPTED_INVITE)
            } else emptyList()
            is Event.SipEnded -> if (call.winner == event.dialog) {
                call.winner = null
                stop(call, Outcome.SIP_ENDED)
            } else emptyList()
            is Event.IncomingCheckFailed -> if (call.phase == Phase.CHECKING) {
                finish(call, if (event.expired) Outcome.CHECK_EXPIRED else Outcome.CHECK_REJECTED)
            } else emptyList()
            is Event.IncomingConfirmed -> if (call.phase == Phase.CHECKING) {
                call.phase = Phase.ANSWERING
                listOf(Effect.AnswerGsm(call.callId, minOf(call.ringDeadline, call.setupDeadline)))
            } else emptyList()
            is Event.GsmAnswered -> if (call.phase == Phase.ANSWERING) {
                call.phase = Phase.OWNED
                startAudioIfReady(call)
            } else emptyList()
            is Event.GsmAnswerRejected -> if (call.phase == Phase.ANSWERING) {
                finish(call, Outcome.ATA_REJECTED)
            } else emptyList()
            is Event.AudioReady -> {
                if (!event.ready && call.phase == Phase.BRIDGED) return finish(call, Outcome.AUDIO_LOST, releaseGsm = true)
                call.audioReady = event.ready
                startAudioIfReady(call)
            }
            else -> emptyList()
        }
    }

    private fun confirmSip(call: Session, event: Event.SipConfirmed, nowMillis: Long): List<Effect> {
        if (call.winner == event.dialog) return emptyList()
        if (!call.pending.remove(event.dialog.recipient)) return closeLateSip(event)
        call.winner = event.dialog
        call.phase = Phase.CHECKING
        call.setupDeadline = deadline(nowMillis, setupTimeoutMillis)
        return cancelInvites(call) + Effect.CheckIncoming(call.callId) + Effect.WakeAt(call.callId, call.setupDeadline)
    }

    private fun closeLateSip(event: Event): List<Effect> =
        if (event is Event.SipConfirmed) listOf(Effect.CloseSip(event.callId, event.dialog)) else emptyList()

    /** Neither SIP nor sound comes back: a proof that comes after the end can only put GSM down, and only once. */
    private fun releaseLateGsm(event: Event): List<Effect> {
        if (event.callId != unprovedAnswer) return emptyList()
        when (event) {
            is Event.GsmAnswered, is Event.GsmAnswerRejected, is Event.GsmEnded, is Event.GsmTakenLocally,
            is Event.CallWaiting, is Event.ModuleLost -> unprovedAnswer = null
            else -> return emptyList()
        }
        return if (event is Event.GsmAnswered) listOf(Effect.HangUpGsm(event.callId, late = true)) else emptyList()
    }

    private fun timeout(call: Session, nowMillis: Long): Outcome? = when {
        (call.phase == Phase.RINGING || call.phase == Phase.CHECKING) && nowMillis >= call.ringDeadline -> Outcome.RING_TIMEOUT
        call.phase != Phase.BRIDGED && nowMillis >= call.setupDeadline -> Outcome.SETUP_TIMEOUT
        else -> null
    }

    private fun startAudioIfReady(call: Session): List<Effect> {
        if (call.phase != Phase.OWNED || !call.audioReady) return emptyList()
        call.phase = Phase.BRIDGED
        return listOf(Effect.StartAudio(call.callId, checkNotNull(call.winner)))
    }

    private fun stop(call: Session, outcome: Outcome): List<Effect> {
        if (call.phase != Phase.ANSWERING) return finish(call, outcome, releaseGsm = true)
        // ATA might have reached HFP. Close SIP immediately, but wait only until the existing setup deadline for proof.
        call.phase = Phase.DRAINING
        call.drainOutcome = outcome
        val winner = call.winner
        call.winner = null
        return winner?.let { listOf(Effect.CloseSip(call.callId, it)) }.orEmpty()
    }

    private fun finish(call: Session, outcome: Outcome, releaseGsm: Boolean = false): List<Effect> = buildList {
        session = null
        if (call.phase == Phase.BRIDGED) add(Effect.StopAudio(call.callId))
        addAll(cancelInvites(call))
        call.winner?.let { add(Effect.CloseSip(call.callId, it)) }
        if (releaseGsm && call.ownsGsm) add(Effect.HangUpGsm(call.callId))
        add(Effect.Finished(call.callId, outcome))
    }

    private fun cancelInvites(call: Session): List<Effect> =
        call.pending.map { Effect.CancelInvite(call.callId, it) }.also { call.pending.clear() }

    private fun deadline(sinceMillis: Long, timeoutMillis: Long): Long =
        sinceMillis.coerceAtMost(Long.MAX_VALUE - timeoutMillis) + timeoutMillis
}
