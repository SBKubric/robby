package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.bridge.BridgeSession.Companion.MODULE_LOST_IN_CALL
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.log.Run

/**
 * Between the call logic and the module's channel: what a lost channel means for the last commands and what the
 * activity log says about it. One call at a time, like the logic itself.
 */
internal class ModuleLeg(
    private val dispatch: (Effect) -> Boolean, private val ready: () -> Boolean, private val problem: () -> ModuleClosure?,
) {
    @Volatile private var answering = false

    @Volatile private var channel = 0L

    /** The call that starts now lives and dies with this channel. */
    fun begin(channel: Long) { this.channel = channel }

    /** False: the report about the lost channel comes so late that the current call already uses a newer one. */
    fun concerns(lostChannel: Long): Boolean = lostChannel >= channel

    fun send(effect: Effect): Boolean {
        if (effect is Effect.AnswerGsm) answering = true
        // Both sides have already dropped the audio of a lost channel. A failure here would hide the real outcome.
        return dispatch(effect) || (effect is Effect.StopAudio && !ready())
    }

    fun describe(run: Run): Run {
        val answered = answering.also { answering = false }
        if (run.message?.startsWith(MODULE_LOST_IN_CALL) == true) {
            val reason = problem()?.let { " Причина: ${it.text}." }.orEmpty()
            return run.copy(message = MODULE_LOST_IN_CALL + reason + run.message.orEmpty().removePrefix(MODULE_LOST_IN_CALL))
        }
        val message = run.message?.takeIf { it.startsWith(LOST) } ?: return run
        val outcome = problem()?.let { LOST.dropLast(1) + ": ${it.text}." } ?: LOST
        // After an ATA nobody can prove any more that the call has ended, and nobody will hang up.
        val warning = if (answered) " Вызов мог остаться активным на телефоне." else ""
        return run.copy(message = outcome + warning + message.removePrefix(LOST))
    }

    fun refusal(): String = "Нет связи с внешним модулем" + (problem()?.let { ": ${it.text}" } ?: "") + "."

    private companion object {
        /** The outcome of BridgeOwner. */
        const val LOST = "Потеряна связь с внешним модулем."
    }
}
