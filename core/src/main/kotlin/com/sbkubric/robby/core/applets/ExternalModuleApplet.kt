package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.applet.ActionSpec
import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.ParamKind
import com.sbkubric.robby.core.applet.ParamSpec
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.ScenarioDraft
import com.sbkubric.robby.core.scenario.Trigger

/**
 * The external module's live actions; each needs its own scenario and is performed at the moment of its event only.
 * «Мост» takes an incoming GSM call to SIP recipients; «Позвонить с SIM» (the reverse bridge) dials a number for an
 * incoming SIP call. Who may call and which numbers may be dialled is decided by the call settings, not here.
 */
object ExternalModuleApplet {
    const val ID = "module"
    const val BRIDGE = "module.bridge"
    const val RECIPIENTS = "recipients"

    /** «Позвонить с SIM», and its param: the number to dial, a template (usually `{sip.number}`). */
    const val DIAL = "module.dial"
    const val NUMBER = "number"

    val applet = Applet(
        id = ID,
        name = "Внешний модуль",
        actions = listOf(
            ActionSpec(
                id = BRIDGE,
                label = "Мост",
                params = listOf(ParamSpec(RECIPIENTS, "Получатели (all или only:логин,логин)")),
                liveTriggerId = CallApplet.INCOMING,
            ),
            ActionSpec(
                id = DIAL,
                label = "Позвонить с SIM",
                params = listOf(ParamSpec(NUMBER, "Номер", ParamKind.TEMPLATE)),
                liveTriggerId = SipApplet.INCOMING,
            ),
        ),
        needsSetup = true,
    )

    /**
     * What the editor suggests for the reverse bridge: «Входящий SIP-вызов → Позвонить с SIM» on the number asked for.
     * Only a draft: it is not saved until the owner saves it, and it is saved switched off.
     */
    fun reverseBridgeDraft(): ScenarioDraft = ScenarioDraft(
        name = "Обратный мост",
        enabled = false,
        trigger = Trigger(SipApplet.INCOMING),
        actions = listOf(Action(DIAL, mapOf(NUMBER to "{${SipApplet.NUMBER}}"))),
    )
}
