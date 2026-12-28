package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.TriggerSpec
import com.sbkubric.robby.core.applet.Variable

/**
 * The SIP connector: Robby's own account on the SIP server, set up in the call settings. A call that comes to it with
 * a number, from an account that may call through the server phone, is the «Входящий SIP-вызов». The adapter in `:app`
 * reports it only after it has checked who calls and that the number may be dialled; a refused call is no event.
 */
object SipApplet {
    const val ID = "sip"
    const val INCOMING = "sip.incoming"

    /** Variables: the login of the calling account, and the number it asks for in the canonical form `+7…`. */
    const val CALLER = "sip.caller"
    const val NUMBER = "sip.number"

    val applet = Applet(
        id = ID,
        name = "SIP",
        triggers = listOf(
            TriggerSpec(INCOMING, "Входящий SIP-вызов", variables = listOf(Variable(CALLER, "office"), Variable(NUMBER, "+73000000000"))),
        ),
        isConnector = true,
    )
}
