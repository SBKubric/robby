package com.sbkubric.robby.ui.settings

import com.sbkubric.robby.applets.bridge.ServerBridge
import kotlin.test.Test
import kotlin.test.assertEquals

class AppletsToSetUpTest {
    @Test
    fun `the connectors come first, then the external module, and nothing that works without setup`() =
        assertEquals(listOf("telegram", "sip", "module"), appletsToSetUp(ServerBridge.catalog).map { it.id })
}
