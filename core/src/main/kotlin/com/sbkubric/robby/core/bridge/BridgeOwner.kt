package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.applets.CallApplet
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.applets.LiveCall
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.Outcome
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.CallBridge.StartRejection
import com.sbkubric.robby.core.engine.Event as TriggerEvent
import com.sbkubric.robby.core.engine.LiveActionPort
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus

/**
 * Sole driver of [bridge]. Supply in-memory snapshots only; [moduleReady] means trusted and
 * connected. [nowMillis] uses the same monotonic clock as CallWatch.
 *
 * [send] enqueues in order under the owner lock, including WakeAt. Never block or call back
 * inline. Throw only when NOT enqueued; report subsequent failures via [onEvent]. Adapters
 * must revalidate targets, trust and deadlines at execution. AudioReady means BOTH media legs.
 *
 * [complete] queues ActivityLog.update on the original Run outside the lock. Refusals during
 * tryStart are recorded by HandleEvent instead, never by both.
 */
class BridgeOwner(
    private val bridge: CallBridge,
    private val nowMillis: () -> Long,
    isCurrent: (LiveCall) -> Boolean,
    directory: () -> SipDirectory?,
    sipReady: () -> Boolean,
    moduleReady: () -> Boolean,
    private val send: (Effect) -> Unit,
    private val setupTimeoutDetail: () -> String? = { null },
    /** Null unless the module was lost with a GSM call that it had answered for this bridge. */
    private val moduleLostDetail: () -> String? = { null },
    private val complete: (Run) -> Unit,
) : LiveActionPort {
    // Loss of a snapshot must not grant authority or strand an accepted call.
    private val isCurrent = { call: LiveCall -> snapshot { isCurrent(call) } == true }
    private val directory = { snapshot(directory) }
    private val sipReady = { snapshot(sipReady) == true }
    private val moduleReady = { snapshot(moduleReady) == true }

    private inline fun <T> snapshot(read: () -> T): T? = try {
        read()
    } catch (_: Exception) {
        null
    }

    private class Attempt(val call: LiveCall, val run: Run) {
        // The setup WakeAt supersedes the ringing deadline. CallBridge stops checking it
        // at StartAudio, but the adapter still owes us an acknowledgement by then.
        var deadline = Long.MAX_VALUE
        var audio: SipDialog? = null
        var connected = false
        var sipLost = false
        var finalStatus: Int? = null
    }

    private var active: Attempt? = null
    // A refusal before bridge.start also consumes the offer, even if settings change.
    private var lastOfferedId = 0L

    @Synchronized
    override fun tryStart(event: TriggerEvent, run: Run): LiveStart {
        val action = run.actions.singleOrNull()
        if (event.triggerId != CallApplet.INCOMING || action?.id != ExternalModuleApplet.BRIDGE || action.done ||
            run.id <= 0 || run.test || run.late || run.status != RunStatus.FAILED
        ) return LiveStart.Rejected("Для моста нужен входящий звонок и одно действие «Мост».")
        val call = event.liveCall?.takeIf(isCurrent) ?: return LiveStart.Rejected("Нет входящего звонка.")
        if (call.id <= lastOfferedId) return LiveStart.Rejected("Этот звонок уже обработан.")
        lastOfferedId = call.id
        if (!sipReady()) return LiveStart.Rejected("SIP недоступен.")
        if (!moduleReady()) return LiveStart.Rejected("Нет связи с доверенным модулем.")
        val selection = action.params[ExternalModuleApplet.RECIPIENTS].orEmpty()
        val recipients = directory()?.recipients(selection).orEmpty()
        if (recipients.isEmpty()) return LiveStart.Rejected("Проверьте получателей моста.")
        val effects = bridge.start(call.id, call.sinceMillis, nowMillis(), recipients)
        val rejection = effects.singleOrNull() as? Effect.StartRejected
        if (rejection != null) {
            val reason = when (rejection.reason) {
                StartRejection.BUSY -> "Линия занята."
                StartRejection.EXPIRED -> "Время ожидания ответа истекло."
                StartRejection.STALE_ID, StartRejection.INVALID_TIME -> "Звонок устарел."
                StartRejection.NO_RECIPIENTS -> "Проверьте получателей моста."
            }
            return LiveStart.Rejected(reason)
        }
        active = Attempt(call, run)
        val failure = dispatch(effects)
        return if (failure == null) LiveStart.Accepted else LiveStart.Rejected(checkNotNull(failure.message))
    }

    fun onEvent(event: Event) {
        synchronized(this) { handle(event) }?.let(complete)
    }

    /** Keep delivering the setup timer and ATA reply if cancellation races an outstanding ATA. */
    fun cancel() {
        synchronized(this) { active?.let { handle(Event.Cancel(it.call.id)) } }?.let(complete)
    }

    private fun handle(event: Event): Run? {
        val id = event.callId
        val now = nowMillis()
        val attempt = active?.takeIf { it.call.id == id } ?: return dispatch(bridge.onEvent(event, now))
        if (event is Event.InviteFailed) attempt.finalStatus = event.status?.takeIf { it in 300..699 }
        val stop = when {
            !moduleReady() -> Event.ModuleLost(id)
            event is Event.GsmEnded || event is Event.GsmTakenLocally || event is Event.ModuleLost ||
                event is Event.SoundTaken -> null
            attempt.audio != null && !attempt.connected && now >= attempt.deadline -> Event.AudioReady(id, false)
            !sipReady() -> {
                attempt.sipLost = true
                Event.Cancel(id)
            }
            else -> null
        }
        // Forward the original callback too: a late SIP dialog needs BYE, and an in-flight
        // ATA reply may prove ownership even after cancellation.
        val first = stop?.let { bridge.onEvent(it, now) }.orEmpty()
        return dispatch(first + bridge.onEvent(event, now))
    }

    /** Confirm actual two-way attachment, not media readiness or acceptance of StartAudio. */
    fun onAudioStarted(callId: Long, dialog: SipDialog) {
        synchronized(this) {
            val attempt = active ?: return
            if (attempt.call.id != callId || attempt.audio != dialog || attempt.connected) return
            val result = handle(Event.Wake(callId))
            if (result == null) attempt.connected = true
            result
        }?.let(complete)
    }

    private fun dispatch(effects: List<Effect>): Run? {
        var failed = false
        var result: Run? = null
        for (effect in effects) {
            when (effect) {
                is Effect.Finished -> {
                    val attempt = checkNotNull(active)
                    active = null
                    result = if (failed) attempt.sendFailure() else attempt.result(effect.outcome)
                }
                is Effect.StartRejected -> error("Unexpected rejection")
                // Best effort, even if a previous release failed. A stale BYE must never cancel a new call.
                is Effect.CloseSip, is Effect.CancelInvite, is Effect.StopAudio, is Effect.HangUpGsm -> {
                    val allowed = effect !is Effect.HangUpGsm || moduleReady()
                    if (!allowed || !enqueue(effect)) failed = true
                }
                else -> {
                    blocked(effect)?.let { return dispatch(bridge.onEvent(it, nowMillis())) }
                    if (failed || !enqueue(effect)) {
                        val attempt = checkNotNull(active)
                        // A rejected enqueue definitely did not issue ATA; do not wait for proof.
                        val stop = if (effect is Effect.AnswerGsm) {
                            Event.GsmAnswerRejected(effect.callId)
                        } else Event.Cancel(effect.callId)
                        dispatch(bridge.onEvent(stop, nowMillis()))
                        return attempt.sendFailure()
                    }
                    if (effect is Effect.WakeAt) active?.deadline = effect.deadlineMillis
                    if (effect is Effect.StartAudio) active?.audio = effect.dialog
                }
            }
        }
        return result
    }

    private fun Attempt.sendFailure() = run.copy(message = "Не удалось передать команду моста.")

    private fun enqueue(effect: Effect): Boolean = try {
        send(effect)
        true
    } catch (_: Exception) {
        false
    }

    private fun blocked(effect: Effect): Event? {
        val incoming = effect is Effect.Invite || effect is Effect.CheckIncoming || effect is Effect.AnswerGsm
        if (!incoming && effect !is Effect.StartAudio) return null
        val id = effect.callId
        return when {
            !moduleReady() -> Event.ModuleLost(id)
            !sipReady() -> {
                active?.sipLost = true
                if (effect is Effect.AnswerGsm) Event.GsmAnswerRejected(id) else Event.Cancel(id)
            }
            incoming && !isCurrent(checkNotNull(active).call) -> Event.GsmTakenLocally(id)
            effect is Effect.AnswerGsm && nowMillis() >= effect.beforeMillis -> Event.GsmAnswerRejected(id)
            else -> null
        }
    }

    private fun Attempt.result(outcome: Outcome): Run {
        if (connected && (outcome == Outcome.GSM_ENDED || outcome == Outcome.SIP_ENDED || outcome == Outcome.SOUND_TAKEN)) {
            val note = BRIDGED
            return run.copy(
                status = RunStatus.DONE, message = if (outcome == Outcome.SOUND_TAKEN) SOUND_TAKEN else note,
                actions = listOf(run.actions.single().copy(done = true, note = note)),
            )
        }
        if (sipLost) return run.copy(message = "Связь с SIP потеряна.")
        val reason = when (outcome) {
            Outcome.CANCELLED -> return run.copy(status = RunStatus.CANCELLED, message = "Мост отменён.")
            Outcome.RING_TIMEOUT -> "Время ожидания ответа истекло."
            Outcome.SETUP_TIMEOUT -> setupTimeoutDetail() ?: "Время подключения моста истекло."
            Outcome.GSM_ENDED, Outcome.SIP_ENDED -> ENDED_EARLY
            Outcome.GSM_TAKEN_LOCALLY -> "Звонок больше не доступен для ответа."
            Outcome.CALL_WAITING -> "Поступил второй звонок."
            Outcome.MODULE_LOST -> moduleLostDetail() ?: "Потеряна связь с внешним модулем."
            Outcome.NO_ACCEPTED_INVITE -> finalStatus?.let { "Вызов не принят. Последний статус SIP: $it." }
                ?: "Вызов не принят. Конечный статус SIP неизвестен."
            Outcome.AUDIO_LOST -> "Аудиоканал моста недоступен."
            Outcome.SOUND_TAKEN -> SOUND_TAKEN
            Outcome.ATA_REJECTED -> "Модуль не ответил на звонок."
            Outcome.CHECK_REJECTED -> "Внешний модуль отклонил проверку входящего вызова."
            Outcome.CHECK_EXPIRED -> "Подтверждение входящего вызова от модуля пришло слишком поздно."
        }
        return run.copy(message = reason)
    }

    internal companion object {
        const val BRIDGED = "Мост установлен."
        const val ENDED_EARLY = "Звонок завершён до подключения моста."
        const val SOUND_TAKEN = "Звук переведён на телефон; вызов оставлен на телефоне."
    }
}
