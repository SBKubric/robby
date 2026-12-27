package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.applets.LiveCall
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.MediaWait
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.engine.Event as TriggerEvent
import com.sbkubric.robby.core.engine.LiveActionPort
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import kotlinx.coroutines.CompletableDeferred

internal fun mediaWaitText(reason: MediaWait): String = when (reason) {
    MediaWait.STREAM -> "нет активного двустороннего потока."
    MediaWait.SRTP -> "не подтверждено шифрование SRTP."
    MediaWait.CODEC -> "не согласован G.711 (PCMU/PCMA)."
    MediaWait.PROBE -> "не удалось прочитать состояние аудио."
    MediaWait.ICE_ABSENT -> "не удалось прочитать состояние ICE."
    MediaWait.ICE_RUNNING -> "проверка соединения ICE не завершилась."
    MediaWait.ICE_FAILED -> "проверка соединения ICE не прошла."
    MediaWait.ICE_UNEXPECTED -> "неожиданное состояние ICE."
    MediaWait.SRTP_INACTIVE -> "шифрование SRTP не активно."
    MediaWait.NO_RTP -> "соединение ICE установлено, но звук от получателя не приходит."
    MediaWait.NO_RTP_PLAIN -> "получатель ответил без ICE, звук от него не приходит."
}

