package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.core.bridge.DialRules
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
    fun anAccountMayBeAllowedToCallThroughTheServerPhone() {
        val settings = CallSettings(
            enabled = true, address = "12:34:56:78:9A:BC", sipPassword = "synthetic-test-password",
            accounts = listOf(SipAccount("alice", "Alice", canCallViaSim = true), SipAccount("bob", "Bob")),
        )
        assertNull(settings.validationError())
        assertNull(settings.copy(enabled = false).validationError())
    }

    @Test
    fun reservedLoginsAreNeitherSavedNorOfferedAsRecipients() {
        for (login in listOf("robby", "anonymous")) {
            val reserved = SipAccount(login, "Reserved")
            assertEquals("ACCOUNTS", CallSettings(accounts = listOf(SipAccount("alice", "Alice"), reserved)).validationError()?.name, login)
            assertEquals("ACCOUNTS", CallSettings(accounts = listOf(reserved.copy(canCallViaSim = true))).validationError()?.name, login)

            val choices = BridgeRecipients(listOf(SipAccount("alice", "Alice"), reserved))
            assertEquals(listOf("alice"), choices.choices.map { it.login }, login)
            assertEquals(setOf("alice"), choices.resolve("all"), login)
            assertEquals(emptySet(), choices.resolve("only:$login"), login)
        }
    }

    @Test
    fun theOwnerSeesWhatNumberWouldBeDialledAndWhetherTheRulesAllowIt() {
        val rules = DialRules(allowExact = listOf("+4400000000"), denyExact = listOf("+79000000000"))
        assertEquals(DialPreview.Empty, rules.preview(""))
        assertEquals(DialPreview.Empty, rules.preview("  "))
        assertEquals(DialPreview.Allowed("+73000000000"), rules.preview("8 (300) 000-00-00"))
        assertEquals(DialPreview.Allowed("+78000000000"), rules.preview("8-800-000-00-00"))
        assertEquals(DialPreview.Allowed("+4400000000"), rules.preview("+44 00 000 000"))
        assertEquals(DialPreview.Denied("+79000000000"), rules.preview("+7 900 000-00-00"))
        assertEquals(DialPreview.Denied("+77000000000"), rules.preview("+7 700 000 00 00"))
        assertEquals(DialPreview.Denied("+78090000000"), rules.preview("8-809-000-00-00"))
        for (text in listOf("112", "73000000000", "+7 300", "0073000000000", "+73000000000;1", "{sip.number}", "tel:+73000000000")) {
            assertEquals(DialPreview.NotANumber, rules.preview(text), text)
        }
    }

    @Test
    fun anExactNumberIsListedCanonicallyInOneOfTheListsAndCanBeTakenOut() {
        val rules = DialRules()
        val allowed = rules.listing("8 (809) 000-00-00", allow = true)
        assertEquals(DialRules(allowExact = listOf("+78090000000")), allowed)
        assertEquals(DialPreview.Allowed("+78090000000"), allowed?.preview("+78090000000"))

        // Denying a number takes it out of the allowed ones, and the other way round: the owner sees one verdict.
        val denied = allowed?.listing("+7 809 000 00 00", allow = false)
        assertEquals(DialRules(denyExact = listOf("+78090000000")), denied)
        assertEquals(allowed, denied?.listing("+78090000000", allow = true))

        assertNull(rules.listing("112", allow = true), "Not a number")
        assertNull(rules.listing("", allow = false))
        assertNull(allowed?.listing("+78090000000", allow = true), "Listed already")
        assertEquals(DialRules(domesticDefault = false), DialRules(false, listOf("+78090000000")).unlisting("+78090000000"))
        assertEquals(DialRules(), denied?.unlisting("+78090000000"))
        assertEquals(allowed, allowed?.unlisting("+78000000000"), "Not listed: nothing changes")

        val numbers = (0 until 128).map { "+7300" + "%07d".format(it) }
        val full = DialRules(allowExact = numbers.take(100), denyExact = numbers.drop(100))
        assertNull(full.listing("+73010000000", allow = true), "128 in both lists")
        assertEquals(128, full.listing(numbers[0], allow = false)?.run { allowExact.size + denyExact.size }, "A move needs no room")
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
