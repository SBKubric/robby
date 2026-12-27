package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.core.bridge.SipAccount
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallSettingsTest {
    @Test
    fun absentOrStaleRecipientsNeverExpandToTheDirectory() {
        val accounts = listOf(SipAccount("alice", "Alice"), SipAccount("bob", "Bob"))
        val choices = BridgeRecipients(accounts)
        assertEquals(emptySet(), choices.resolve(""))
        assertEquals(emptySet(), choices.resolve("only:alice,missing"))
        assertEquals("only:", choices.only(emptySet()))
        assertEquals("only:alice,bob", choices.only(setOf("bob", "alice")))
        assertEquals(setOf("alice", "bob"), choices.resolve("all"))
    }

    @Test
    fun enablingRequiresACompleteBridgeConfiguration() {
        fun issue(settings: CallSettings) = settings.validationError()?.name
        val defaults = CallSettings(enabled = true)
        assertEquals("ADDRESS", issue(defaults))
        val paired = defaults.copy(address = "12:34:56:78:9A:BC")
        assertEquals("SIP_PASSWORD", issue(paired))
        val registered = paired.copy(sipPassword = "synthetic-test-password")
        assertEquals("ACCOUNTS", issue(registered))
        assertNull(issue(registered.copy(accounts = listOf(SipAccount("alice", "Alice")))))
    }

    @Test
    fun nothingAsksTheOwnerForAWirelessNetworkAnyMore() {
        val wireless = Regex("wi-?fi|ssid|LOCAL_NETWORK|ServerSocket|DatagramSocket|ConnectivityManager", RegexOption.IGNORE_CASE)
        val sources = listOf(
            "res/values/calls.xml", "AndroidManifest.xml", "kotlin/com/sbkubric/robby/ui/settings/CallSettingsScreen.kt",
            "kotlin/com/sbkubric/robby/applets/bridge/CallSettings.kt", "kotlin/com/sbkubric/robby/applets/bridge/ServerBridge.kt",
        ).map { File("src/main", it) } + File("src/main/kotlin/com/sbkubric/robby/applets/module").listFiles().orEmpty()
        assertTrue(sources.size > 5)
        for (file in sources) assertEquals(null, wireless.find(file.readText())?.value, file.name)
    }

    @Test
    fun newSettingsAreDisabledWithA25SecondTimeout() {
        val settings = CallSettings()
        assertEquals(false, settings.enabled)
        assertEquals(25, settings.timeoutSeconds)
        assertNull(settings.validationError())
    }
}
