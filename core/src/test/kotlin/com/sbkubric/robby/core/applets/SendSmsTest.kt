package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.FakeActivityLog
import com.sbkubric.robby.core.FakeConnectorHealth
import com.sbkubric.robby.core.FakeScenarioRepository
import com.sbkubric.robby.core.MutableClock
import com.sbkubric.robby.core.engine.ActionResult
import com.sbkubric.robby.core.engine.DeliverRuns
import com.sbkubric.robby.core.engine.Event
import com.sbkubric.robby.core.engine.HandleEvent
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.Trigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** `sms.send` from the event to the phone's answer: the engine records the run, delivery performs it with [SendSms]. */
class SendSmsTest {

    // Thursday 2026-11-26, 14:02 in Moscow.
    private val clock = MutableClock(Instant.parse("2026-11-26T11:02:00Z"))
    private val log = FakeActivityLog()
    private val repository = FakeScenarioRepository()
    private val catalog = BuiltInApplets.catalog

    /** What was handed to the phone, and what the phone answers next; sent by default. */
    private val handed = mutableListOf<Pair<String, String>>()
    private var answer: SmsSendReport = SmsSendReport.Sent

    /** The app is stopped while it waits for the phone's answer. */
    private var stoppedWhileSending = false

    private val sender = SmsSender { number, text ->
        handed += number to text
        if (stoppedWhileSending) throw CancellationException("The app is stopped")
        answer
    }

    /** What outlives the process, as the phone keeps it. */
    private val store = FakeSmsSendStore()
    private var sendSms = SendSms(sender, SmsSendGuard(store, clock))
    private var deliver = delivery()
    private val engine = HandleEvent(repository, catalog, log, { "Pixel дома" }, { null }, { null }, clock)

    private fun delivery() = DeliverRuns(log, repository, catalog, mapOf(SmsApplet.SEND to sendSms), FakeConnectorHealth(), clock)

    /** The process starts again: the log and the store are what it finds. */
    private fun restart() {
        sendSms = SendSms(sender, SmsSendGuard(store, clock))
        deliver = delivery()
    }

    private suspend fun given(number: String, text: String = "{device}: {sms.text}") = repository.save(
        Scenario(
            id = "reply",
            name = "Ответ по SMS",
            trigger = Trigger("sms.in"),
            actions = listOf(Action("sms.send", mapOf("number" to number, "text" to text))),
        ),
    )

    /** An SMS with [text] arrives from [sender]: the engine records the run of the scenario. */
    private suspend fun sms(text: String, sender: String = "+70000000000"): Run =
        engine(Event("sms.in", mapOf("sms.sender" to sender, "sms.text" to text), clock.now)).single()

    private fun Run.now() = log.get(id).let { it.status to it.message }

    private fun passMinutes(minutes: Long) { clock.now = clock.now.plusSeconds(minutes * 60) }

    private fun notSent(failure: SmsFailure, code: Int? = null) = SmsSendReport.NotSent(failure, code)

    @Test
    fun `incoming SMS is answered to its sender with the rendered text, and the log says where it went`() = runBlocking {
        given(number = "{sms.sender}")
        val run = sms("Код 1234")

        deliver()

        assertEquals(listOf("+70000000000" to "Pixel дома: Код 1234"), handed)
        assertEquals(RunStatus.DONE to "SMS отправлено на +70000000000", run.now())
    }

    @Test
    fun `number written with spaces, dashes and brackets is handed to the phone bare`() = runBlocking {
        given(number = " +7 (000) 000-00-00 ")
        sms("Код")

        deliver()

        assertEquals(listOf("+70000000000"), handed.map { it.first })
    }

    @Test
    fun `recipient that is not a phone number fails the run for good, and nothing is sent`() = runBlocking {
        given(number = "{sms.sender}")
        val runs = listOf("Bank", "", "+7000abc", "*100#").map { sms("Код", sender = it) }

        deliver()

        assertEquals(emptyList(), handed)
        assertEquals(List(4) { RunStatus.FAILED to "Неверный номер получателя SMS" }, runs.map { it.now() })
        assertEquals(emptyList(), log.pending())
    }