/** Joins one pair of adapters. All callbacks must enqueue only; never perform I/O or call back inline. */
class BridgeSession(
    directory: SipDirectory,
    timeoutMillis: Long,
    private val nowMillis: () -> Long,
    private val isCurrent: (LiveCall) -> Boolean,
    private val sipReady: () -> Boolean,
    /** What the SIP side knows at this very moment: its events about the dialog may still be waiting for [onEvent]. */
    private val sipUsable: (Long, SipDialog) -> Boolean,
    private val moduleReady: () -> Boolean,
    private val bind: (Long) -> Boolean,
    private val release: (Long) -> Unit,
    private val toSip: (Effect) -> Boolean,
    private val toModule: (Effect) -> Boolean,
    private val schedule: (Effect.WakeAt) -> Unit,
    /** Once for each attempt, and once more for the same Run if the module's verdict on the hangup has to be added. */
    private val complete: (Run) -> Unit,
) : LiveActionPort {
    private class Attempt(val call: LiveCall, val scenarioId: String) {
        val finished = CompletableDeferred<Unit>()
        var bound = false
        var ended = false
        var winner: SipDialog? = null
        var checked = false
        var answerQueued = false
        var answered = false
        var ownsGsm = false
        var answerBefore = 0L
        var sipMedia = false
        var waitingFor: MediaWait? = null
        var moduleMedia = false
        var attaching = false
        var sipStarted = false
        var moduleStarted = false
        val counters = BridgeAudioCounters()
        var audioSince: Long? = null

        fun timeoutDetail(): String = when {
            answered && !moduleMedia -> "GSM принят, но не подключился звук Bluetooth."
            answered -> "GSM принят, но пропал звук SIP."
            answerQueued -> "Модуль не подтвердил ответ на GSM-вызов вовремя."
            checked -> "Модуль не подтвердил входящий вызов вовремя."
            else -> "Получатель ответил, но звук SIP не готов: " +
                (waitingFor?.let(::mediaWaitText) ?: "нет подтверждения от SIP-клиента.")
        }

        /** The outcome comes first; the audio summary of a call that had audio takes its own line. */
        fun describe(run: Run, now: Long): Run {
            val since = audioSince ?: return run
            return run.copy(message = listOfNotNull(run.message, counters.summary((now - since) / 1_000)).joinToString("\n"))
        }
    }

    private var current: Attempt? = null
    private var confirming: SipDialog? = null
    /** The last few attempts. A verdict takes seconds at most, but other calls may have come and gone meanwhile. */
    private val reported = object : LinkedHashMap<Long, Run>() {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Run>) = size > 4
    }
    @Volatile private var audio: Effect.StartAudio? = null
    @Volatile private var counted: Attempt? = null
    private val owner = BridgeOwner(
        CallBridge(timeoutMillis), nowMillis, isCurrent, { directory }, sipReady, moduleReady, ::send,
        setupTimeoutDetail = { current?.timeoutDetail() },
        moduleLostDetail = { MODULE_LOST_IN_CALL.takeIf { current?.ownsGsm == true } },
    ) { run ->
        val described = current?.describe(run, nowMillis()) ?: run
        current?.let { reported[it.call.id] = described }
        clear()
        complete(described)
    }

    @Synchronized
    override fun tryStart(event: TriggerEvent, run: Run): LiveStart {
        if (current != null) return LiveStart.Rejected("Линия занята.")
        val call = event.liveCall ?: return LiveStart.Rejected("Нет входящего звонка.")
        current = Attempt(call, run.scenarioId)
        val start = owner.tryStart(event, run)
        if (start !is LiveStart.Accepted) clear()
        return start
    }

    private fun clear() {
        val attempt = current ?: return
        audio = null
        counted = null
        current = null
        try {
            if (attempt.bound) release(attempt.call.id)
        } finally {
            attempt.finished.complete(Unit)
        }
    }

    /** After revoking admission, wait without holding a lock for any in-flight ATA result. */
    suspend fun awaitIdle() {
        val finished = synchronized(this) { current?.finished }
        finished?.await()
    }

    @Synchronized
    fun cancel(scenarioId: String? = null) {
        val attempt = current ?: return
        if (scenarioId == null || scenarioId == attempt.scenarioId) onEvent(Event.Cancel(attempt.call.id))
    }

    @Synchronized
    fun onEvent(event: Event) {
        // The end of the call is no verdict: anyone may have ended it.
        if (event is Event.GsmHungUp) return amend(event.callId, HUNG_UP_LATE)
        if (event is Event.GsmHangupRefused) return amend(event.callId, HANGUP_REFUSED)
        val attempt = current?.takeIf { it.call.id == event.callId }
        if (event is Event.SoundTaken && attempt == null) return amend(event.callId, BridgeOwner.SOUND_TAKEN)
        if (event is Event.GsmEnded && attempt == null) soundNotTaken(event.callId)
        if (event is Event.SipMediaPending) {
            if (attempt?.winner == event.dialog && !attempt.sipMedia) attempt.waitingFor = event.reason
            return
        }
        // The module forgets the binding before reporting idle, so it cannot accept a subsequent STOP.
        if (event is Event.GsmEnded) attempt?.ended = true
        if ((event is Event.IncomingConfirmed || event is Event.IncomingCheckFailed) && attempt?.checked != true) return
        if (event is Event.GsmAnswered && attempt?.answerQueued == true && nowMillis() < attempt.answerBefore) {
            attempt.answered = true
        }
        if (event is Event.GsmAnswered || event is Event.Cancel ||
            (event is Event.SipEnded && event.dialog == attempt?.winner)
        ) attempt?.answerBefore = 0L
        confirming = (event as? Event.SipConfirmed)?.dialog
        try {
            owner.onEvent(event)
        } finally {
            confirming = null
        }
        // Whoever proves the answer to a bridge that has not ended by that hands the call over to it.
        if (event is Event.GsmAnswered && attempt != null && current === attempt && attempt.answerQueued) attempt.ownsGsm = true
    }

    private fun amend(id: Long, line: String) {
        val run = reported.remove(id) ?: return
        val amended = run.copy(message = listOfNotNull(run.message, line).joinToString("\n"))
        if (line == BridgeOwner.SOUND_TAKEN) reported[id] = amended // This verdict may be withdrawn.
        complete(amended)
    }

    /** Android puts SCO down before it tells the end of a call, so a call that ends right away was not moved anywhere. */
    private fun soundNotTaken(id: Long) {
        val lines = reported[id]?.message.orEmpty().lines()
        if (BridgeOwner.SOUND_TAKEN !in lines) return
        val run = checkNotNull(reported.remove(id))
        val outcome = if (run.status == RunStatus.DONE) BridgeOwner.BRIDGED else BridgeOwner.ENDED_EARLY
        val instead = if (lines.first() == BridgeOwner.SOUND_TAKEN) listOf(outcome) else emptyList()
        complete(run.copy(message = (instead + (lines - BridgeOwner.SOUND_TAKEN)).joinToString("\n")))
    }

    @Synchronized
    fun mayAnswer(id: Long): Boolean {
        val attempt = current?.takeIf { it.call.id == id } ?: return false
        val winner = attempt.winner ?: return false
        return attempt.sipMedia && sipUsable(id, winner) && nowMillis() < attempt.answerBefore && isCurrent(attempt.call) && sipReady() && moduleReady()
    }

    @Synchronized
    fun sipMedia(id: Long, dialog: SipDialog, ready: Boolean) {
        val attempt = current?.takeIf { it.call.id == id && it.winner == dialog } ?: return
        attempt.sipMedia = ready
        owner.onEvent(Event.AudioReady(id, ready && attempt.moduleMedia))
        // A 200 without usable encrypted media must never pick up the GSM call.
        if (current !== attempt || !ready || attempt.checked) return
        if (!isCurrent(attempt.call)) return owner.onEvent(Event.GsmTakenLocally(id))
        attempt.checked = toModule(Effect.CheckIncoming(id))
        if (!attempt.checked) owner.onEvent(Event.ModuleLost(id))
    }

    @Synchronized
    fun moduleMedia(id: Long, ready: Boolean) {
        val attempt = current?.takeIf { it.call.id == id } ?: return
        attempt.moduleMedia = ready
        owner.onEvent(Event.AudioReady(id, ready && attempt.sipMedia))
    }

    @Synchronized
    fun sipStarted(id: Long, dialog: SipDialog, started: Boolean) {
        val attempt = current?.takeIf { it.call.id == id && it.winner == dialog && it.attaching } ?: return
        attempt.sipStarted = started
        attached(attempt, started)
    }

    @Synchronized
    fun moduleStarted(id: Long, started: Boolean) {
        val attempt = current?.takeIf { it.call.id == id && it.attaching } ?: return
        attempt.moduleStarted = started
        attached(attempt, started)
    }

    private fun attached(attempt: Attempt, started: Boolean) {
        val id = attempt.call.id
        if (!started) return owner.onEvent(Event.AudioReady(id, false))
        if (attempt.audioSince == null) attempt.audioSince = nowMillis()
        if (attempt.sipStarted && attempt.moduleStarted) {
            val dialog = checkNotNull(attempt.winner)
            owner.onAudioStarted(id, dialog)
            if (current === attempt) audio = Effect.StartAudio(id, dialog)
        }
    }

    /** PCM callbacks never take the control lock. The SIP adapter also checks the dialog. */
    fun audioDialog(id: Long): SipDialog? = audio?.takeIf { it.callId == id }?.dialog

    /** Lock-free, for media threads: non-null from StartAudio until this very call completes. */
    fun audioCounters(id: Long): BridgeAudioCounters? = counted?.takeIf { it.call.id == id }?.counters

    private fun send(effect: Effect) {
        when (effect) {
            is Effect.Invite -> {
                val attempt = checkNotNull(current)
                if (!attempt.bound) {
                    check(bind(effect.callId))
                    attempt.bound = true
                }
                check(toSip(effect))
            }
            is Effect.WakeAt -> schedule(effect)
            is Effect.CancelInvite, is Effect.CloseSip -> check(toSip(effect))
            is Effect.CheckIncoming -> checkNotNull(current).winner = checkNotNull(confirming)
            is Effect.AnswerGsm -> {
                checkNotNull(current).answerBefore = effect.beforeMillis
                check(mayAnswer(effect.callId) && toModule(effect))
                checkNotNull(current).answerQueued = true
            }
            is Effect.StartAudio -> {
                checkNotNull(current).attaching = true
                counted = current // Before either adapter can start counting.
                check(toSip(effect) && toModule(effect))
            }
            is Effect.StopAudio -> {
                audio = null
                val stopped = toSip(effect)
                check((current?.ended == true || toModule(effect)) && stopped)
            }
            else -> check(toModule(effect))
        }
    }

    companion object {
        private const val HUNG_UP_LATE = "GSM снят с опозданием, трубка положена."
        private const val HANGUP_REFUSED = "Отбой отклонён модулем; проверьте телефон."
        const val MODULE_LOST_IN_CALL = "Связь с модулем потеряна. Завершение GSM-вызова не подтверждено; проверьте телефон."
    }
}
