package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.NotDialledReason
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.ReverseSession.Target
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialEnd
import com.sbkubric.robby.core.module.DialState
import com.sbkubric.robby.core.module.DialState.Phase
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Dialling
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Line
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReverseSessionTest {
    private var now = 1_000L
    private var configured = true
    private var callers = setOf("anna")
    private var denied = setOf<String>()
    private var calm = true
    private var line = Line.GRANTED
    private var ready = true
    private var quiet = true
    private var dialling = Dialling.READY
    private var live = true
    private var sipTakes = true
    private var moduleTakes = true
    private var bindable = true
    private var bindMillis = 0L
    private val log = mutableListOf<String>() // Everything that has gone out, in order.
    private val updated = mutableListOf<Run>()
    private val recorded = mutableListOf<Run>()
    private val wakes = mutableListOf<Long>()
    private val lease = mutableListOf<Long>()
    private val limits = mutableListOf<Long>()
    private var target = CALL
    private val offers = mutableListOf<LiveSip>()

    private val ports = object : ReverseSession.Ports {
        override fun configured() = this@ReverseSessionTest.configured
        override fun mayCall(login: String) = login in callers
        override fun canonical(number: String) = number.takeIf { it.startsWith("+") }
        override fun allowed(canonical: String) = canonical !in denied
        override fun phoneCalm(): Boolean {
            assertFalse(Thread.holdsLock(session), "Android is asked under a lock")
            return calm
        }
        override fun reserve(owner: Long) = (if (lease.isEmpty()) line else Line.BUSY).also { if (it == Line.GRANTED) lease += owner }
        override fun free(owner: Long) { assertTrue(lease.remove(owner) || limits.isNotEmpty(), "Not reserved") }
        override fun moduleReady() = ready
        override fun moduleQuiet() = quiet
        override fun dialling() = this@ReverseSessionTest.dialling
        override fun limit(owner: Long, until: Long) { limits += until }
        override fun bind() = target.takeIf { bindable }.also { now += bindMillis }
        override fun release(target: Target) { log += "release" }
        override fun toModule(channel: Long, effect: Effect): Boolean {
            assertEquals(target.channel, channel)
            log += "module ${if (effect is Effect.Dial) "dial ${effect.number} before ${effect.beforeMillis}" else effect::class.simpleName}"
            assertEquals(SID, effect.callId)
            return moduleTakes
        }
        override fun toSip(effect: Effect): Boolean { log += "sip ${effect::class.simpleName}"; return true }
        override fun reply(dialog: SipDialog, sid: Long?, status: Int): Boolean { log += "$status${if (sid == null) "" else " bound"}"; return sipTakes }
        override fun close(dialog: SipDialog) { log += "bye" }
        override fun isLive(dialog: SipDialog) = live
        override fun schedule(channel: Long?, deadline: Long) { wakes += deadline }
        override fun decide(offer: LiveSip) { offers += offer }
        override fun update(run: Run) { updated += run }
        override fun record(run: Run) { recorded += run }
    }
    private val session: ReverseSession = ReverseSession(ports, { now }) { Instant.EPOCH }

    private fun offer(id: String = "rx:1", caller: String = "anna", number: String = ASKED) = LiveSip(SipDialog(caller, id), now, caller, number)
    private fun run(number: String? = ASKED, id: Long = 19, scenario: String = "reverse") = Run(
        scenario, "Звонок с SIM", Instant.EPOCH, RunStatus.FAILED, "Выполнение действия прервано.", id = id,
        actions = listOf(RunAction("module.dial", if (number == null) emptyMap() else mapOf("number" to number))),
    )
    private fun taken(): List<String> = log.toList().also { log.clear() }
    private fun progress(phase: Phase, at: Long = now, end: DialEnd? = null) =
        session.onEvent(CHANNEL, Event.DialProgress(SID, DialState(phase, if (phase == Phase.STARTED) 0 else 7, end = end), at))

    private fun chosen(offer: LiveSip = offer(), run: Run = run()): LiveSip = offer.also {
        session.offer(it)
        assertEquals(LiveStart.Accepted, session.tryStart(it, run))
        session.decided(it.dialog, listOf(run))
    }
    private fun dialled() = chosen().also {
        session.replied(it.dialog, 180, true, now)
        assertTrue(session.mayDial(CALL))
        session.onEvent(CHANNEL, Event.Dialled(SID, now))
        progress(Phase.STARTED)
    }
    private fun answered() = dialled().also {
        progress(Phase.OWNED)
        progress(Phase.ANSWERED)
        session.replied(it.dialog, 200, true, now)
    }
    private fun bridged() = answered().also {
        session.moduleMedia(CALL, true)
        session.sipMedia(SID, it.dialog, true)
        session.sipStarted(SID, it.dialog, true)
        session.moduleStarted(CALL, true)
    }

    @Test
    fun `a call goes through and leaves one row with its length`() {
        val offer = chosen()
        assertEquals(listOf(offer), offers)
        assertEquals(listOf("180 bound"), taken())
        assertFalse(session.mayDial(CALL), "The phone does not ring yet")
        session.replied(offer.dialog, 180, true, now)
        assertEquals(listOf("module dial $ASKED before 2000"), taken())
        assertTrue(session.mayDial(CALL))
        session.onEvent(CHANNEL, Event.Dialled(SID, now))
        progress(Phase.STARTED); progress(Phase.OWNED)
        assertEquals(emptyList(), taken())
        progress(Phase.ANSWERED)
        assertEquals(listOf("200 bound"), taken())
        session.replied(offer.dialog, 200, true, now)
        session.moduleMedia(CALL, true)
        session.sipMedia(SID, offer.dialog, true)
        assertEquals(listOf("sip StartAudio", "module StartAudio"), taken())
        session.sipStarted(SID, offer.dialog, true)
        assertNull(session.audioDialog(CALL))
        session.moduleStarted(CALL, true)
        assertEquals(offer.dialog, session.audioDialog(CALL))
        assertNull(session.audioDialog(CALL.copy(sid = SID + 1)))
        now += 65_999
        session.sipEnded(offer.dialog, SipEnd.REMOTE_BYE, now)
        assertNull(session.audioDialog(CALL))
        assertEquals(listOf("sip StopAudio", "module StopAudio", "module HangUpGsm"), taken())
        assertEquals(emptyList(), updated)
        assertEquals(1, lease.size)
        progress(Phase.END, end = DialEnd.CANCELLED)
        assertEquals(listOf("release"), taken())
        assertEquals(emptyList(), lease)
        val row = updated.single()
        assertEquals(19, row.id)
        assertEquals(RunStatus.DONE to "Обратный мост: anna → $ASKED; 65 с. Звонок завершён.", row.status to row.message)
        assertTrue(row.actions.single().done)
        assertEquals(emptyList(), recorded)
    }

    @Test
    fun `an offer is refused in the order of the contract with one row of its own`() {
        val causes = listOf<Triple<() -> Unit, String, String>>(
            Triple({ callers = emptySet() }, "403", "Учётке запрещено звонить через телефон-сервер."),
            Triple({ denied = setOf(ASKED) }, "403", "Номер не разрешён."),
            Triple({ configured = false }, "480", "Мост выключен или не настроен."),
            Triple({ line = Line.BUSY }, "486", "Линия занята."),
            Triple({ line = Line.UPDATING }, "480", "Обновляется прошивка модуля."),
            Triple({ ready = false }, "480", "Внешний модуль не подключён."),
            Triple({ calm = false }, "480", "Не удалось подтвердить, что линия свободна."),
            Triple({ dialling = Dialling.UNKNOWN }, "480", "Внешний модуль не готов."),
            Triple({ dialling = Dialling.OUTDATED }, "480", "Нужна прошивка модуля не ниже 0.2.0-rc1."),
        )
        fun reset() {
            callers = setOf("anna"); denied = emptySet(); configured = true; line = Line.GRANTED; ready = true; calm = true; dialling = Dialling.READY
        }
        for (first in causes.indices) {
            reset()
            // The line has one state at a time.
            for ((index, cause) in causes.withIndex()) if (index >= first && !(index == 4 && first < 4) && !(index == 8 && first < 8)) cause.first()
            session.offer(offer("rx:$first"))
            assertEquals(listOf(causes[first].second), taken())
            val row = recorded.removeLast()
            assertEquals("Обратный мост: anna → $ASKED; 0 с. ${causes[first].third}", row.message)
            assertEquals(listOf<Any>("reverse-bridge", "Обратный мост", RunStatus.FAILED), listOf(row.scenarioId, row.scenarioName, row.status))
            assertEquals(emptyList(), lease)
        }
        reset()
        quiet = false
        session.offer(offer())
        assertTrue(recorded.single().message.orEmpty().endsWith("Не удалось подтвердить, что линия свободна."))
        assertEquals(emptyList(), offers)
        assertEquals(emptyList(), updated)
    }

    @Test
    fun `a second SIP call does not disturb the first`() {
        val first = bridged()
        taken()
        session.offer(offer("rx:2"))
        assertEquals(listOf("486"), taken())
        assertEquals("Обратный мост: anna → $ASKED; 0 с. Линия занята.", recorded.single().message)
        session.sipEnded(SipDialog("anna", "rx:2"), SipEnd.LOCAL_END, now)
        assertEquals(first.dialog, session.audioDialog(CALL))
    }

    @Test
    fun `a number without a canonical form is not repeated in the log`() {
        session.offer(offer(number = "123"))
        assertEquals("Обратный мост: anna → не указан; 0 с. Номер не разрешён.", recorded.single().message)
    }

    @Test
    fun `without a chosen scenario the call is refused and has one row`() {
        val offer = offer()
        session.offer(offer)
        session.decided(offer.dialog, listOf(run().copy(status = RunStatus.SKIPPED, actions = emptyList())))
        assertEquals(listOf("404"), taken())
        assertEquals(RunStatus.SKIPPED to "Обратный мост: anna → $ASKED; 0 с. Нет подходящего сценария для звонка с SIM.", recorded.single().let { it.status to it.message })
        assertEquals(emptyList(), lease)
    }

    @Test
    fun `a refusal of the start is written by the engine only`() {
        val cases = listOf<Triple<() -> Unit, String?, Pair<String, String>>>(
            Triple({ denied = setOf(OTHER) }, OTHER, "403" to "Номер не разрешён."), Triple({}, null, "403" to "Номер не разрешён."), Triple({}, "123", "403" to "Номер не разрешён."),
            Triple({ callers = emptySet() }, ASKED, "403" to "Учётке запрещено звонить через телефон-сервер."),
            Triple({ configured = false }, ASKED, "480" to "Мост выключен или не настроен."), Triple({ bindable = false }, ASKED, "480" to "Внешний модуль не подключён."),
            Triple({ denied = setOf(ASKED) }, OTHER, "403" to "Номер не разрешён."),
        )
        for ((index, case) in cases.withIndex()) {
            callers = setOf("anna"); denied = emptySet(); configured = true; bindable = true
            val (change, number, expected) = case
            val offer = offer("rx:$index")
            session.offer(offer)
            change()
            val run = run(number)
            val start = session.tryStart(offer, run)
            assertEquals("Обратный мост: anna → $ASKED; 0 с. ${expected.second}", assertIs<LiveStart.Rejected>(start).reason)
            session.decided(offer.dialog, listOf(run.copy(message = start.reason)))
            assertEquals(listOf(expected.first), taken().filter { it != "release" })
            assertEquals(emptyList(), lease)
        }
        assertEquals(emptyList(), updated + recorded)
    }

    @Test
    fun `the number that the scenario has dialled is the one in the log`() {
        val offer = chosen(run = run(OTHER))
        session.replied(offer.dialog, 180, true, now)
        assertEquals("module dial $OTHER before 2000", taken().last())
        session.onEvent(CHANNEL, Event.NotDialled(SID, NotDialledReason.REFUSED))
        assertEquals("Обратный мост: anna → $OTHER; 0 с. Не удалось подтвердить, что линия свободна.", updated.single().message)
    }

    @Test
    fun `CANCEL before the scenario has decided waits for its row`() {
        val offer = offer()
        session.offer(offer)
        session.sipEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now)
        assertEquals(emptyList(), lease, "The line is free at once")
        assertEquals(emptyList(), updated + recorded)
        assertEquals(LiveStart.Accepted, session.tryStart(offer, run()))
        session.decided(offer.dialog, listOf(run()))
        assertEquals(RunStatus.CANCELLED to "Обратный мост: anna → $ASKED; 0 с. Звонящий отменил вызов.", updated.single().let { it.status to it.message })
        assertEquals(emptyList(), taken())

        val next = offer("rx:2")
        session.offer(next)
        session.sipEnded(next.dialog, SipEnd.CANCEL_BEFORE_200, now)
        session.decided(next.dialog, emptyList())
        assertEquals(RunStatus.CANCELLED, recorded.single().status)
    }

    @Test
    fun `a scenario that decides too late does not begin anything`() {
        val offer = offer()
        session.offer(offer)
        now += 2_000
        session.wake(3_000)
        assertEquals(listOf("404"), taken())
        assertEquals(LiveStart.Accepted, session.tryStart(offer, run()))
        session.decided(offer.dialog, listOf(run()))
        assertEquals(RunStatus.SKIPPED to 19L, updated.single().let { it.status to it.id })
        val late = offer("rx:2")
        session.offer(late)
        now += 2_000
        assertEquals(LiveStart.Accepted, session.tryStart(late, run(id = 20)), "Even if nobody has noticed the time")
        assertEquals(listOf("404"), taken())
        assertEquals(20, updated.last().id)
        session.decided(late.dialog, listOf(run(id = 20)))
        assertEquals(emptyList(), recorded)
    }

    @Test
    fun `a scenario that has changed meanwhile keeps its one row`() {
        val offer = offer()
        session.offer(offer)
        session.decided(offer.dialog, listOf(run().copy(status = RunStatus.CANCELLED, message = "Сценарий изменён.")))
        assertEquals(listOf("480"), taken())
        assertEquals(RunStatus.CANCELLED to "Обратный мост: anna → $ASKED; 0 с. Обратный мост отменён настройкой или сценарием.", updated.single().let { it.status to it.message })
        val refused = offer("rx:2")
        session.offer(refused)
        session.decided(refused.dialog, listOf(run().copy(message = ReverseSession.refusal(refused, ASKED, ReverseOutcome.OFF))))
        assertEquals(listOf("480"), taken())
        assertEquals(1, updated.size, "Its text is right already")
        assertEquals(emptyList(), recorded)
    }

    @Test
    fun `the last check before dialling tells why it has refused`() {
        val cases = mapOf<() -> Unit, String>(
            { callers = emptySet<String>() } to "Учётке запрещено звонить через телефон-сервер.", { denied = setOf(ASKED) } to "Номер не разрешён.",
            { configured = false } to "Обратный мост отменён настройкой или сценарием.", { calm = false } to "Не удалось подтвердить, что линия свободна.",
            { dialling = Dialling.UNKNOWN } to "Внешний модуль не готов.",
        )
        for ((change, text) in cases) {
            callers = setOf("anna"); denied = emptySet(); configured = true; calm = true; dialling = Dialling.READY
            val offer = chosen(offer("rx:${updated.size}"))
            session.replied(offer.dialog, 180, true, now)
            change()
            assertFalse(session.mayDial(CALL))
            session.onEvent(CHANNEL, Event.NotDialled(SID, NotDialledReason.REFUSED))
            assertTrue(updated.last().message.orEmpty().endsWith(text), updated.last().message)
            assertEquals(emptyList(), lease)
        }
    }

    @Test
    fun `a caller who has gone before the number left is named as such`() {
        val offer = chosen()
        session.replied(offer.dialog, 180, true, now)
        live = false // SIP knows, but its event is still under way.
        assertFalse(session.mayDial(CALL))
        session.onEvent(CHANNEL, Event.NotDialled(SID, NotDialledReason.REFUSED))
        assertEquals(emptyList(), updated)
        session.sipEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now)
        assertEquals(RunStatus.CANCELLED, updated.single().status)
        assertEquals(listOf("180 bound", "module dial $ASKED before 2000", "release"), taken())
    }

    @Test
    fun `a stop is sent once however many reasons there are`() {
        val offer = dialled()
        taken()
        session.sipEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now)
        session.cancel()
        session.cancel("reverse")
        session.wake(24_000)
        progress(Phase.OWNED); progress(Phase.ANSWERED)
        assertEquals(listOf("module HangUpGsm"), taken())
        progress(Phase.END, end = DialEnd.UNCONFIRMED)
        assertEquals(RunStatus.CANCELLED to "Обратный мост: anna → $ASKED; 0 с. Звонящий отменил вызов. Отбой GSM не подтверждён.", updated.single().let { it.status to it.message })
    }

    @Test
    fun `a normal end without a confirmation is a failure`() {
        val offer = bridged()
        session.sipEnded(offer.dialog, SipEnd.REMOTE_BYE, now)
        session.wake(34_000)
        assertEquals(RunStatus.FAILED to "Обратный мост: anna → $ASKED; 0 с. Звонок завершён. Отбой GSM не подтверждён.", updated.single().let { it.status to it.message })
        assertFalse(updated.single().actions.single().done)
        assertEquals(emptyList(), lease)
    }

    @Test
    fun `only its own scenario or nobody's stops a call`() {
        dialled()
        taken()
        session.cancel("another")
        assertEquals(emptyList(), taken())
        session.cancel("reverse")
        assertEquals(listOf("480 bound", "module HangUpGsm"), taken())
    }

    @Test
    fun `a withdrawn setting does not let an answer through`() {
        dialled()
        taken()
        configured = false
        progress(Phase.OWNED); progress(Phase.ANSWERED)
        assertEquals(listOf("480 bound", "module HangUpGsm"), taken())
        progress(Phase.END, end = DialEnd.ENDED)
        assertEquals(RunStatus.CANCELLED, updated.single().status)
    }

    @Test
    fun `the line of a lost module's call is kept, but a bridge that closes need not wait for it`() = runBlocking {
        dialled()
        assertNull(withTimeoutOrNull(50) { session.awaitTold(); true })
        session.moduleLost(CHANNEL)
        withTimeout(1_000) { session.awaitTold() }
        assertEquals("Обратный мост: anna → $ASKED; 0 с. Управление вызовом потеряно. Отбой GSM не подтверждён.", updated.single().message)
        assertEquals(1, lease.size)
        session.offer(offer("rx:2"))
        assertEquals("Обратный мост: anna → $ASKED; 0 с. Линия занята.", recorded.single().message)
        session.wake(34_000)
        assertEquals(emptyList(), lease)

        dialled()
        session.onEvent(CHANNEL, Event.ModuleLost(SID))
        session.cancel()
        assertEquals(1, lease.size, "Not even a bridge that closes gives it back earlier")
        assertEquals(listOf(34_000L, 34_000L), limits, "And if nobody is there any more, it is free all the same")
    }

    @Test
    fun `a line that is taken always has an owner of its own`() {
        val other = ReverseSession(ports, { now }) { Instant.EPOCH }
        session.offer(offer())
        val first = lease.removeLast()
        other.offer(offer("rx:2"))
        assertTrue(first != lease.single(), "The bridge of the next settings shares the line with this one's lost call")
    }

    @Test
    fun `a call whose time on the line is over does not stand in the way of the next one`() {
        val offer = dialled()
        session.sipEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now)
        now += 33_000
        lease.clear() // The line has looked at the clock, and this call's own timer is still held up.
        taken()
        val next = chosen(offer("rx:2"))
        assertEquals(listOf("release", "180 bound"), taken())
        assertEquals("Звонящий отменил вызов. Отбой GSM не подтверждён.", updated.single().message.orEmpty().substringAfter("с. "))
        session.replied(next.dialog, 180, true, now)
        assertTrue(session.mayDial(CALL))
        assertEquals(1, lease.size)
    }

    @Test
    fun `a stop limits the time for which it keeps the line`() {
        val offer = dialled()
        assertEquals(emptyList(), limits)
        now += 500
        session.sipEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now)
        assertEquals(listOf(34_500L), limits)
    }

    private fun outcome() = updated.last().let { it.status to it.message.orEmpty().substringAfter("; ") }

    @Test
    fun `BYE is a normal end whether the end of the sound or that of the dialog is heard of first`() {
        val orders = mapOf<String, (LiveSip) -> Unit>(
            "the sound first" to { session.sipMedia(SID, it.dialog, false); session.sipEnded(it.dialog, SipEnd.REMOTE_BYE, now) },
            "the dialog first" to { session.sipEnded(it.dialog, SipEnd.REMOTE_BYE, now); session.sipMedia(SID, it.dialog, false) },
        )
        for ((case, bye) in orders) for (confirmed in listOf(true, false)) {
            val offer = bridged()
            now += 7_000
            taken()
            bye(offer)
            assertEquals(1, taken().count { it == "module HangUpGsm" }, case)
            if (confirmed) progress(Phase.END, end = DialEnd.ENDED) else session.wake(now + 33_000)
            val expected = if (confirmed) RunStatus.DONE to "7 с. Звонок завершён." else RunStatus.FAILED to "7 с. Звонок завершён. Отбой GSM не подтверждён."
            assertEquals(expected, outcome(), case)
        }
        assertEquals(4, updated.size)
    }

    @Test
    fun `sound that SIP has lost by itself is a loss, and our own close does not change that`() {
        val offer = bridged()
        session.sipMedia(SID, offer.dialog, false)
        session.sipEnded(offer.dialog, SipEnd.LOCAL_END, now)
        progress(Phase.END, end = DialEnd.ENDED)
        assertEquals(RunStatus.FAILED to "0 с. Управление вызовом потеряно.", outcome())
    }

    @Test
    fun `CANCEL that overtakes 180 is the caller's`() {
        val taken = chosen()
        live = false
        session.replied(taken.dialog, 180, false, now)
        assertEquals(emptyList(), updated)
        session.sipEnded(taken.dialog, SipEnd.CANCEL_BEFORE_200, now)
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", outcome())
        sipTakes = false // SIP knows already when it is asked for the 180.
        val refused = chosen(offer("rx:2"))
        session.sipEnded(refused.dialog, SipEnd.CANCEL_BEFORE_200, now)
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", outcome())
        assertEquals(2, updated.size)
        assertEquals(emptyList(), lease)
    }

    @Test
    fun `settings that are withdrawn before 180 or 200 leaves cancel the call`() {
        val early = chosen()
        taken()
        configured = false
        session.replied(early.dialog, 180, false, now)
        assertEquals(listOf("480 bound", "release"), taken())
        assertEquals(RunStatus.CANCELLED to "0 с. Обратный мост отменён настройкой или сценарием.", outcome())
        configured = true
        val late = dialled()
        progress(Phase.ANSWERED)
        taken()
        configured = false
        session.replied(late.dialog, 200, false, now)
        assertEquals(listOf("bye", "module HangUpGsm"), taken())
        progress(Phase.END, end = DialEnd.CANCELLED)
        assertEquals(RunStatus.CANCELLED to "0 с. Обратный мост отменён настройкой или сценарием.", outcome())
    }

    @Test
    fun `a refusal names the line of the call only if 180 has given it one`() {
        bindMillis = 2_000
        chosen() // Its time runs out while the line is being taken.
        assertEquals(listOf("404", "release"), taken())
        assertEquals(RunStatus.SKIPPED to "0 с. Нет подходящего сценария для звонка с SIM.", outcome())
        bindMillis = 0
        sipTakes = false
        chosen(offer("rx:2"))
        assertEquals(listOf("180 bound", "480", "release"), taken())
        sipTakes = true
        val rings = chosen(offer("rx:3"))
        session.cancel()
        assertEquals(listOf("180 bound", "480 bound", "release"), taken(), "SIP has taken the 180, sent or not")
        session.sipEnded(rings.dialog, SipEnd.LOCAL_END, now)
    }

    @Test
    fun `an answer to a caller who has just gone is not given`() {
        val offer = dialled()
        progress(Phase.OWNED)
        taken()
        live = false // CANCEL: SIP knows, but its event waits behind the answer.
        progress(Phase.ANSWERED)
        assertEquals(listOf("module HangUpGsm"), taken())
        session.sipEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now)
        progress(Phase.END, end = DialEnd.CANCELLED)
        assertEquals(listOf("release"), taken())
        assertEquals(RunStatus.CANCELLED to "Звонящий отменил вызов.", updated.single().let { it.status to it.message.orEmpty().substringAfter("с. ") })

        live = true
        val next = dialled()
        progress(Phase.ANSWERED)
        taken()
        live = false // CANCEL has overtaken the answer in SIP's own queue.
        session.replied(next.dialog, 200, false, now)
        session.sipEnded(next.dialog, SipEnd.CANCEL_BEFORE_200, now)
        assertEquals(listOf("module HangUpGsm"), taken())
        progress(Phase.END, end = DialEnd.CANCELLED)
        assertEquals("Звонящий отменил вызов.", updated.last().message.orEmpty().substringAfter("с. "))
    }

    @Test
    fun `late news from an earlier channel does not concern a call with the same number on the next one`() {
        target = CALL.copy(channel = CHANNEL + 1)
        val offer = chosen()
        session.replied(offer.dialog, 180, true, now)
        assertFalse(session.mayDial(CALL))
        assertTrue(session.mayDial(target))
        session.onEvent(target.channel, Event.Dialled(SID, now))
        session.onEvent(target.channel, Event.DialProgress(SID, DialState(Phase.STARTED, 0), now))
        taken()
        progress(Phase.ANSWERED)
        progress(Phase.END, end = DialEnd.ENDED)
        session.onEvent(CHANNEL, Event.ModuleLost(SID))
        session.moduleLost(CHANNEL)
        assertEquals(emptyList(), taken() + updated.map { it.message.orEmpty() })
        session.onEvent(target.channel, Event.DialProgress(SID, DialState(Phase.ANSWERED, 7), now))
        assertEquals(listOf("200 bound"), taken())
        session.sipMedia(SID, offer.dialog, true)
        session.moduleMedia(CALL, true)
        assertEquals(emptyList(), taken())
        session.moduleMedia(target, true)
        session.sipStarted(SID, offer.dialog, true)
        session.moduleStarted(CALL, true)
        assertNull(session.audioDialog(target))
        session.moduleStarted(target, true)
        assertEquals(offer.dialog, session.audioDialog(target))
        assertNull(session.audioDialog(CALL))
    }

    @Test
    fun `news of another call or dialog changes nothing`() {
        val offer = dialled()
        taken()
        val stranger = SipDialog("anna", "rx:0")
        session.sipEnded(stranger, SipEnd.CANCEL_BEFORE_200, now)
        session.replied(stranger, 200, false, now)
        session.onEvent(CHANNEL, Event.DialProgress(SID + 1, DialState(Phase.END, 7, end = DialEnd.BUSY), now))
        session.onEvent(CHANNEL, Event.ModuleLost(SID - 1))
        session.sipMedia(SID, stranger, true)
        assertFalse(session.mayDial(CALL.copy(sid = SID + 1)))
        assertEquals(emptyList(), taken() + updated.map { it.message.orEmpty() })
        assertIs<LiveStart.Rejected>(session.tryStart(offer, run(id = 20)), "One run for one call")
    }

    @Test
    fun `an adapter that does not take a command does not strand the call`() {
        sipTakes = false
        chosen()
        assertEquals("Не удалось установить SIP-вызов.", updated.single().message.orEmpty().substringAfter("с. "))
        sipTakes = true
        moduleTakes = false
        val offer = chosen(offer("rx:2"))
        session.replied(offer.dialog, 180, true, now)
        assertEquals("Управление вызовом потеряно.", updated.last().message.orEmpty().substringAfter("с. "))
        assertEquals(emptyList(), lease)
    }

    @Test
    fun `SIP has the time to hear the end`() = runBlocking {
        val offer = dialled()
        session.cancel()
        progress(Phase.END, end = DialEnd.CANCELLED)
        withTimeout(1_000) { session.awaitTold() }
        assertNull(withTimeoutOrNull(50) { session.awaitSipOver(); true })
        session.sipEnded(offer.dialog, SipEnd.LOCAL_END, now)
        withTimeout(1_000) { session.awaitSipOver() }
        assertEquals(1, updated.size)
    }

    @Test
    fun `no number and no login in what may be printed`() {
        val offer = offer()
        val printed = listOf(offer, offer.dialog, Effect.Dial(SID, ASKED, 1), session, Effect.StartAudio(SID, offer.dialog)).joinToString()
        assertFalse(ASKED in printed || "anna" in printed, printed)
        assertNotNull(offer.toString())
    }

    private companion object {
        const val SID = 0x4000000000000001
        const val CHANNEL = 3L
        val CALL = Target(CHANNEL, SID)
        const val ASKED = "+70000000001"
        const val OTHER = "+70000000002"
    }
}