    @Test
    fun `no mobile network or radio off is temporary, the SMS waits in the queue and goes later with the time of its event`() = runBlocking {
        given(number = "+70000000000")
        answer = notSent(SmsFailure.NO_SERVICE)
        val run = sms("Интернета нет")

        val next = deliver()

        assertEquals(RunStatus.PENDING to "Нет мобильной сети", run.now())
        assertEquals(clock.now.plusSeconds(30), next)

        answer = notSent(SmsFailure.RADIO_OFF)
        passMinutes(1)
        deliver()
        assertEquals(RunStatus.PENDING to "Мобильная связь выключена", run.now())

        answer = SmsSendReport.Sent
        passMinutes(2)
        restart()
        deliver()

        assertEquals(RunStatus.DONE to "SMS отправлено на +70000000000", run.now())
        assertEquals("⏱ 14:02 Pixel дома: Интернета нет", handed.last().second)
        assertEquals(3, handed.size)
    }

    @Test
    fun `every temporary failure is retried and every other one is not`() = runBlocking {
        given(number = "+70000000000")
        val temporary = setOf(SmsFailure.NO_SERVICE, SmsFailure.RADIO_OFF, SmsFailure.NO_SIM, SmsFailure.BUSY)

        val statuses = SmsFailure.entries.associateWith { failure ->
            answer = notSent(failure)
            val run = sms("Код")
            deliver(networkReturned = true)
            answer = SmsSendReport.Sent
            deliver(networkReturned = true)
            passMinutes(11)
            log.get(run.id).let { if (it.attempts > 0) "retried" else it.status.name }
        }

        assertEquals(SmsFailure.entries.associateWith { if (it in temporary) "retried" else "FAILED" }, statuses)
    }

    @Test
    fun `permanent failure fails the run with a reason the owner can read, and nothing is tried again`() = runBlocking {
        given(number = "+70000000000")
        val reasons = listOf(
            notSent(SmsFailure.NO_PERMISSION),
            notSent(SmsFailure.BAD_NUMBER),
            notSent(SmsFailure.NOT_ALLOWED),
            notSent(SmsFailure.NO_SMS_SIM),
            notSent(SmsFailure.ANDROID_LIMIT),
            notSent(SmsFailure.OTHER, code = 1),
            notSent(SmsFailure.OTHER),
        ).map { report ->
            answer = report
            val run = sms("Код")
            deliver()
            run.now()
        }

        assertEquals(
            listOf(
                "Нет разрешения на отправку SMS",
                "Неверный номер получателя SMS",
                "Телефон или оператор запретили отправку SMS на этот номер",
                "Нет SIM для отправки SMS: выберите SIM по умолчанию для SMS в настройках телефона",
                "Android остановил отправку: слишком много SMS подряд",
                "Телефон не отправил SMS (код 1)",
                "Телефон не отправил SMS",
            ).map { RunStatus.FAILED to it },
            reasons,
        )
        answer = SmsSendReport.Sent
        passMinutes(60)
        assertEquals(null, deliver())
        assertEquals(7, handed.size)
    }

    @Test
    fun `app stopped after handing the SMS to the phone does not send it again, and the log says the outcome is unknown`() = runBlocking {
        given(number = "+70000000000")
        val run = sms("Интернета нет")
        stoppedWhileSending = true
        assertFailsWith<CancellationException> { deliver() }
        assertEquals(RunStatus.PENDING, run.now().first, "the result was not recorded")

        stoppedWhileSending = false
        restart()
        deliver()

        assertEquals(1, handed.size)
        assertEquals(
            RunStatus.FAILED to "Исход отправки SMS неизвестен: Robby был перезапущен во время отправки. Повторно не отправлено.",
            run.now(),
        )
        assertEquals(emptyList(), log.pending())
    }

