package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.FakeCallWatchStore
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.CallWatch
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunStatus
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BridgeSessionTest {
    private var now = 100L
    private val watch = CallWatch(FakeCallWatchStore()) { null }
    private val run = Run(
        "home", "Дом", Instant.EPOCH, RunStatus.FAILED, null, id = 19,
        actions = listOf(RunAction(ExternalModuleApplet.BRIDGE, mapOf(ExternalModuleApplet.RECIPIENTS to "all"))),
    )
    private val winner = SipDialog("office", "leg1")
    private val loser = SipDialog("desk", "leg2")
    private val sip = mutableListOf<Effect>()
    private val module = mutableListOf<Effect>()
    private val results = mutableListOf<Run>()
    private val released = mutableListOf<Long>()
    private val alarms = mutableListOf<Effect.WakeAt>()
    private var binding = true
    private var gsmEnded = false
    private val goneInSip = mutableSetOf<SipDialog>()
    private val session = BridgeSession(
        directory = SipDirectory(listOf(SipAccount("office", "Офис"), SipAccount("desk", "Стол"))),
        timeoutMillis = 25_000, nowMillis = { now }, isCurrent = watch::isCurrent,
        sipReady = { true }, sipUsable = { _, dialog -> dialog !in goneInSip }, moduleReady = { true }, bind = { binding }, release = { released += it },
        toSip = { sip.add(it) }, toModule = { !gsmEnded && module.add(it) }, schedule = { alarms += it }, complete = { results += it },
    )

    private suspend fun reading(state: CallState) = watch.receive(state, null, Instant.EPOCH, false) { now }()

    @Test
    fun `missing HFP ring cannot start even a single SIP invitation`() = runBlocking {
        binding = false
        val ring = reading(CallState.RINGING).single()
        assertIs<LiveStart.Rejected>(session.tryStart(ring, run))
        binding = true
        assertIs<LiveStart.Rejected>(session.tryStart(ring, run))
        assertTrue(sip.none { it is Effect.Invite })
        assertTrue(module.isEmpty())
    }

    private suspend fun confirmed() {
        val ring = reading(CallState.RINGING).single()
        assertEquals(LiveStart.Accepted, session.tryStart(ring, run))
        assertEquals(2, sip.filterIsInstance<Effect.Invite>().size)
        assertEquals(25_100L, alarms.single().deadlineMillis)
        session.onEvent(Event.SipConfirmed(1, winner))
    }

    private fun timeout(): String {
        now = alarms.last().deadlineMillis
        session.onEvent(Event.Wake(1))
        assertEquals(RunStatus.FAILED, results.single().status)
        assertFalse(session.mayAnswer(1))
        assertEquals(listOf(1L), released)
        return checkNotNull(results.single().message)
    }

    @Test
    fun `SIP answer without usable media explains why GSM stayed ringing and permits the next call`() = runBlocking {
        confirmed()
        session.sipMedia(1, loser, true)
        assertTrue(timeout().contains("звук SIP"))
        assertTrue(module.isEmpty())
        reading(CallState.IDLE)
        val next = reading(CallState.RINGING).single()
        assertEquals(LiveStart.Accepted, session.tryStart(next, run.copy(id = 20)))
        assertEquals(2, sip.filterIsInstance<Effect.Invite>().count { it.callId == 2L })
    }

    @Test
    fun `only the winning dialog can explain a missing media path without ever granting ATA`() = runBlocking {
        confirmed()
        session.onEvent(Event.SipMediaPending(1, winner, CallBridge.MediaWait.ICE_RUNNING))
        session.onEvent(Event.SipMediaPending(1, loser, CallBridge.MediaWait.CODEC))
        session.onEvent(Event.SipMediaPending(2, winner, CallBridge.MediaWait.SRTP))
        val note = timeout()
        assertTrue(note.endsWith("проверка соединения ICE не завершилась."))
        assertFalse(note.contains(winner.id))
        assertTrue(module.isEmpty())
    }

    @Test
    fun `silence after ICE and silence without ICE are reported differently`() = runBlocking {
        confirmed()
        session.onEvent(Event.SipMediaPending(1, winner, CallBridge.MediaWait.NO_RTP))
        session.onEvent(Event.SipMediaPending(1, winner, CallBridge.MediaWait.NO_RTP_PLAIN))
        assertTrue(timeout().endsWith("получатель ответил без ICE, звук от него не приходит."))
        assertEquals(CallBridge.MediaWait.entries.size, CallBridge.MediaWait.entries.map(::mediaWaitText).toSet().size)
        assertTrue(module.isEmpty())
    }

    @Test
    fun `timeout while checking a ring is distinct from a missing answer acknowledgement`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        assertTrue(timeout().contains("входящий вызов"))
        assertEquals(listOf<Effect>(Effect.CheckIncoming(1)), module)
    }

    @Test
    fun `failed CHECK closes the SIP leg immediately and never sends an answer or hangup`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingCheckFailed(1, false))
        assertEquals("Внешний модуль отклонил проверку входящего вызова.", results.single().message)
        assertEquals(Effect.CloseSip(1, winner), sip.last())
        session.onEvent(Event.IncomingConfirmed(1))
        assertEquals(listOf<Effect>(Effect.CheckIncoming(1)), module)
    }

    @Test
    fun `unconfirmed answer is reported without assuming ownership`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        assertTrue(timeout().contains("ответ на GSM"))
        assertTrue(module.none { it is Effect.HangUpGsm })
    }

    @Test
    fun `an answer proved after the end is put down and the log says so without touching the next call`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        val timeout = timeout()
        session.onEvent(Event.GsmAnswered(1))
        session.onEvent(Event.GsmAnswered(1))
        assertEquals(listOf<Effect>(Effect.HangUpGsm(1, late = true)), module.drop(2))
        assertTrue(sip.none { it is Effect.StartAudio })
        assertEquals(1, results.size, "Nothing is claimed before the module has confirmed it")

        reading(CallState.IDLE)
        val next = reading(CallState.RINGING).single()
        assertEquals(LiveStart.Accepted, session.tryStart(next, run.copy(id = 20)))
        session.onEvent(Event.GsmEnded(1))
        assertEquals(1, results.size, "Anyone may have ended the call")
        repeat(2) { session.onEvent(Event.GsmHungUp(1)) }
        assertEquals(2, results.size)
        assertEquals("$timeout\nGSM снят с опозданием, трубка положена.", results.last().message)
        assertEquals(listOf(19L, 19L), results.map { it.id })
        assertEquals(listOf(1L), released, "The next call goes on")
        session.onEvent(Event.SipConfirmed(2, winner))
        session.sipMedia(2, winner, true)
        assertEquals(Effect.CheckIncoming(2), module.last())
    }

    @Test
    fun `a refused hangup is added once to what the log has said about that very call`() = runBlocking {
        owned(1)
        session.onEvent(Event.SipEnded(1, winner))
        val said = checkNotNull(results.single().message)
        reading(CallState.IDLE)
        val next = reading(CallState.RINGING).single()
        assertEquals(LiveStart.Accepted, session.tryStart(next, run.copy(id = 20)))
        repeat(2) { session.onEvent(Event.GsmHangupRefused(1)) }
        session.onEvent(Event.GsmHangupRefused(2))
        assertEquals(listOf(said, "$said\nОтбой отклонён модулем; проверьте телефон."), results.map { it.message })
        assertEquals(results.first().copy(message = null), results.last().copy(message = null))
        assertEquals(listOf(1L), released, "The next call goes on")
    }

    @Test
    fun `the end of a call that nobody has put down adds nothing to the log`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        timeout()
        session.onEvent(Event.GsmEnded(1))
        assertEquals(1, results.size)
        // Neither does a hangup in time.
        reading(CallState.IDLE)
        owned(2)
        session.onEvent(Event.SipEnded(2, winner))
        session.onEvent(Event.GsmEnded(2))
        assertEquals(2, results.size)
    }

    @Test
    fun `a module lost with the call in hand and one lost before the proof are told apart`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        session.onEvent(Event.ModuleLost(1))
        assertEquals("Потеряна связь с внешним модулем.", results.single().message)
        reading(CallState.IDLE)
        val next = reading(CallState.RINGING).single()
        session.tryStart(next, run.copy(id = 20))
        session.onEvent(Event.SipConfirmed(2, winner))
        session.sipMedia(2, winner, true)
        session.onEvent(Event.IncomingConfirmed(2))
        session.onEvent(Event.GsmAnswered(2)) // Sound has not started yet.
        session.onEvent(Event.ModuleLost(2))
        assertEquals("Связь с модулем потеряна. Завершение GSM-вызова не подтверждено; проверьте телефон.", results.last().message)
    }

    @Test
    fun `owned call without SCO reports missing bluetooth audio and releases the call`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        session.onEvent(Event.GsmAnswered(1))
        assertTrue(timeout().contains("Bluetooth"))
        assertEquals(Effect.HangUpGsm(1), module.last())
    }

    @Test
    fun `only winner media can lead to ATA and both audio acknowledgements are required before PCM`() = runBlocking {
        confirmed()
        session.onEvent(Event.SipConfirmed(1, loser))
        session.sipMedia(1, loser, true)
        session.moduleMedia(1, true)
        assertTrue(module.isEmpty())
        session.sipMedia(1, winner, true)
        assertEquals(Effect.CheckIncoming(1), module.single())
        session.onEvent(Event.IncomingConfirmed(1))
        assertIs<Effect.AnswerGsm>(module.last())
        assertTrue(session.mayAnswer(1))
        reading(CallState.OFFHOOK)
        assertFalse(session.mayAnswer(1))
        session.onEvent(Event.GsmAnswered(1))
        assertEquals(Effect.StartAudio(1, winner), sip.last())
        assertEquals(sip.last(), module.last())
        session.moduleStarted(1, true)
        session.sipStarted(1, loser, true)
        assertNull(session.audioDialog(1))
        session.sipStarted(1, winner, true)
        assertEquals(winner, session.audioDialog(1))
        assertNull(session.audioDialog(2))
        session.onEvent(Event.SipEnded(1, winner))
        assertNull(session.audioDialog(1))
        assertEquals(Effect.HangUpGsm(1), module.last())
        assertEquals(listOf(1L), released)
        assertEquals(RunStatus.DONE, results.single().status)
    }

    @Test
    fun `disabling the owning scenario revokes queued ATA even if its acknowledgement is still pending`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        session.cancel("unrelated")
        assertTrue(session.mayAnswer(1))
        session.cancel("home")
        assertFalse(session.mayAnswer(1))
        assertTrue(results.isEmpty())
        session.onEvent(Event.GsmAnswered(1))
        assertEquals(Effect.HangUpGsm(1), module.last())
        assertEquals(RunStatus.CANCELLED, results.single().status)
    }

    @Test
    fun `the SIP side withdraws the right to answer without waiting for its own event`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        goneInSip += loser
        assertTrue(session.mayAnswer(1))
        goneInSip += winner
        assertFalse(session.mayAnswer(1))
    }

    @Test
    fun `the GSM side already released its audio when idle is delivered`() = runBlocking {
        confirmed()
        session.sipMedia(1, winner, true)
        session.onEvent(Event.IncomingConfirmed(1))
        session.onEvent(Event.GsmAnswered(1))
        session.moduleMedia(1, true)
        session.sipStarted(1, winner, true)
        session.moduleStarted(1, true)
        gsmEnded = true
        session.onEvent(Event.GsmEnded(1))
        assertEquals(Effect.CloseSip(1, winner), sip.last())
        assertEquals(RunStatus.DONE, results.single().status)
    }

    private suspend fun owned(id: Long) {
        val ring = reading(CallState.RINGING).single()
        assertEquals(LiveStart.Accepted, session.tryStart(ring, run.copy(id = 18 + id)))
        session.onEvent(Event.SipConfirmed(id, winner))
        session.sipMedia(id, winner, true)
        session.onEvent(Event.IncomingConfirmed(id))
        assertNull(session.audioCounters(id), "Nothing to count before StartAudio")
        session.onEvent(Event.GsmAnswered(id))
        session.moduleMedia(id, true)
    }

    private val sound = ByteArray(320) { 64 }

    @Test
    fun `a finished bridge reports its own audio once and the next one starts from zero`() = runBlocking {
        owned(1)
        val first = checkNotNull(session.audioCounters(1))
        assertNull(session.audioCounters(2))
        session.moduleStarted(1, true)
        now += 1_000
        session.sipStarted(1, winner, true)
        first.frameFromModule(ByteArray(320))
        first.frameFromSip(sound)
        now += 17_900
        session.onEvent(Event.GsmEnded(1))
        assertEquals(RunStatus.DONE, results.single().status)
        assertEquals(
            "Мост установлен.\nЗвук 18 с. Модуль→Robby 1/0, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. Robby→модуль 0/0, пропущено 0, в пути до 0. " +
                "SIP→Robby 1/1. Robby→SIP 0/0.",
            results.single().message,
        )
        assertEquals("Мост установлен.", results.single().actions.single().note)
        assertNull(session.audioCounters(1))

        reading(CallState.IDLE)
        owned(2)
        first.frameFromSip(sound) // A media thread may still hold the previous call's counters.
        session.moduleStarted(2, true)
        session.sipStarted(2, winner, true)
        now += 2_000
        session.onEvent(Event.GsmEnded(2))
        assertEquals(
            "Мост установлен.\nЗвук 2 с. Модуль→Robby 0/0, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. Robby→модуль 0/0, пропущено 0, в пути до 0. " +
                "SIP→Robby 0/0. Robby→SIP 0/0.",
            results.last().message,
        )
    }

    private suspend fun talking() {
        owned(1)
        session.moduleStarted(1, true)
        session.sipStarted(1, winner, true)
        sip.clear()
    }

    @Test
    fun `sound taken to the phone ends SIP without a hangup and says so`() = runBlocking {
        talking()
        session.onEvent(Event.SoundTaken(1))
        assertEquals(listOf(Effect.StopAudio(1), Effect.CloseSip(1, winner)), sip)
        assertTrue(results.single().message!!.startsWith("Звук переведён на телефон; вызов оставлен на телефоне.\nЗвук 0 с."), results.single().message)
        assertEquals(RunStatus.DONE, results.single().status)
        assertTrue(results.single().actions.single().done)
        // SCO comes back 200 ms later, then the call ends.
        session.moduleMedia(1, false)
        session.moduleMedia(1, true)
        session.onEvent(Event.SipEnded(1, winner))
        assertEquals(2, sip.size)
        assertTrue(module.none { it is Effect.HangUpGsm })
        assertEquals(1, results.size)
    }

    @Test
    fun `a call that ends right after its sound has gone was not moved to the phone`() = runBlocking {
        talking()
        session.onEvent(Event.SoundTaken(1))
        repeat(2) { session.onEvent(Event.GsmEnded(1)) }
        assertEquals(2, results.size)
        assertEquals(results[0].copy(message = results[0].message!!.replace("Звук переведён на телефон; вызов оставлен на телефоне.", "Мост установлен.")), results[1])
        assertTrue(results[1].message!!.startsWith("Мост установлен.\nЗвук 0 с."), results[1].message)
        assertTrue(module.none { it is Effect.HangUpGsm })
    }

    @Test
    fun `sound taken before the bridge was up is told as it is`() = runBlocking {
        owned(1)
        session.onEvent(Event.SoundTaken(1))
        session.onEvent(Event.GsmEnded(1))
        assertEquals(listOf("Звук переведён на телефон; вызов оставлен на телефоне.", "Звонок завершён до подключения моста."), results.map { it.message })
        assertEquals(listOf(RunStatus.FAILED, RunStatus.FAILED), results.map { it.status })
    }

    @Test
    fun `sound taken just after the recipient has hung up is added, and withdrawn if the call has ended`() = runBlocking {
        talking()
        session.onEvent(Event.SipEnded(1, winner))
        val ended = results.single()
        session.onEvent(Event.GsmEnded(1))
        assertEquals(1, results.size, "An ordinary end adds nothing")
        session.onEvent(Event.SoundTaken(1))
        assertEquals(ended.copy(message = ended.message + "\nЗвук переведён на телефон; вызов оставлен на телефоне."), results[1])
        session.onEvent(Event.GsmEnded(1))
        assertEquals(ended, results[2])
        assertEquals(3, results.size)
    }

    @Test
    fun `losing the module or cancelling after audio started still reports the audio`() = runBlocking {
        owned(1)
        session.moduleStarted(1, true)
        session.sipStarted(1, winner, true)
        checkNotNull(session.audioCounters(1)).framesSkipped(3)
        session.onEvent(Event.ModuleLost(1))
        assertEquals(RunStatus.FAILED, results.single().status)
        val lost = checkNotNull(results.single().message)
        assertTrue(lost.startsWith("Связь с модулем потеряна. Завершение GSM-вызова не подтверждено; проверьте телефон.\nЗвук 0 с."), lost)
        assertTrue("пропущено 3," in lost, lost)

        reading(CallState.IDLE)
        owned(2)
        session.moduleStarted(2, true) // One side is enough: its audio is already flowing.
        session.cancel()
        assertEquals(RunStatus.CANCELLED, results.last().status)
        assertTrue(results.last().message!!.startsWith("Мост отменён.\nЗвук 0 с."), results.last().message)
    }

    @Test
    fun `a call whose audio never started has no audio summary`() = runBlocking {
        owned(1)
        session.moduleStarted(1, false)
        assertEquals("Аудиоканал моста недоступен.", results.single().message)
        assertNull(session.audioCounters(1))
    }
}
