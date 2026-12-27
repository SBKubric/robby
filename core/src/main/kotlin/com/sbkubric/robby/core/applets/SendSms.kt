package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.engine.ActionPerformer
import com.sbkubric.robby.core.engine.ActionResult

/** Port: asks the phone to send one SMS, a long text as several parts, and waits for what the phone says. */
fun interface SmsSender {
    suspend fun send(number: String, text: String): SmsSendReport
}

/** What the phone said about one SMS. */
sealed interface SmsSendReport {
    /** Every part was handed to the mobile network. */
    data object Sent : SmsSendReport

    /** [code] is the phone's own error code, if it gave one that says more than the [failure]. */
    data class NotSent(val failure: SmsFailure, val code: Int? = null) : SmsSendReport
}

/**
 * Why an SMS was not sent. A [temporary] failure is worth another attempt; any other fails this SMS for good.
 * The [reason] is shown in the activity log as is.
 */
enum class SmsFailure(
    val reason: String,
    val temporary: Boolean = false,
    /**
     * Nothing went out for certain: the failure passes by itself, or the phone refused the SMS before the radio.
     * Such an SMS takes no place in the limit and leaves no mark of a sending begun. Not so for a failure that does
     * not say how far the SMS got (a refusal that may be the operator's, a part sent, no answer, an unknown code).
     */
    val certainlyNotSent: Boolean = temporary,
) {
    NO_SERVICE("Нет мобильной сети", temporary = true),
    RADIO_OFF("Мобильная связь выключена", temporary = true),
    NO_SIM("SIM-карты нет или она не готова", temporary = true),
    BUSY("Телефон сейчас не может отправить SMS", temporary = true),
    NO_PERMISSION("Нет разрешения на отправку SMS", certainlyNotSent = true),
    BAD_NUMBER("Неверный номер получателя SMS", certainlyNotSent = true),
    NOT_ALLOWED("Телефон или оператор запретили отправку SMS на этот номер"),

    /** Android's own guard against mass sending, which asks the user. */
    ANDROID_LIMIT("Android остановил отправку: слишком много SMS подряд", certainlyNotSent = true),

    /** Android finds no SIM to send the SMS with, and it will not until the owner chooses one. */
    NO_SMS_SIM("Нет SIM для отправки SMS: выберите SIM по умолчанию для SMS в настройках телефона", certainlyNotSent = true),
    PARTLY_SENT("SMS ушло не полностью"),
    NO_ANSWER("Телефон не сообщил, отправлено ли SMS"),
    OTHER("Телефон не отправил SMS"),
}

/**
 * Performs `sms.send`: checks the recipient, asks the [guard] whether this action may send (once for a run's action,
 * and within the app's limit), hands the SMS to the phone and turns its answer into the action's result — a temporary
 * failure waits in the delivery queue, any other fails the run with its reason.
 *
 * A wrong recipient and an empty text are refused before the guard is asked. When the phone's answer says for certain
 * that nothing went out ([SmsFailure.certainlyNotSent]), the mark is taken off and the place in the limit given back,
 * whether the failure is temporary or not. After anything else — and when the app is stopped while it waits for the
 * phone's answer — the mark stays, and the action performed again (the run's result was not recorded) does not send.
 */
class SendSms(private val sender: SmsSender, private val guard: SmsSendGuard) : ActionPerformer {

    override suspend fun perform(params: Map<String, String>, key: String): ActionResult {
        val number = params[SmsApplet.P_NUMBER].orEmpty().filterNot { it.isWhitespace() || it in "-()" }
        if (!NUMBER.matches(number)) return ActionResult.Failed(SmsFailure.BAD_NUMBER.reason)
        val text = params[SmsApplet.P_TEXT].orEmpty()
        if (text.isBlank()) return ActionResult.Failed("Пустой текст SMS")

        when (guard.begin(key)) {
            SmsSendGuard.Decision.SEND -> Unit
            SmsSendGuard.Decision.OVER_LIMIT -> return ActionResult.Failed(OVER_LIMIT)
            SmsSendGuard.Decision.OUTCOME_UNKNOWN -> return ActionResult.Failed(OUTCOME_UNKNOWN)
        }
        return when (val report = sender.send(number, text)) {
            SmsSendReport.Sent -> ActionResult.Done("SMS отправлено на $number")
            is SmsSendReport.NotSent -> {
                val failure = report.failure
                if (failure.certainlyNotSent) guard.notSent(key)
                val reason = failure.reason + report.code?.let { " (код $it)" }.orEmpty()
                if (failure.temporary) ActionResult.Retry(reason) else ActionResult.Failed(reason)
            }
        }
    }

    private companion object {
        /** A phone number or a short number: digits, with `+` before an international one. */
        val NUMBER = Regex("""\+?\d+""")

        val OVER_LIMIT = "Предел отправки: не больше ${SmsSendGuard.MAX_MESSAGES} SMS за " +
            "${SmsSendGuard.WINDOW.toMinutes()} минут. Это SMS не отправлено."

        const val OUTCOME_UNKNOWN = "Исход отправки SMS неизвестен: Robby был перезапущен во время отправки. Повторно не отправлено."
    }
}
