package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.FakeActivityLog
import com.sbkubric.robby.core.FakeCallWatchStore
import com.sbkubric.robby.core.FakeScenarioRepository
import com.sbkubric.robby.core.MutableClock
import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.BuiltInApplets
import com.sbkubric.robby.core.applets.CallApplet
import com.sbkubric.robby.core.applets.CallWatch
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.engine.HandleEvent
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.Trigger
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BridgeOwnerTest {
    private val clock = MutableClock(Instant.EPOCH)
    private var now = 100L
    private val watch = CallWatch(FakeCallWatchStore()) { null }
    private val log = FakeActivityLog()
    private val effects = mutableListOf<Effect>()
    private val updates = ConcurrentLinkedQueue<Run>()
    private val anna = SipDialog("anna", "a")
    private var directory: SipDirectory? = SipDirectory(
        listOf(SipAccount("anna", "Анна"), SipAccount("bob", "Борис"), SipAccount("robby", "Дом")),
    )
    private var sipReady = true
    private var moduleReady = true
    private var onReadiness: () -> Unit = {}
    private var rejects: (Effect) -> Boolean = { false }
    private val owner = BridgeOwner(
        bridge = CallBridge(), nowMillis = { now }, isCurrent = watch::isCurrent,
        directory = { directory }, sipReady = { onReadiness(); sipReady }, moduleReady = { moduleReady },
        send = {
            check(!rejects(it)) { "private adapter details" }
            effects += it
        },
        complete = { updates.add(it) },
    )

    private fun engine(selection: String? = "only:anna"): HandleEvent {
        val params = selection?.let { mapOf(ExternalModuleApplet.RECIPIENTS to it) }.orEmpty()
        val scenario = Scenario(
            "s", "Дом", trigger = Trigger(CallApplet.INCOMING), actions = listOf(Action(ExternalModuleApplet.BRIDGE, params)),
        )
        return HandleEvent(
            FakeScenarioRepository(scenario), AppletCatalog(BuiltInApplets.catalog.applets + ExternalModuleApplet.applet),
            log, { "Pixel" }, { null }, { null }, clock, owner,
        )
    }

    private suspend fun read(state: CallState, number: String? = null) =
        watch.receive(state, number, clock.now, numberExpected = true) { now }()

    private suspend fun ring(selection: String? = "only:anna"): Run =
        engine(selection)(read(CallState.RINGING, "123").single()).single()

    private suspend fun result(id: Long): Run {
        log.update(updates.single())
        updates.clear()
        return log.get(id)
    }

    @Test
    fun `failed invitation records the final status instead of claiming the recipient ignored a call`() = runBlocking {
        val run = ring()
        owner.onEvent(Event.InviteFailed(1, "anna", 480))
        assertEquals("Вызов не принят. Последний статус SIP: 480.", result(run.id).message)
    }

    @Test
    fun `unavailable or invalid settings never broaden an offer or revive it when ready`() = runBlocking {
        val configured = directory
        suspend fun refused(selection: String? = "all") {
            read(CallState.IDLE)
            val event = read(CallState.RINGING, "123").single()
            val failed = engine(selection)(event).single()
            assertEquals(RunStatus.FAILED, log.get(failed.id).status)
            assertTrue(failed.message.orEmpty().isNotBlank())
            assertTrue(effects.isEmpty())
            directory = configured
            sipReady = true
            moduleReady = true
            engine()(event)
            assertTrue(effects.isEmpty())
        }
        sipReady = false
        refused()
        moduleReady = false
        refused()
        directory = null
        refused()
        for (invalid in listOf(null, "", "only:robby", "only:anna,missing", "only:anna,anna", " all")) refused(invalid)
        read(CallState.IDLE)
        directory = SipDirectory(listOf(SipAccount("bob", "Борис")))
        ring("all")
        assertEquals(listOf("bob"), effects.filterIsInstance<Effect.Invite>().map { it.recipient })
        assertTrue(updates.isEmpty())
        assertTrue(log.pending().isEmpty())
    }

    @Test
    fun `only a current incoming event with an original bridge guard can start`() = runBlocking {
        val event = read(CallState.RINGING, "123").single()
        val action = RunAction(ExternalModuleApplet.BRIDGE, mapOf(ExternalModuleApplet.RECIPIENTS to "all"))
        val guard = log.add(Run("s", "Дом", clock.now, RunStatus.FAILED, null, actions = listOf(action)))
        assertTrue(owner.tryStart(event.copy(triggerId = CallApplet.MISSED), guard) is LiveStart.Rejected)
        for (invalid in listOf(
            guard.copy(id = 0), guard.copy(test = true), guard.copy(late = true), guard.copy(status = RunStatus.PENDING),
            guard.copy(actions = listOf(action, action)), guard.copy(actions = listOf(action.copy(id = "other"))),
            guard.copy(actions = listOf(action.copy(done = true))),
        )) assertTrue(owner.tryStart(event, invalid) is LiveStart.Rejected)
        read(CallState.OFFHOOK)
        assertEquals(RunStatus.FAILED, engine()(event).single().status)
        read(CallState.IDLE)
        read(CallState.RINGING)
        val late = read(CallState.IDLE).first()
        assertEquals(RunStatus.FAILED, engine()(late).single().status)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun `losing the live marker while waiting for HFP disarms ATA but still closes the winner`() = runBlocking {
        val first = ring()
        owner.onEvent(Event.SipConfirmed(1, anna))
        read(CallState.OFFHOOK)
        owner.onEvent(Event.IncomingConfirmed(1))
        owner.onEvent(Event.GsmAnswered(1))
        assertEquals(Effect.CloseSip(1, anna), effects.last())
        assertTrue(effects.none { it is Effect.AnswerGsm || it is Effect.HangUpGsm })
        assertEquals(RunStatus.FAILED, result(first.id).status)
        read(CallState.IDLE)
        ring()
        read(CallState.IDLE)
        owner.onEvent(Event.SipConfirmed(2, anna))
        assertEquals(Effect.CloseSip(2, anna), effects.last())
        assertEquals(1, effects.count { it is Effect.CheckIncoming })
    }

    @Test
    fun `readiness is checked again before ATA audio attachment and hangup`() = runBlocking {
        val first = ring()
        owner.onEvent(Event.SipConfirmed(1, anna))
        sipReady = false
        owner.onEvent(Event.IncomingConfirmed(1))
        assertTrue(effects.none { it is Effect.AnswerGsm })
        assertEquals(RunStatus.FAILED, result(first.id).status)

        read(CallState.IDLE)
        sipReady = true
        val second = ring()
        owner.onEvent(Event.SipConfirmed(2, anna))
        owner.onEvent(Event.IncomingConfirmed(2))
        owner.onEvent(Event.GsmAnswered(2))
        moduleReady = false
        owner.onEvent(Event.AudioReady(2, true))
        assertTrue(effects.none { it is Effect.StartAudio || it is Effect.HangUpGsm })
        assertEquals(RunStatus.FAILED, result(second.id).status)

        read(CallState.IDLE)
        moduleReady = true
        val third = ring()
        connect(3)
        owner.onAudioStarted(3, anna)
        moduleReady = false
        owner.onEvent(Event.SipEnded(3, anna))
        assertTrue(Effect.StopAudio(3) in effects)
        assertTrue(effects.none { it is Effect.HangUpGsm })
        assertEquals(RunStatus.FAILED, result(third.id).status)
    }

    private fun connect(id: Long) {
        owner.onEvent(Event.SipConfirmed(id, anna))
        owner.onEvent(Event.IncomingConfirmed(id))
        owner.onEvent(Event.GsmAnswered(id))
        owner.onEvent(Event.AudioReady(id, true))
    }

    @Test
    fun `only an exact audio acknowledgement before the setup deadline can yield success`() = runBlocking {
        val first = ring()
        owner.onAudioStarted(1, anna)
        connect(1)
        owner.onAudioStarted(1, anna.copy(id = "other"))
        owner.onAudioStarted(2, anna)
        owner.onEvent(Event.GsmEnded(1))
        assertEquals(RunStatus.FAILED, result(first.id).status)
        assertTrue(effects.none { it is Effect.HangUpGsm })

        read(CallState.IDLE)
        val second = ring()
        connect(2)
        now = 5_100
        owner.onAudioStarted(2, anna)
        owner.onEvent(Event.Wake(2))
        assertTrue(Effect.HangUpGsm(2) in effects)
        assertEquals(RunStatus.FAILED, result(second.id).status)

        read(CallState.IDLE)
        val third = ring()
        connect(3)
        now += 5_000
        owner.onEvent(Event.Wake(3))
        assertTrue(Effect.StopAudio(3) in effects)
        assertEquals(RunStatus.FAILED, result(third.id).status)
        owner.onAudioStarted(3, anna)
        owner.onEvent(Event.SipEnded(3, anna))
        assertTrue(updates.isEmpty())
    }

    @Test
    fun `failed enqueue unwinds a partial start without an orphan or a second log writer`() = runBlocking {
        rejects = { it is Effect.Invite && it.recipient == "bob" }
        val first = ring("all")
        assertEquals(Effect.Invite(1, "anna"), effects.first())
        assertTrue(Effect.CancelInvite(1, "anna") in effects)
        assertEquals(RunStatus.FAILED, log.get(first.id).status)
        assertTrue("private" !in first.message.orEmpty())
        assertTrue(updates.isEmpty())

        read(CallState.IDLE)
        rejects = { it is Effect.WakeAt }
        val second = ring()
        assertTrue(Effect.CancelInvite(2, "anna") in effects)
        assertEquals(RunStatus.FAILED, log.get(second.id).status)
        read(CallState.IDLE)
        rejects = { false }
        ring()
        assertTrue(Effect.Invite(3, "anna") in effects)
    }

    @Test
    fun `enqueue failure during setup or cleanup cannot strand the line or skip other cleanup`() = runBlocking {
        val faults = listOf<(Effect) -> Boolean>(
            { it is Effect.CancelInvite }, { it is Effect.CheckIncoming }, { it is Effect.AnswerGsm },
            { it is Effect.StartAudio || it is Effect.CloseSip }, { it is Effect.StopAudio },
        )
        faults.forEachIndexed { index, fault ->
            val id = index + 1L
            read(CallState.IDLE)
            rejects = fault
            val guard = ring("all")
            assertTrue(Effect.Invite(id, "anna") in effects)
            connect(id)
            owner.onAudioStarted(id, anna)
            owner.onEvent(Event.SipEnded(id, anna))
            val run = result(guard.id)
            assertEquals(RunStatus.FAILED, run.status)
            assertTrue("private" !in run.message.orEmpty())
            assertEquals(Effect.AnswerGsm(id, 5_100) in effects, Effect.HangUpGsm(id) in effects)
        }
    }

    @Test
    fun `cancel during ATA waits for proof and rejects a competing call without overwriting its run`() = runBlocking {
        val first = ring()
        owner.onEvent(Event.SipConfirmed(1, anna))
        owner.onEvent(Event.IncomingConfirmed(1))
        owner.cancel()
        owner.cancel()
        assertEquals(Effect.CloseSip(1, anna), effects.last())
        assertTrue(updates.isEmpty())
        read(CallState.IDLE)
        val other = ring()
        assertEquals(RunStatus.FAILED, other.status)
        assertTrue(effects.none { it.callId == 2L })
        owner.onEvent(Event.GsmAnswered(1))
        assertEquals(Effect.HangUpGsm(1), effects.last())
        assertEquals(RunStatus.CANCELLED, result(first.id).status)
        assertEquals(other, log.get(other.id))

        read(CallState.IDLE)
        val next = ring()
        owner.cancel()
        assertEquals(Effect.CancelInvite(3, "anna"), effects.last())
        assertEquals(RunStatus.CANCELLED, result(next.id).status)
        owner.cancel()
        assertTrue(updates.isEmpty())
    }

    private fun race(first: Event, second: Event) {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val gate = CyclicBarrier(2)
            val jobs = listOf(first, second).map { event ->
                pool.submit {
                    gate.await(5, SECONDS)
                    owner.onEvent(event)
                }
            }
            jobs.forEach { it.get(5, SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `two simultaneous answers yield one winner one ATA and one final entry`() = runBlocking {
        val bob = SipDialog("bob", "b")
        val run = ring("all")
        race(Event.SipConfirmed(1, anna), Event.SipConfirmed(1, bob))
        val loser = effects.filterIsInstance<Effect.CloseSip>().single().dialog
        val winner = setOf(anna, bob).minus(loser).single()
        assertEquals(Effect.CancelInvite(1, loser.recipient), effects.filterIsInstance<Effect.CancelInvite>().single())
        assertEquals(1, effects.count { it is Effect.CheckIncoming })
        owner.onEvent(Event.SipEnded(1, loser))
        race(Event.IncomingConfirmed(1), Event.IncomingConfirmed(1))
        assertEquals(1, effects.count { it is Effect.AnswerGsm })
        race(Event.AudioReady(1, true), Event.GsmAnswered(1))
        assertEquals(Effect.StartAudio(1, winner), effects.filterIsInstance<Effect.StartAudio>().single())
        owner.onAudioStarted(1, winner)
        now += 25_000
        owner.onEvent(Event.Wake(1))
        assertTrue(updates.isEmpty())
        race(Event.SipEnded(1, winner), Event.GsmEnded(1))
        assertEquals(1, effects.count { it is Effect.StopAudio })
        assertEquals(RunStatus.DONE, result(run.id).status)
    }

    @Test
    fun `answer racing a deadline loses and late callbacks cannot cancel another attempt`() = runBlocking {
        val run = ring()
        now += 25_000
        race(Event.SipConfirmed(1, anna), Event.Wake(1))
        assertEquals(listOf(Effect.CancelInvite(1, "anna"), Effect.CloseSip(1, anna)), effects.takeLast(2))
        assertTrue(effects.none { it is Effect.CheckIncoming || it is Effect.AnswerGsm || it is Effect.HangUpGsm })
        val timeout = result(run.id)
        assertEquals(RunStatus.FAILED, timeout.status)
        assertEquals("Время ожидания ответа истекло.", timeout.message)

        read(CallState.IDLE)
        val next = ring()
        connect(2)
        owner.onAudioStarted(2, anna)
        owner.onEvent(Event.Wake(1))
        owner.onEvent(Event.GsmEnded(1))
        owner.onEvent(Event.SipConfirmed(1, anna))
        assertEquals(Effect.CloseSip(1, anna), effects.last())
        rejects = { it is Effect.CloseSip && it.callId == 1L }
        owner.onEvent(Event.SipConfirmed(1, anna))
        assertTrue(updates.isEmpty())
        owner.onEvent(Event.GsmEnded(2))
        assertEquals(RunStatus.DONE, result(next.id).status)
        assertEquals(timeout, log.get(run.id))
    }

    @Test
    fun `a deadline crossed during readiness checks still prevents ATA`() = runBlocking {
        val first = ring()
        owner.onEvent(Event.SipConfirmed(1, anna))
        now = 5_099
        onReadiness = { now = 5_100 }
        owner.onEvent(Event.IncomingConfirmed(1))
        assertTrue(effects.none { it is Effect.AnswerGsm || it is Effect.HangUpGsm })
        assertEquals(Effect.CloseSip(1, anna), effects.last())
        assertEquals(RunStatus.FAILED, result(first.id).status)
    }

    @Test
    fun `a still ringing but expired offer is rejected by the bridge and reported by the engine`() = runBlocking {
        read(CallState.RINGING)
        now += 25_000
        val expired = ring()
        assertEquals(RunStatus.FAILED, expired.status)
        assertEquals("Время ожидания ответа истекло.", log.get(expired.id).message)
        assertTrue(effects.isEmpty() && updates.isEmpty())
    }

    @Test
    fun `a failed readiness read after accepting an offer fails closed and leaves the next line available`() = runBlocking {
        val first = ring()
        owner.onEvent(Event.SipConfirmed(1, anna))
        onReadiness = { error("private details") }
        owner.onEvent(Event.IncomingConfirmed(1))
        assertTrue(effects.none { it is Effect.AnswerGsm || it is Effect.HangUpGsm })
        assertEquals(Effect.CloseSip(1, anna), effects.last())
        val failed = result(first.id)
        assertEquals(RunStatus.FAILED, failed.status)
        assertTrue("private" !in failed.message.orEmpty())
        onReadiness = {}
        read(CallState.IDLE)
        ring()
        assertTrue(Effect.Invite(2, "anna") in effects)
    }

    @Test
    fun `a real incoming call bridges after HFP proof and updates only its original log entry`() = runBlocking {
        val other = log.add(Run("other", "Другое", clock.now, RunStatus.DONE, null))
        read(CallState.RINGING)
        now = 900
        val guard = ring()
        assertEquals(2L, guard.id)
        assertEquals(RunStatus.FAILED, log.get(guard.id).status)
        assertTrue(log.pending().isEmpty())
        assertEquals(listOf<Effect>(Effect.Invite(1, "anna"), Effect.WakeAt(1, 25_100)), effects)

        owner.onEvent(Event.SipConfirmed(1, anna))
        owner.onEvent(Event.IncomingConfirmed(1))
        assertEquals(listOf(Effect.CheckIncoming(1), Effect.WakeAt(1, 5_900), Effect.AnswerGsm(1, 5_900)), effects.takeLast(3))
        read(CallState.OFFHOOK)
        owner.onEvent(Event.GsmAnswered(1))
        owner.onEvent(Event.AudioReady(1, true))
        assertEquals(Effect.StartAudio(1, anna), effects.last())
        assertTrue(updates.isEmpty())
        owner.onAudioStarted(1, anna)
        owner.onEvent(Event.SipEnded(1, anna))
        assertEquals(listOf(Effect.StopAudio(1), Effect.HangUpGsm(1)), effects.takeLast(2))
        val done = result(guard.id)
        assertEquals(RunStatus.DONE, done.status)
        assertEquals(guard.actions.single().params, done.actions.single().params)
        assertTrue(done.actions.single().done && !done.late)
        assertEquals(other, log.get(other.id))
    }
}
