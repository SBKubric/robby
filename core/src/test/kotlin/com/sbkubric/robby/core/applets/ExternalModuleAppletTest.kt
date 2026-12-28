package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.applet.ParamKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExternalModuleAppletTest {
    @Test
    fun `the incoming bridge is opt in and never defaults to all recipients`() {
        val applet = ExternalModuleApplet.applet
        assertEquals("module", applet.id)
        assertEquals("Внешний модуль", applet.name)
        val action = applet.actions.first()
        assertEquals("module.bridge", action.id)
        assertEquals("Мост", action.label)
        assertEquals(CallApplet.INCOMING, action.liveTriggerId)
        val selection = action.params.single()
        assertEquals("recipients", selection.key)
        assertEquals(ParamKind.TEXT, selection.kind)
        assertEquals("", selection.default)
        assertNull(BuiltInApplets.catalog.action(action.id))
    }

    @Test
    fun `calling with the SIM is a live action of an incoming SIP call and takes the number as a template`() {
        val applet = ExternalModuleApplet.applet
        assertEquals(listOf("module.bridge", "module.dial"), applet.actions.map { it.id })
        val action = applet.actions.last()
        assertEquals("Позвонить с SIM", action.label)
        assertEquals("sip.incoming", action.liveTriggerId)
        val number = action.params.single()
        assertEquals("number", number.key)
        assertEquals(ParamKind.TEMPLATE, number.kind)
        assertEquals("", number.default, "Nothing is dialled unless the owner says what")
        assertNull(action.messageParam)
        assertEquals(false, action.ownQueue)
        assertNull(BuiltInApplets.catalog.action(action.id))
        assertEquals(false, applet.isConnector)
    }

    @Test
    fun `the SIP connector offers the incoming SIP call with who calls and the number asked for`() {
        val applet = SipApplet.applet
        assertEquals("sip", applet.id)
        assertEquals(true, applet.isConnector, "It needs an account of the SIP server")
        val trigger = applet.triggers.single()
        assertEquals("sip.incoming", trigger.id)
        assertEquals("Входящий SIP-вызов", trigger.label)
        assertEquals(listOf("sip.caller", "sip.number"), trigger.variableNames)
        assertEquals(emptyList(), trigger.params)
        assertEquals(emptyList(), applet.actions)
        assertEquals(emptyList(), applet.conditions)
        assertNull(BuiltInApplets.catalog.trigger(trigger.id), "The phone's catalog adds it together with the module")
        // The samples that «Тест» shows are not anybody's: a login and a number of an area code nobody has.
        assertEquals(listOf("office", "+73000000000"), trigger.variables.map { it.sample })
    }
}
