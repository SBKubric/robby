package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.applet.ActionSpec
import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.ParamSpec

object ExternalModuleApplet {
    const val ID = "module"
    const val BRIDGE = "module.bridge"
    const val RECIPIENTS = "recipients"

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
        ),
    )
}