    @Test
    fun `action whose SMS went out sends nothing when it is performed again, as its result was not recorded`() = runBlocking {
        val params = mapOf("number" to "+70000000000", "text" to "Код")

        val first = sendSms.perform(params, "7.0")
        restart()
        val again = sendSms.perform(params, "7.0")
        val nextAction = sendSms.perform(params, "7.1")

        assertEquals(
            listOf(
                ActionResult.Done("SMS отправлено на +70000000000"),
                ActionResult.Failed("Исход отправки SMS неизвестен: Robby был перезапущен во время отправки. Повторно не отправлено."),
                ActionResult.Done("SMS отправлено на +70000000000"),
            ),
            listOf(first, again, nextAction),
        )
        assertEquals(2, handed.size)
    }

    @Test
    fun `SMS is not handed to the phone when the mark of its sending cannot be saved`() = runBlocking {
        given(number = "+70000000000")
        val run = sms("Код")
        store.broken = true

        deliver()

        assertEquals(emptyList(), handed)
        assertEquals(RunStatus.FAILED to "Не удалось сохранить отметку отправки SMS", run.now())
    }

    @Test
    fun `eleventh SMS within ten minutes is not sent and fails its run for good, and sending goes on when the ten minutes pass`() = runBlocking {
        given(number = "{sms.sender}")
        val runs = (1..12).map { sms("Код $it") }

        deliver()

        assertEquals(10, handed.size)
        assertEquals(List(10) { RunStatus.DONE }, runs.take(10).map { it.now().first })
        val over = RunStatus.FAILED to "Предел отправки: не больше 10 SMS за 10 минут. Это SMS не отправлено."
        assertEquals(listOf(over, over), runs.drop(10).map { it.now() })
        assertEquals(emptyList(), log.pending(), "over the limit is not retried")

        passMinutes(10)
        val later = sms("Позже")
        deliver()

        assertEquals(RunStatus.DONE, later.now().first)
        assertEquals(11, handed.size)
    }

    private val params = mapOf("number" to "+70000000000", "text" to "Код")

    /**
     * The phone refuses eleven SMS in a row with [report], before anything goes to the radio: each fails for good with
     * its true [reason], none takes a place in the limit or leaves a mark, and the action may send when the cause is gone.
     */
    private suspend fun assertRefusalTakesNoPlaceAndLeavesNoMark(report: SmsSendReport.NotSent, reason: String) {
        answer = report
        val refused = (1..11).map { sendSms.perform(params, "$it.0") }
        val left = store.memory
        answer = SmsSendReport.Sent
        val again = sendSms.perform(params, "1.0")

        assertEquals(List(11) { ActionResult.Failed(reason) }, refused)
        assertEquals(SmsSendMemory(), left)
        assertEquals(ActionResult.Done("SMS отправлено на +70000000000"), again)
    }

    @Test
    fun `no permission to send takes no place in the limit and leaves no mark`() = runBlocking {
        assertRefusalTakesNoPlaceAndLeavesNoMark(notSent(SmsFailure.NO_PERMISSION), "Нет разрешения на отправку SMS")
    }

    @Test
    fun `number the phone refuses takes no place in the limit and leaves no mark`() = runBlocking {
        assertRefusalTakesNoPlaceAndLeavesNoMark(notSent(SmsFailure.BAD_NUMBER), "Неверный номер получателя SMS")
    }

    @Test
    fun `no SIM chosen for SMS takes no place in the limit and leaves no mark`() = runBlocking {
        assertRefusalTakesNoPlaceAndLeavesNoMark(
            notSent(SmsFailure.NO_SMS_SIM),
            "Нет SIM для отправки SMS: выберите SIM по умолчанию для SMS в настройках телефона",
        )
    }

    @Test
    fun `Android's own limit takes no place in Robby's limit and leaves no mark`() = runBlocking {
        assertRefusalTakesNoPlaceAndLeavesNoMark(notSent(SmsFailure.ANDROID_LIMIT), "Android остановил отправку: слишком много SMS подряд")
    }

