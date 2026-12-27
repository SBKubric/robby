package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleLegTest {
    private var problem: ModuleClosure? = null
    private var ready = true
    private val leg = ModuleLeg(dispatch = { ready }, ready = { ready }, problem = { problem })
    private val audio = "Звук 7 с. Модуль→Robby 350/200, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. Robby→модуль 348/90, пропущено 2, в пути до 6. SIP→Robby 349/90. Robby→SIP 350/200."

    private fun described(message: String) =
        leg.describe(Run("scenario", "Мост", Instant.EPOCH, RunStatus.FAILED, message)).message

    @Test
    fun `a lost channel is explained and warns only after an answer`() {
        problem = ModuleClosure.UNCONFIRMED
        assertEquals("Потеряна связь с внешним модулем: модуль 2 секунды не подтверждал звук.", described("Потеряна связь с внешним модулем."))
        leg.send(Effect.AnswerGsm(1, 100))
        assertEquals(
            "Потеряна связь с внешним модулем: модуль 2 секунды не подтверждал звук. Вызов мог остаться активным на телефоне.\n$audio",
            described("Потеряна связь с внешним модулем.\n$audio"),
        )
        // The next call starts afresh.
        assertFalse("остаться" in described("Потеряна связь с внешним модулем.").orEmpty())
    }

    @Test
    fun `a channel lost during the bridge's own call needs no warning but the reason`() {
        val lost = "Связь с модулем потеряна. Завершение GSM-вызова не подтверждено; проверьте телефон."
        leg.send(Effect.AnswerGsm(1, 100))
        assertEquals(lost, described(lost))
        problem = ModuleClosure.UNCONFIRMED
        leg.send(Effect.AnswerGsm(2, 100))
        assertEquals("$lost Причина: модуль 2 секунды не подтверждал звук.\n$audio", described("$lost\n$audio"))
        assertFalse("остаться" in described("Потеряна связь с внешним модулем.").orEmpty())
    }

    @Test
    fun `a late report about an earlier channel does not concern the call of the next one`() {
        assertTrue(leg.concerns(lostChannel = 1), "Nothing has begun yet, so there is nothing to protect")
        leg.begin(channel = 2)
        assertFalse(leg.concerns(lostChannel = 1))
        assertTrue(leg.concerns(lostChannel = 2))
        assertTrue(leg.concerns(lostChannel = 3), "A call never goes over to another channel")
    }

    @Test
    fun `any other outcome stays as it is`() {
        problem = ModuleClosure.CLOSED
        leg.send(Effect.AnswerGsm(1, 100))
        assertEquals("Мост установлен.\n$audio", described("Мост установлен.\n$audio"))
    }

    @Test
    fun `a refusal tells the owner what to do`() {
        assertEquals("Нет связи с внешним модулем.", leg.refusal())
        problem = ModuleClosure.OUTDATED
        assertEquals("Нет связи с внешним модулем: обновите прошивку модуля.", leg.refusal())
    }

    @Test
    fun `stopping the audio of a lost channel is not a failure of its own`() {
        assertTrue(leg.send(Effect.StopAudio(1)))
        ready = false
        assertTrue(leg.send(Effect.StopAudio(1)))
        assertFalse(leg.send(Effect.HangUpGsm(1)))
    }

    @Test
    fun `the reasons differ from each other`() {
        assertEquals(ModuleClosure.entries.size, ModuleClosure.entries.map { it.text }.toSet().size)
        assertEquals("Обновите прошивку модуля.", ModuleClosure.OUTDATED.sentence)
    }
}
