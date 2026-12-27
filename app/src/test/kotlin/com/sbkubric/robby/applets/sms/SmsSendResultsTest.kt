package com.sbkubric.robby.applets.sms

import android.app.Activity
import android.telephony.SmsManager
import com.sbkubric.robby.core.applets.SmsFailure
import com.sbkubric.robby.core.applets.SmsSendReport
import kotlin.test.Test
import kotlin.test.assertEquals

/** What `SmsManager` answers through the sent intents, and what `sms.send` makes of it. */
class SmsSendResultsTest {

    private val ok = Activity.RESULT_OK

    private fun notSent(failure: SmsFailure, code: Int? = null) = SmsSendReport.NotSent(failure, code)

    /** The failure a single-part SMS comes to for each of the [codes]. */
    private fun failures(vararg codes: Int) = codes.map { (smsSendReport(listOf(it)) as? SmsSendReport.NotSent)?.failure }.toSet()

    @Test
    fun `SMS is sent when the phone accepted its only part or every part of a long one`() {
        assertEquals(SmsSendReport.Sent, smsSendReport(listOf(ok)))
        assertEquals(SmsSendReport.Sent, smsSendReport(listOf(ok, ok, ok)))
    }

    @Test
    fun `no mobile network and radio off are temporary`() {
        val noService = smsSendReport(listOf(SmsManager.RESULT_ERROR_NO_SERVICE))
        val radioOff = smsSendReport(listOf(SmsManager.RESULT_ERROR_RADIO_OFF))

        assertEquals(notSent(SmsFailure.NO_SERVICE), noService)
        assertEquals(notSent(SmsFailure.RADIO_OFF), radioOff)
        assertEquals(listOf(true, true), listOf(noService, radioOff).map { (it as SmsSendReport.NotSent).failure.temporary })
    }

    @Test
    fun `whatever passes by itself is temporary - the network, the radio, the SIM, a busy modem`() {
        assertEquals(
            setOf(SmsFailure.NO_SERVICE),
            failures(
                SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_NETWORK_ERROR, SmsManager.RESULT_RIL_NETWORK_ERR,
                SmsManager.RESULT_RIL_NETWORK_NOT_READY, SmsManager.RESULT_RIL_NO_NETWORK_FOUND,
            ),
        )
        assertEquals(
            setOf(SmsFailure.RADIO_OFF),
            failures(SmsManager.RESULT_ERROR_RADIO_OFF, SmsManager.RESULT_RADIO_NOT_AVAILABLE, SmsManager.RESULT_RIL_RADIO_NOT_AVAILABLE),
        )
        assertEquals(
            setOf(SmsFailure.NO_SIM),
            failures(
                SmsManager.RESULT_RIL_SIM_ABSENT, SmsManager.RESULT_RIL_SUBSCRIPTION_NOT_AVAILABLE,
                SmsManager.RESULT_RIL_INVALID_SIM_STATE, SmsManager.RESULT_RIL_NO_SUBSCRIPTION,
            ),
        )
        assertEquals(
            setOf(SmsFailure.BUSY),
            failures(
                SmsManager.RESULT_RIL_SMS_SEND_FAIL_RETRY, SmsManager.RESULT_SMS_SEND_RETRY_FAILED,
                SmsManager.RESULT_SMS_SEND_FAILED_AFTER_MAX_RETRY, SmsManager.RESULT_RIL_REQUEST_RATE_LIMITED,
                SmsManager.RESULT_NO_MEMORY, SmsManager.RESULT_RIL_NO_MEMORY, SmsManager.RESULT_NO_RESOURCES,
                SmsManager.RESULT_RIL_NO_RESOURCES, SmsManager.RESULT_INVALID_STATE, SmsManager.RESULT_RIL_INVALID_STATE,
                SmsManager.RESULT_RIL_INVALID_MODEM_STATE, SmsManager.RESULT_SMS_BLOCKED_DURING_EMERGENCY,
                SmsManager.RESULT_RIL_SIMULTANEOUS_SMS_AND_CALL_NOT_ALLOWED, SmsManager.RESULT_RIL_BLOCKED_DUE_TO_CALL,
                SmsManager.RESULT_RIL_SIM_BUSY, SmsManager.RESULT_RIL_DEVICE_IN_USE,
            ),
        )
    }