    @Test
    fun `recipient that is not a phone number takes no place in the limit and leaves no mark`() = runBlocking {
        val refused = (1..11).map { sendSms.perform(params + ("number" to "Bank"), "$it.0") }
        val left = store.memory
        val again = sendSms.perform(params, "1.0")

        assertEquals(List(11) { ActionResult.Failed("Неверный номер получателя SMS") }, refused)
        assertEquals(SmsSendMemory(), left)
        assertEquals(ActionResult.Done("SMS отправлено на +70000000000"), again)
        assertEquals(1, handed.size)
    }

    @Test
    fun `empty text takes no place in the limit and leaves no mark`() = runBlocking {
        val refused = (1..11).map { sendSms.perform(params + ("text" to " "), "$it.0") }
        val left = store.memory
        val again = sendSms.perform(params, "1.0")

        assertEquals(List(11) { ActionResult.Failed("Пустой текст SMS") }, refused)
        assertEquals(SmsSendMemory(), left)
        assertEquals(ActionResult.Done("SMS отправлено на +70000000000"), again)
        assertEquals(1, handed.size)
    }

    @Test
    fun `place and mark are freed by a temporary failure or a refusal before the radio, and kept by every other failure`() = runBlocking {
        val freed = SmsFailure.entries.filter { failure ->
            store.memory = SmsSendMemory()
            answer = notSent(failure)
            sendSms.perform(params, "${failure.name}.0")
            store.memory == SmsSendMemory()
        }
        val kept = SmsFailure.entries - freed.toSet()

        assertEquals(
            listOf(
                SmsFailure.NO_SERVICE, SmsFailure.RADIO_OFF, SmsFailure.NO_SIM, SmsFailure.BUSY,
                SmsFailure.NO_PERMISSION, SmsFailure.BAD_NUMBER, SmsFailure.ANDROID_LIMIT, SmsFailure.NO_SMS_SIM,
            ),
            freed,
        )
        assertEquals(listOf(SmsFailure.NOT_ALLOWED, SmsFailure.PARTLY_SENT, SmsFailure.NO_ANSWER, SmsFailure.OTHER), kept)
    }

    @Test
    fun `SMS that may have gone out keeps its place in the limit, one that waits for the network does not`() = runBlocking {
        var actions = 0
        suspend fun results(count: Int, report: SmsSendReport): List<ActionResult> {
            answer = report
            return (1..count).map { sendSms.perform(params, "${++actions}.0") }
        }

        val noNetwork = results(15, notSent(SmsFailure.NO_SERVICE))
        val partly = results(3, notSent(SmsFailure.PARTLY_SENT))
        val unanswered = results(3, notSent(SmsFailure.NO_ANSWER))
        val refused = results(3, notSent(SmsFailure.OTHER, code = 1))
        val sent = results(3, SmsSendReport.Sent)

        assertEquals(List(15) { ActionResult.Retry("Нет мобильной сети") }, noNetwork)
        assertEquals(List(3) { ActionResult.Failed("SMS ушло не полностью") }, partly)
        assertEquals(List(3) { ActionResult.Failed("Телефон не сообщил, отправлено ли SMS") }, unanswered)
        assertEquals(List(3) { ActionResult.Failed("Телефон не отправил SMS (код 1)") }, refused)
        val over = ActionResult.Failed("Предел отправки: не больше 10 SMS за 10 минут. Это SMS не отправлено.")
        assertEquals(listOf(ActionResult.Done("SMS отправлено на +70000000000"), over, over), sent)
        assertEquals(15 + 9 + 1, handed.size)
    }

    @Test
    fun `text that renders empty is not sent`() = runBlocking {
        val result = sendSms.perform(mapOf("number" to "+70000000000", "text" to " "), "1.0")

        assertEquals(ActionResult.Failed("Пустой текст SMS"), result)
        assertEquals(emptyList(), handed)
    }
}
