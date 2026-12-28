package com.sbkubric.robby.ui.editor

import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applets.BuiltInApplets
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.applets.SipApplet
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.ScenarioDraft
import com.sbkubric.robby.core.scenario.ScenarioValidator
import com.sbkubric.robby.core.scenario.Trigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The editor's suggestion of «Входящий SIP-вызов → Позвонить с SIM»: a filled form, never a saved scenario. */
class ReverseBridgeSuggestionTest {
    private val phone = AppletCatalog(BuiltInApplets.catalog.applets + SipApplet.applet + ExternalModuleApplet.applet)
    private val suggested = ScenarioDraft(
        name = "Обратный мост", enabled = false, trigger = Trigger("sip.incoming"),
        actions = listOf(Action("module.dial", mapOf("number" to "{sip.number}"))),
    )

    @Test
    fun `it is offered only where both the SIP call and the dialling exist`() {
        assertEquals(suggested, reverseBridgeSuggestion(phone))
        assertEquals(emptyList(), ScenarioValidator(phone).validate(suggested))

        assertNull(reverseBridgeSuggestion(BuiltInApplets.catalog), "Robby without the calls is as it was")
        assertNull(reverseBridgeSuggestion(AppletCatalog(BuiltInApplets.catalog.applets + ExternalModuleApplet.applet)), "No SIP trigger")
        assertNull(reverseBridgeSuggestion(AppletCatalog(BuiltInApplets.catalog.applets + SipApplet.applet)), "No dialling")
    }

    @Test
    fun `it fills only a new form that the owner has not touched, and the scenario stays switched off`() {
        val filled = ScenarioDraft().filledWith(suggested, isNew = true)
        assertEquals(suggested, filled)
        assertNull(filled.id, "Not saved: the owner saves it")
        assertFalse(filled.enabled, "Not switched on: the owner switches it on")

        val named = ScenarioDraft(name = "Мой")
        assertEquals(named, named.filledWith(suggested, isNew = true))
        val started = ScenarioDraft(trigger = Trigger("sms.in"))
        assertEquals(started, started.filledWith(suggested, isNew = true))
        assertEquals(filled, filled.filledWith(suggested.copy(name = "Ещё раз"), isNew = true), "Once")
        assertEquals(ScenarioDraft(), ScenarioDraft().filledWith(suggested, isNew = false), "Never over a saved scenario that is being loaded")
    }
}
