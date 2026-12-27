package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.applet.ActionSpec
import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applet.Filter
import com.sbkubric.robby.core.applet.ParamKind
import com.sbkubric.robby.core.applet.ParamSpec
import com.sbkubric.robby.core.applet.TriggerSpec
import com.sbkubric.robby.core.applet.Variable

/**
 * SMS: an incoming one starts a scenario, and a scenario can send one — the fallback when there is no internet or
 * a connector is broken. The Android receiver and sender live in `:app`; what a sending comes to is [SendSms].
 */
object SmsApplet {
    const val ID = "sms"
    const val INCOMING = "sms.in"
    const val SEND = "sms.send"
    const val SENDER = "sms.sender"
    const val TEXT = "sms.text"

    /** Param keys of [SEND]. */
    const val P_NUMBER = "number"
    const val P_TEXT = "text"

    val applet = Applet(
        id = ID,
        name = "SMS",
        triggers = listOf(
            TriggerSpec(
                id = INCOMING,
                label = "Входящее SMS",
                params = listOf(
                    ParamSpec("sender", "Отправитель (пусто — любой)", filter = Filter.Equals(SENDER)),
                    ParamSpec("text", "Текст содержит (пусто — любой)", filter = Filter.Contains(TEXT)),
                ),
                variables = listOf(Variable(SENDER, "900"), Variable(TEXT, "Код 1234. Никому не сообщайте его")),
            ),
        ),
        actions = listOf(
            ActionSpec(
                id = SEND,
                label = "Отправить SMS",
                params = listOf(
                    ParamSpec(P_NUMBER, "Номер получателя", ParamKind.TEMPLATE),
                    ParamSpec(P_TEXT, "Текст", ParamKind.TEMPLATE),
                ),
                messageParam = P_TEXT,
                ownQueue = true,
            ),
        ),
    )
}

/** Telegram connector: a bot that writes to one group. The HTTP part lives in `:app`. */
object TelegramApplet {
    const val ID = "telegram"
    const val SEND = "telegram.send"
    const val TEXT = "text"

    val applet = Applet(
        id = ID,
        name = "Telegram",
        actions = listOf(
            ActionSpec(SEND, "Отправить сообщение в группу", listOf(ParamSpec(TEXT, "Текст", ParamKind.TEMPLATE)), messageParam = TEXT),
        ),
        isConnector = true,
    )
}

object BuiltInApplets {
    val catalog = AppletCatalog(
        listOf(SystemApplet.applet, BatteryApplet.applet, SmsApplet.applet, CallApplet.applet, TelegramApplet.applet),
    )
}