    @Test
    fun `wrong number, a ban and Android's own limit are permanent`() {
        assertEquals(
            setOf(SmsFailure.BAD_NUMBER),
            failures(SmsManager.RESULT_ERROR_NULL_PDU, SmsManager.RESULT_INVALID_ARGUMENTS, SmsManager.RESULT_RIL_INVALID_ARGUMENTS),
        )
        assertEquals(
            setOf(SmsFailure.NOT_ALLOWED),
            failures(
                SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE, SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
                SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED, SmsManager.RESULT_NETWORK_REJECT,
                SmsManager.RESULT_RIL_NETWORK_REJECT, SmsManager.RESULT_OPERATION_NOT_ALLOWED,
                SmsManager.RESULT_RIL_OPERATION_NOT_ALLOWED, SmsManager.RESULT_RIL_ACCESS_BARRED,
                SmsManager.RESULT_USER_NOT_ALLOWED,
            ),
        )
        assertEquals(notSent(SmsFailure.ANDROID_LIMIT), smsSendReport(listOf(SmsManager.RESULT_ERROR_LIMIT_EXCEEDED)))
        assertEquals(
            listOf(false, false, false),
            listOf(SmsFailure.BAD_NUMBER, SmsFailure.NOT_ALLOWED, SmsFailure.ANDROID_LIMIT).map { it.temporary },
        )
    }

    @Test
    fun `failure that says nothing about its cause is permanent and keeps the phone's code for the log`() {
        assertEquals(notSent(SmsFailure.OTHER, 1), smsSendReport(listOf(SmsManager.RESULT_ERROR_GENERIC_FAILURE)))
        assertEquals(notSent(SmsFailure.OTHER, 16), smsSendReport(listOf(SmsManager.RESULT_MODEM_ERROR)))
        assertEquals(notSent(SmsFailure.OTHER, 9999), smsSendReport(listOf(9999)))
        assertEquals(notSent(SmsFailure.OTHER), smsSendReport(emptyList()), "nothing was handed to the phone")
        assertEquals(false, SmsFailure.OTHER.temporary)
    }

    @Test
    fun `long SMS none of whose parts went out is retried only if no part failed for good`() {
        val noService = SmsManager.RESULT_ERROR_NO_SERVICE

        assertEquals(notSent(SmsFailure.NO_SERVICE), smsSendReport(listOf(noService, noService)))
        assertEquals(notSent(SmsFailure.RADIO_OFF), smsSendReport(listOf(SmsManager.RESULT_ERROR_RADIO_OFF, noService)))
        assertEquals(notSent(SmsFailure.NOT_ALLOWED), smsSendReport(listOf(noService, SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE)))
        assertEquals(notSent(SmsFailure.OTHER, 1), smsSendReport(listOf(noService, SmsManager.RESULT_ERROR_GENERIC_FAILURE, noService)))
    }

    /** Whether the SMS is tried again, and whether nothing of it went out for certain (its place and mark are freed). */
    private fun SmsSendReport.retriedAndCertainlyNotSent() = (this as SmsSendReport.NotSent).failure.let { it.temporary to it.certainlyNotSent }

    @Test
    fun `long SMS whose parts all found no network certainly did not go out and is tried again`() {
        val report = smsSendReport(listOf(SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_NO_SERVICE))

        assertEquals(notSent(SmsFailure.NO_SERVICE), report)
        assertEquals(true to true, report.retriedAndCertainlyNotSent())
    }

