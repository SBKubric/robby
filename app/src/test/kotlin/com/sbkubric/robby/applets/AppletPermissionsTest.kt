package com.sbkubric.robby.applets

import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Condition
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.Trigger
import kotlin.test.Test
import kotlin.test.assertEquals

class AppletPermissionsTest {

    private val receive = "android.permission.RECEIVE_SMS"
    private val send = "android.permission.SEND_SMS"

    private val toTelegram = Scenario("in", "SMS в Telegram", trigger = Trigger("sms.in"), actions = listOf(Action("telegram.send")))
    private val reply = Scenario("reply", "Ответ по SMS", trigger = Trigger("sms.in"), actions = listOf(Action("sms.send")))
    private val pulse = Scenario(
        id = "pulse",
        name = "Пульс по SMS",
        trigger = Trigger("system.schedule"),
        conditions = listOf(Condition("call.active")),
        actions = listOf(Action("system.notify"), Action("sms.send")),
    )

    @Test
    fun `sending an SMS needs its own permission, and receiving one still needs only RECEIVE_SMS`() {
        assertEquals(listOf(send), AppletPermissions.forElement("sms.send"))
        assertEquals(listOf(receive), AppletPermissions.forElement("sms.in"))
        assertEquals(emptyList(), AppletPermissions.forElement("telegram.send"))
    }

    @Test
    fun `enabled scenarios need the permissions of their triggers, conditions and actions, each once`() {
        assertEquals(listOf(receive), AppletPermissions.neededBy(listOf(toTelegram)), "no sending, no SEND_SMS")
        assertEquals(listOf(receive, send), AppletPermissions.neededBy(listOf(toTelegram, reply)))
        assertEquals(listOf("android.permission.READ_PHONE_STATE", send), AppletPermissions.neededBy(listOf(pulse)))
        assertEquals(listOf(receive), AppletPermissions.neededBy(listOf(toTelegram, pulse.copy(enabled = false), reply.copy(enabled = false))))
    }
}
