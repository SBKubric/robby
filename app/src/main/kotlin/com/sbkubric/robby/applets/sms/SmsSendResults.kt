package com.sbkubric.robby.applets.sms

import android.app.Activity
import android.telephony.SmsManager
import com.sbkubric.robby.core.applets.SmsFailure
import com.sbkubric.robby.core.applets.SmsSendReport

/**
 * What `SmsManager` said about one SMS: the result code of the sent intent of each of its parts, `null` for a part
 * whose answer did not come in time.
 *
 * - Every part accepted: sent.
 * - Every part certainly did not go out ([SmsFailure.certainlyNotSent]: a temporary failure, or a refusal before the
 *   radio): so did the SMS. It failed for good if any part did, otherwise it is worth another attempt.
 * - Any part went out, gave no answer in time, or failed without saying how far it got (the generic failure, a ban
 *   that may be the operator's, an unknown code): the whole SMS may have gone out, and it is not sent again.
 *
 * The reason is that of the heaviest part: no answer, then a part sent, then a failure that may have gone out, then
 * a refusal for good, then a temporary failure.
 */
internal fun smsSendReport(resultCodes: List<Int?>): SmsSendReport {
    if (resultCodes.isEmpty()) return SmsSendReport.NotSent(SmsFailure.OTHER)
    val answered = resultCodes.filterNotNull()
    if (answered.size < resultCodes.size) return SmsSendReport.NotSent(SmsFailure.NO_ANSWER)
    val failed = answered.filter { it != Activity.RESULT_OK }
    if (failed.isEmpty()) return SmsSendReport.Sent
    if (failed.size < answered.size) return SmsSendReport.NotSent(SmsFailure.PARTLY_SENT)
    val code = failed.firstOrNull { !failureOf(it).certainlyNotSent }
        ?: failed.firstOrNull { !failureOf(it).temporary }
        ?: failed.first()
    val failure = failureOf(code)
    return SmsSendReport.NotSent(failure, code.takeIf { failure == SmsFailure.OTHER })
}

/**
 * Temporary is only what passes by itself: no network, the radio off, the SIM not ready, a busy modem. A code that
 * says nothing about its cause (the generic failure, a modem error) is permanent: retrying it for a day could send
 * the same paid SMS many times over.
 */
private fun failureOf(resultCode: Int): SmsFailure = when (resultCode) {
    SmsManager.RESULT_ERROR_NO_SERVICE,
    SmsManager.RESULT_NETWORK_ERROR,
    SmsManager.RESULT_RIL_NETWORK_ERR,
    SmsManager.RESULT_RIL_NETWORK_NOT_READY,
    SmsManager.RESULT_RIL_NO_NETWORK_FOUND,
    -> SmsFailure.NO_SERVICE

    SmsManager.RESULT_ERROR_RADIO_OFF,
    SmsManager.RESULT_RADIO_NOT_AVAILABLE,
    SmsManager.RESULT_RIL_RADIO_NOT_AVAILABLE,
    -> SmsFailure.RADIO_OFF

    SmsManager.RESULT_RIL_SIM_ABSENT,
    SmsManager.RESULT_RIL_SUBSCRIPTION_NOT_AVAILABLE,
    SmsManager.RESULT_RIL_INVALID_SIM_STATE,
    SmsManager.RESULT_RIL_NO_SUBSCRIPTION,
    -> SmsFailure.NO_SIM

    SmsManager.RESULT_RIL_SMS_SEND_FAIL_RETRY,
    SmsManager.RESULT_SMS_SEND_RETRY_FAILED,
    SmsManager.RESULT_SMS_SEND_FAILED_AFTER_MAX_RETRY,
    SmsManager.RESULT_RIL_REQUEST_RATE_LIMITED,
    SmsManager.RESULT_NO_MEMORY,
    SmsManager.RESULT_RIL_NO_MEMORY,
    SmsManager.RESULT_NO_RESOURCES,
    SmsManager.RESULT_RIL_NO_RESOURCES,
    SmsManager.RESULT_INVALID_STATE,
    SmsManager.RESULT_RIL_INVALID_STATE,
    SmsManager.RESULT_RIL_INVALID_MODEM_STATE,
    SmsManager.RESULT_SMS_BLOCKED_DURING_EMERGENCY,
    SmsManager.RESULT_RIL_SIMULTANEOUS_SMS_AND_CALL_NOT_ALLOWED,
    SmsManager.RESULT_RIL_BLOCKED_DUE_TO_CALL,
    SmsManager.RESULT_RIL_SIM_BUSY,
    SmsManager.RESULT_RIL_DEVICE_IN_USE,
    -> SmsFailure.BUSY

    SmsManager.RESULT_ERROR_NULL_PDU,
    SmsManager.RESULT_INVALID_ARGUMENTS,
    SmsManager.RESULT_RIL_INVALID_ARGUMENTS,
    -> SmsFailure.BAD_NUMBER

    SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE,
    SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
    SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED,
    SmsManager.RESULT_NETWORK_REJECT,
    SmsManager.RESULT_RIL_NETWORK_REJECT,
    SmsManager.RESULT_OPERATION_NOT_ALLOWED,
    SmsManager.RESULT_RIL_OPERATION_NOT_ALLOWED,
    SmsManager.RESULT_RIL_ACCESS_BARRED,
    SmsManager.RESULT_USER_NOT_ALLOWED,
    -> SmsFailure.NOT_ALLOWED

    SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> SmsFailure.ANDROID_LIMIT

    // What SmsManager answers (Android 12 too) when it finds no subscription to send with: no SIM is chosen for SMS.
    SmsManager.RESULT_NO_DEFAULT_SMS_APP -> SmsFailure.NO_SMS_SIM

    else -> SmsFailure.OTHER
}