    @Test
    fun `long SMS with a part refused for its number and a part that failed without a cause may have gone out`() {
        val report = smsSendReport(listOf(SmsManager.RESULT_RIL_INVALID_ARGUMENTS, SmsManager.RESULT_ERROR_GENERIC_FAILURE))

        assertEquals(notSent(SmsFailure.OTHER, 1), report, "the reason is that of the heaviest part")
        assertEquals(false to false, report.retriedAndCertainlyNotSent())
    }

    @Test
    fun `long SMS with a part that found no network and a part that failed without a cause may have gone out`() {
        val report = smsSendReport(listOf(SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_GENERIC_FAILURE))

        assertEquals(notSent(SmsFailure.OTHER, 1), report)
        assertEquals(false to false, report.retriedAndCertainlyNotSent())
    }

    @Test
    fun `long SMS certainly did not go out only if every part was refused before the radio or failed temporarily`() {
        val noService = SmsManager.RESULT_ERROR_NO_SERVICE
        val badNumber = SmsManager.RESULT_INVALID_ARGUMENTS
        val noSim = SmsManager.RESULT_NO_DEFAULT_SMS_APP

        val refused = listOf(listOf(noService, badNumber), listOf(badNumber, noService), listOf(noSim, noSim)).map(::smsSendReport)
        val mayHaveGone = listOf(
            listOf(badNumber, SmsManager.RESULT_NETWORK_REJECT),
            listOf(noSim, 9999),
            listOf(SmsManager.RESULT_ERROR_LIMIT_EXCEEDED, SmsManager.RESULT_MODEM_ERROR, noService),
            listOf(badNumber, ok),
            listOf(badNumber, null),
        ).map(::smsSendReport)

        assertEquals(listOf(notSent(SmsFailure.BAD_NUMBER), notSent(SmsFailure.BAD_NUMBER), notSent(SmsFailure.NO_SMS_SIM)), refused)
        assertEquals(List(3) { false to true }, refused.map { it.retriedAndCertainlyNotSent() }, "for good, yet nothing went out")
        assertEquals(
            listOf(
                notSent(SmsFailure.NOT_ALLOWED),
                notSent(SmsFailure.OTHER, 9999),
                notSent(SmsFailure.OTHER, 16),
                notSent(SmsFailure.PARTLY_SENT),
                notSent(SmsFailure.NO_ANSWER),
            ),
            mayHaveGone,
        )
        assertEquals(List(5) { false to false }, mayHaveGone.map { it.retriedAndCertainlyNotSent() })
    }

    @Test
    fun `long SMS that went out in part, or whose answer did not come, is not sent again`() {
        val partly = smsSendReport(listOf(ok, SmsManager.RESULT_ERROR_NO_SERVICE, ok))
        val unanswered = listOf(listOf(null), listOf(ok, null), listOf(SmsManager.RESULT_ERROR_NO_SERVICE, null)).map(::smsSendReport)

        assertEquals(notSent(SmsFailure.PARTLY_SENT), partly)
        assertEquals(List(3) { notSent(SmsFailure.NO_ANSWER) }, unanswered)
        assertEquals(listOf(false, false), listOf(SmsFailure.PARTLY_SENT, SmsFailure.NO_ANSWER).map { it.temporary })
    }

    @Test
    fun `no SIM chosen for SMS is permanent - the owner has to choose one in the phone's settings`() {
        val noSim = SmsManager.RESULT_NO_DEFAULT_SMS_APP

        assertEquals(32, noSim, "what Android 12 answers when it finds no subscription to send the SMS with")
        assertEquals(notSent(SmsFailure.NO_SMS_SIM), smsSendReport(listOf(noSim)))
        assertEquals(notSent(SmsFailure.NO_SMS_SIM), smsSendReport(listOf(noSim, noSim)))
        assertEquals(
            false to "Нет SIM для отправки SMS: выберите SIM по умолчанию для SMS в настройках телефона",
            SmsFailure.NO_SMS_SIM.let { it.temporary to it.reason },
        )
    }
}
