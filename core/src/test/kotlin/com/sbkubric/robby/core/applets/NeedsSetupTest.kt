package com.sbkubric.robby.core.applets

import kotlin.test.Test
import kotlin.test.assertEquals

class NeedsSetupTest {
    @Test
    fun `connectors need setup`() {
        assertEquals(true, TelegramApplet.applet.needsSetup)
        assertEquals(true, SipApplet.applet.needsSetup)
    }

    @Test
    fun `the external module needs setup and is still no connector`() {
        assertEquals(true, ExternalModuleApplet.applet.needsSetup)
        assertEquals(false, ExternalModuleApplet.applet.isConnector)
    }

    @Test
    fun `an applet that works as it is needs none`() {
        val others = listOf(SystemApplet.applet, BatteryApplet.applet, SmsApplet.applet, CallApplet.applet)
        assertEquals(emptyList(), others.filter { it.needsSetup }.map { it.id })
    }
}
