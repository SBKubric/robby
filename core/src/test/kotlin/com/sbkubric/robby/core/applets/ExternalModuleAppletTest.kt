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
        val action = applet.actions.single()
        assertEquals("module.bridge", action.id)
        assertEquals("Мост", action.label)
        assertEquals(CallApplet.INCOMING, action.liveTriggerId)
        val selection = action.params.single()
        assertEquals("recipients", selection.key)
        assertEquals(ParamKind.TEXT, selection.kind)
        assertEquals("", selection.default)
        assertNull(BuiltInApplets.catalog.action(action.id))
    }
}
