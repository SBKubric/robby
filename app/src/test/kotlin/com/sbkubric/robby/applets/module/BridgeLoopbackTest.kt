package com.sbkubric.robby.applets.module

import com.sbkubric.robby.applets.bridge.ModuleLeg
import com.sbkubric.robby.applets.bridge.drainGsmOnShutdown
import com.sbkubric.robby.applets.sip.SipPcm
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.CallWatch
import com.sbkubric.robby.core.applets.CallWatchStore
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.bridge.BridgeSession
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real link and call logic over a byte stream each way. Only the module's reports and SIP callbacks are scripted. */
class BridgeLoopbackTest {
    private val now = AtomicLong(100)
    private val watch = CallWatch(object : CallWatchStore {
        private var saved: CallWatch.Ringing? = null
        override fun load() = saved
        override fun save(ringing: CallWatch.Ringing?) { saved = ringing }
    }) { null }
    private val run = Run(
        "home", "Дом", Instant.EPOCH, RunStatus.FAILED, null, id = 19,
        actions = listOf(RunAction(ExternalModuleApplet.BRIDGE, mapOf(ExternalModuleApplet.RECIPIENTS to "all"))),
    )
    private val winner = SipDialog("office", "leg-1")
    private val loser = SipDialog("desk", "leg-2")
    private val token = byteArrayOf(0x12, 0x34, 0x56, 0x78)
    private var pcm = SipPcm()
    private val sip = mutableListOf<Effect>()
    private val module = mutableListOf<Effect>()
    private val rejected = mutableListOf<Effect>()
    private val results = mutableListOf<Run>()
    private val ready = CountDownLatch(1)
    private val offered = AtomicInteger()
    private val callbacks = LinkedBlockingQueue<BridgeSession.() -> Unit>()
    private lateinit var session: BridgeSession
    private lateinit var link: ModuleLink
    private lateinit var toPhone: BytePipe
    private lateinit var toModule: BytePipe
    private var mayHangup: () -> Boolean = { true }
    private val moves = AtomicInteger()

    @Test
    fun gsmIdleClosesWinnerWithoutHangupAndCompletesOnce() = withBridge { peer ->
        val id = connect(peer, activeFirst = true)
        peer.idle()
        deliverNext("GSM ended")
        assertEquals(listOf(Effect.StopAudio(id), Effect.CloseSip(id, winner)), sip)
        assertTrue(module.none { it is Effect.HangUpGsm })
        finished(id)
    }

    @Test
    fun sipByeStopsAudioAndHangsUpOnlyOwnedGsmCallOnce() = withBridge { peer ->
        val id = connect(peer, activeFirst = false)
        session.onEvent(Event.SipEnded(id, winner))
        assertEquals(Effect.StopAudio(id), sip.single())
        assertContentEquals(byteArrayOf(), peer.expect("audio_stop", id))
        peer.ack(id, 8)
        assertContentEquals(token, peer.expect("hangup", id))
        peer.ack(id, 6)
        peer.idle()
        peer.expectSilence()
        while (callbacks.isNotEmpty()) deliverNext("audio stopped") // An ordinary hangup adds nothing to the log.
        assertEquals(listOf(Effect.HangUpGsm(id)), module.filterIsInstance<Effect.HangUpGsm>())
        finished(id)
    }

    private fun soundLeaves(peer: Peer): Long {
        val id = connect(peer, activeFirst = true)
        module.clear()
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
        deliverNext("sound taken")
        assertEquals(listOf(Effect.StopAudio(id), Effect.CloseSip(id, winner)), sip)
        assertContentEquals(byteArrayOf(), peer.expect("audio_stop", id))
        peer.ack(id, 8)
        assertEquals("$TAKEN\n$AUDIO", results.single().message)
        return id
    }

    @Test
    fun soundTakenToThePhoneEndsSipAndSendsNoHangupEvenIfItComesBack() = withBridge { peer ->
        val id = soundLeaves(peer)
        now.addAndGet(200)
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(1))
        peer.expectSilence()
        while (callbacks.isNotEmpty()) deliverNext("SCO is back")
        session.onEvent(Event.SipEnded(id, winner))
        peer.expectSilence()
        now.addAndGet(4_000)
        peer.idle() // The owner of the phone has finished talking.
        assertNull(callbacks.poll(75, TimeUnit.MILLISECONDS))
        assertTrue(module.none { it is Effect.HangUpGsm || it is Effect.StartAudio })
        assertEquals(listOf(RunStatus.DONE), results.map { it.status })
        assertTrue(link.isReady)
    }

    @Test
    fun aCallThatTheOtherSideEndsLosesItsScoFirstAndIsNotCalledMoved() = withBridge { peer ->
        soundLeaves(peer)
        now.addAndGet(29)
        peer.idle()
        peer.expectSilence()
        while (callbacks.isNotEmpty()) deliverNext("GSM ended")
        assertEquals(listOf("$TAKEN\n$AUDIO", "Мост установлен.\n$AUDIO"), results.map { it.message })
        assertTrue(module.none { it is Effect.HangUpGsm })
    }

    private fun Peer.soundGone() {
        send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
        eventually { moves.get() == 1 }
    }

    /** SIP has ended, SCO has gone, and the bridge has wanted to hang up. */
    private fun movedToThePhone(peer: Peer, id: Long) {
        peer.expect("audio_stop", id)
        peer.ack(id, 8)
        peer.expectSilence()
        assertEquals(listOf(Effect.HangUpGsm(id)), module.filterIsInstance<Effect.HangUpGsm>())
        while (callbacks.isNotEmpty()) deliverNext("sound taken")
        assertEquals(listOf("Мост установлен.\n$AUDIO", "Мост установлен.\n$AUDIO\n$TAKEN"), results.map { it.message })
        assertTrue(link.isReady)
    }

    @Test
    fun sipThatEndsRightAfterScoHasGoneIsAMoveToThePhone() = withBridge { peer ->
        val id = connect(peer, activeFirst = true)
        peer.soundGone()
        session.onEvent(Event.SipEnded(id, winner)) // Before the session has heard about the sound.
        movedToThePhone(peer, id)
    }

    @Test
    fun scoThatGoesRightAfterSipHasEndedIsAMoveToThePhone() = withBridge { peer ->
        val id = connect(peer, activeFirst = true)
        toModule.held = true
        session.onEvent(Event.SipEnded(id, winner))
        toModule.awaitWork() // The hangup waits behind audio_stop.
        peer.soundGone()
        toModule.held = false
        movedToThePhone(peer, id)
    }

    private fun scoGoesAtTheWriter(peer: Peer): Long {
        val id = connect(peer, activeFirst = true)
        mayHangup = {
            if (Thread.currentThread().name == "Robby module writer") peer.soundGone()
            true
        }
        session.onEvent(Event.SipEnded(id, winner))
        movedToThePhone(peer, id)
        return id
    }

    @Test
    fun aHangupWithdrawnAtTheWriterIsAMoveToThePhone() = withBridge { peer ->
        scoGoesAtTheWriter(peer)
        now.addAndGet(1_000)
        peer.idle()
        assertNull(callbacks.poll(75, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aHangupWithdrawnBecauseTheCallerHasHungUpIsAnOrdinaryEnd() = withBridge { peer ->
        val id = scoGoesAtTheWriter(peer)
        now.addAndGet(10)
        peer.idle()
        deliverNext("GSM ended")
        assertEquals("Мост установлен.\n$AUDIO", results.last().message)
        assertEquals(3, results.size)
        peer.expectSilence()
        assertTrue(link.isReady)
        assertNull(session.audioDialog(id))
    }

    @Test
    fun scoThatGoesAfterOurOwnHangupIsNotAMove() = withBridge { peer ->
        val id = connect(peer, activeFirst = true)
        session.onEvent(Event.SipEnded(id, winner))
        peer.expect("audio_stop", id)
        peer.ack(id, 8)
        assertContentEquals(token, peer.expect("hangup", id))
        peer.ack(id, 6)
        now.addAndGet(800)
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
        peer.expectSilence()
        now.addAndGet(10)
        peer.idle()
        peer.expectSilence()
        while (callbacks.isNotEmpty()) deliverNext("audio stopped")
        assertTrue(link.isReady)
        finished(id)
    }

    @Test
    fun shutdownDrainsSentAtaAndWaitsForGsmIdleAfterHangup() = withBridge(RunStatus.CANCELLED) { peer ->
        val id = answer(peer)
        runBlocking {
            val stopping = launch(start = CoroutineStart.UNDISPATCHED) {
                drainGsmOnShutdown(session, { session.cancel() }, link::awaitGsmDrain, link::close)
            }
            assertFalse(stopping.isCompleted, "Shutdown must not close the channel while an executed ATA is unconfirmed")
            peer.ack(id, 5)
            peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
            deliverNext("GSM answered during shutdown")
            assertContentEquals(token, peer.expect("hangup", id))
            peer.ack(id, 6)
            assertNull(withTimeoutOrNull(80) { stopping.join(); true }, "A HANGUP ACK is not CALL(IDLE)")
            peer.idle()
            withTimeout(2_000) { stopping.join() }
            assertEquals(listOf(Effect.HangUpGsm(id)), module.filterIsInstance<Effect.HangUpGsm>())
        }
    }

    @Test
    fun shutdownDoesNotWaitForACallThatTheModuleRefusesToPutDown() = withBridge(RunStatus.CANCELLED) { peer ->
        val id = answer(peer)
        runBlocking {
            val stopping = launch(start = CoroutineStart.UNDISPATCHED) {
                drainGsmOnShutdown(session, { session.cancel() }, link::awaitGsmDrain, link::close)
            }
            peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
            peer.ack(id, 5)
            deliverNext("GSM answered during shutdown")
            assertContentEquals(token, peer.expect("hangup", id))
            assertNull(withTimeoutOrNull(80) { stopping.join(); true }, "There is no verdict yet")
            peer.send("error", id, byteArrayOf(6) + token)
            withTimeout(1_000) { stopping.join() }
        }
        deliverNext("hangup refused")
        assertEquals(listOf("Мост отменён.", "Мост отменён.\nОтбой отклонён модулем; проверьте телефон."), results.map { it.message })
        assertEquals(listOf(Effect.HangUpGsm(id)), module.filterIsInstance<Effect.HangUpGsm>())
    }

    @Test
    fun aChannelLostDuringTheConversationEndsSipAndAsksToCheckThePhone() = withBridge(RunStatus.FAILED) { peer ->
        val id = connect(peer, activeFirst = true)
        module.clear()
        toPhone.close()
        deliverNext("module lost")
        assertEquals(listOf(Effect.StopAudio(id), Effect.CloseSip(id, winner)), sip)
        assertTrue(module.none { it is Effect.HangUpGsm }, "Nobody proves any more whose call it would end")
        assertEquals(
            "Связь с модулем потеряна. Завершение GSM-вызова не подтверждено; проверьте телефон. Причина: модуль закрыл канал.\n$AUDIO",
            results.single().message,
        )
        // The other callbacks of the lost link change nothing.
        while (callbacks.isNotEmpty()) callbacks.remove().invoke(session)
        assertFalse(link.bind(id))
        assertEquals(1, results.size)
    }

    @Test
    fun anAnswerConfirmedAfterTheSetupDeadlineIsPutDownOnce() = withBridge(RunStatus.FAILED) { peer ->
        val id = answer(peer)
        now.addAndGet(5_000)
        session.onEvent(Event.Wake(id))
        lateProof(peer, id, "Модуль не подтвердил ответ на GSM-вызов вовремя.")
    }

    @Test
    fun anAnswerConfirmedAfterACancellationHasRunOutIsPutDownOnce() = withBridge(RunStatus.CANCELLED) { peer ->
        val id = answer(peer)
        session.cancel()
        assertTrue(results.isEmpty())
        now.addAndGet(5_000)
        session.onEvent(Event.Wake(id))
        lateProof(peer, id, "Мост отменён.")
    }

    @Test
    fun aProofThatItselfFindsTheDeadlinePassedHasNoMoreRightsThanALaterOne() = withBridge(RunStatus.FAILED) { peer ->
        val id = answer(peer)
        now.addAndGet(5_000) // The timer has not been heard yet.
        peer.expect("ping", 0)
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
        peer.ack(id, 5)
        deliverNext("proof and deadline at once")
        assertEquals("Модуль не подтвердил ответ на GSM-вызов вовремя.", results.single().message)
        assertEquals(Effect.HangUpGsm(id, late = true), module.last())
        peer.expectSilence()
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(1))
        assertContentEquals(token, peer.expect("hangup", id))
    }

    @Test
    fun aLateHangupThatTheModuleHasNotConfirmedIsNotCalledOne() = unconfirmedLateHangup(refused = false)

    @Test
    fun aLateHangupThatTheModuleHasRefusedIsNotCalledOne() = unconfirmedLateHangup(refused = true)

    private fun unconfirmedLateHangup(refused: Boolean) = withBridge(RunStatus.FAILED) { peer ->
        val id = answer(peer)
        now.addAndGet(5_000)
        session.onEvent(Event.Wake(id))
        peer.expect("ping", 0)
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(1))
        peer.ack(id, 5)
        deliverNext("late proof")
        peer.expect("hangup", id)
        if (refused) peer.send("error", id, byteArrayOf(6) + token)
        peer.idle() // The other side may have ended it.
        peer.expectSilence()
        if (refused) deliverNext("hangup refused")
        assertNull(callbacks.poll(75, TimeUnit.MILLISECONDS))
        val reason = "Модуль не подтвердил ответ на GSM-вызов вовремя."
        assertEquals(listOfNotNull(reason, "$reason\nОтбой отклонён модулем; проверьте телефон.".takeIf { refused }), results.map { it.message })
        assertTrue(link.isReady)
    }

    @Test
    fun anOrdinaryHangupThatTheModuleRefusesIsNeitherRepeatedNorCalledDone() = withBridge { peer ->
        val id = connect(peer, activeFirst = true)
        session.onEvent(Event.SipEnded(id, winner))
        peer.expect("audio_stop", id)
        peer.ack(id, 8)
        peer.expect("hangup", id)
        peer.send("error", id, byteArrayOf(6) + token)
        peer.expectSilence()
        assertTrue(link.isReady)
        assertEquals(listOf(Effect.HangUpGsm(id)), module.filterIsInstance<Effect.HangUpGsm>())
        while (callbacks.isNotEmpty()) deliverNext("audio stopped, hangup refused")
        assertEquals(listOf("Мост установлен.\n$AUDIO", "Мост установлен.\n$AUDIO\nОтбой отклонён модулем; проверьте телефон."), results.map { it.message })
        assertEquals(listOf(RunStatus.DONE, RunStatus.DONE), results.map { it.status })
    }

    @Test
    fun anAnswerConfirmedAfterTheWinnersHangupHasRunOutIsPutDownOnce() = withBridge(RunStatus.FAILED) { peer ->
        val id = answer(peer)
        session.onEvent(Event.SipEnded(id, winner))
        now.addAndGet(5_000)
        session.onEvent(Event.Wake(id))
        lateProof(peer, id, "Звонок завершён до подключения моста.")
    }

    /** The attempt is over; the module proves its ATA two seconds later. */
    private fun lateProof(peer: Peer, id: Long, reason: String) {
        assertEquals(reason, results.single().message)
        assertTrue(module.none { it is Effect.HangUpGsm })
        peer.expect("ping", 0)
        val sipBefore = sip.toList()
        now.addAndGet(2_000)
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(1))
        peer.ack(id, 5)
        deliverNext("late proof")
        assertContentEquals(token, peer.expect("hangup", id))
        assertEquals(1, results.size)
        peer.ack(id, 5)
        repeat(2) { peer.ack(id, 6) }
        deliverNext("hangup confirmed")
        peer.idle()
        peer.expectSilence()
        assertNull(callbacks.poll(75, TimeUnit.MILLISECONDS))
        assertEquals(listOf(reason, "$reason\nGSM снят с опозданием, трубка положена."), results.map { it.message })
        assertEquals(listOf(run.id, run.id), results.map { it.id })
        assertEquals(listOf(Effect.HangUpGsm(id, late = true)), module.filterIsInstance<Effect.HangUpGsm>())
        assertEquals(sipBefore, sip, "Neither SIP nor sound comes back")
        assertTrue(module.none { it is Effect.StartAudio } && rejected.isEmpty())
    }

    @Test
    fun aChannelLostBeforeTheAnswerLeavesTheCallRingingWithoutAWarning() = withBridge(RunStatus.FAILED) { peer ->
        val id = ring(peer)
        toPhone.close()
        deliverNext("module lost")
        assertEquals(Effect.CloseSip(id, winner), sip.single())
        assertEquals("Потеряна связь с внешним модулем: модуль закрыл канал.", results.single().message)
    }

    private fun reading(state: CallState) = runBlocking {
        watch.receive(state, null, Instant.EPOCH, numberExpected = false, elapsedMillis = now::get)()
    }

    private fun answer(peer: Peer): Long {
        val id = ring(peer)
        peer.ack(id, 10)
        deliverNext("check confirmed")
        assertContentEquals(token, peer.expect("answer", id))
        reading(CallState.OFFHOOK)
        assertFalse(session.mayAnswer(id))
        return id
    }

    /** Up to CHECK, which the module has not answered yet. */
    private fun ring(peer: Peer): Long {
        peer.idle()
        peer.send("call", 0, byteArrayOf(1) + token + byteArrayOf(0))
        // HFP last makes readiness a barrier for the two ordered CALL reports, without pre-binding.
        peer.send("hfp", 0, byteArrayOf(1))
        assertTrue(ready.await(2, TimeUnit.SECONDS), "HFP not ready")
        val ring = reading(CallState.RINGING).single()
        val id = assertNotNull(ring.liveCall).id
        assertEquals(LiveStart.Accepted, session.tryStart(ring, run))
        assertEquals(listOf<Effect>(Effect.Invite(id, "desk"), Effect.Invite(id, "office")), sip)
        session.onEvent(Event.SipProvisional(id, loser.recipient))
        session.onEvent(Event.SipConfirmed(id, winner))
        session.onEvent(Event.SipConfirmed(id, loser))
        assertEquals(listOf(Effect.CancelInvite(id, loser.recipient), Effect.CloseSip(id, loser)), sip.drop(2))
        sip.clear()
        session.sipMedia(id, loser, true)
        assertTrue(module.isEmpty())
        session.sipMedia(id, winner, true)
        assertContentEquals(token, peer.expect("check", id))
        assertEquals(Effect.CheckIncoming(id), module.single())
        return id
    }

    private fun connect(peer: Peer, activeFirst: Boolean): Long {
        val id = answer(peer)
        if (!activeFirst) peer.ack(id, 5)
        peer.send("call", 0, byteArrayOf(2) + token + byteArrayOf(1))
        deliverNext(if (activeFirst) "SCO ready" else "GSM answered")
        assertTrue(sip.isEmpty())
        if (activeFirst) peer.ack(id, 5)
        deliverNext(if (activeFirst) "GSM answered" else "SCO ready")
        assertEquals(Effect.StartAudio(id, winner), sip.single())
        sip.clear()
        assertContentEquals(byteArrayOf(1, 1), peer.expect("audio_start", id))
        assertNull(session.audioDialog(id))
        pcm = SipPcm(session.audioCounters(id)) // As SipAdapter does for each StartAudio.
        peer.ack(id, 7)
        deliverNext("module audio started")
        session.sipStarted(id, loser, true)
        assertNull(session.audioDialog(id))
        assertContentEquals(ByteArray(160) { -1 }, peer.sound(id))
        pcm.open()
        session.sipStarted(id, winner, true)
        assertEquals(winner, session.audioDialog(id))

        // Advance one playout interval only after both frames are queued.
        val fromSip = ByteArray(SipPcm.FRAME_BYTES) { if (it % 2 == 0) 0xe8.toByte() else 3 } // 1000 is ce in µ-law.
        val fromModule = ByteArray(160) { (255 - it).toByte() }
        assertTrue(pcm.offerFromSip(fromSip))
        peer.module.sendSound(id, slot = 0, ulaw = fromModule)
        val heard = ByteArray(SipPcm.FRAME_BYTES)
        eventually { offered.get() == 1 }
        repeat(2) { pcm.readForSip(heard) } // The first period waits for a second frame.
        assertContentEquals(ContractModule.pcm(fromModule), heard)
        now.addAndGet(20)
        assertContentEquals(ByteArray(160) { 0xce.toByte() }, peer.sound(id))
        // The worker counts a frame just after the peer has already received it.
        eventually { "Robby→модуль 2/1," in checkNotNull(session.audioCounters(id)).summary(0) }
        assertTrue(results.isEmpty())
        return id
    }

    private fun finished(id: Long) {
        assertNull(session.audioDialog(id))
        assertEquals(run.id, results.single().id)
        assertEquals("Мост установлен.\n$AUDIO", results.single().message)
        reading(CallState.IDLE)
        session.onEvent(Event.SipEnded(id, winner))
        session.onEvent(Event.Wake(id))
        session.sipStarted(id, winner, true)
        assertNull(session.audioDialog(id))
    }

    // Run the control callbacks serially on the test thread, never inside the link worker.
    private fun deliverNext(description: String) {
        assertNotNull(callbacks.poll(2, TimeUnit.SECONDS), "Missing callback: $description").invoke(session)
    }

    private fun withBridge(expectedStatus: RunStatus = RunStatus.DONE, test: (Peer) -> Unit) {
        toModule = BytePipe().apply { timeoutMillis = 2_000 }
        toPhone = BytePipe()
        link = ModuleLink(toPhone.input, toModule.output, { toModule.close(); toPhone.close() }, now::get,
            onReady = { if (it) ready.countDown() },
            onEvent = { event ->
                callbacks.add { onEvent(event) }
                if (event is Event.SoundTaken) moves.incrementAndGet()
            },
            mayAnswer = { session.mayAnswer(it) }, mayHangup = { mayHangup() },
            onMediaReady = { id, ready -> callbacks.add { moduleMedia(id, ready) } },
            onAudioStarted = { id, started -> callbacks.add { moduleStarted(id, started) } },
            onPcm = { id, slot, frame -> if (session.audioDialog(id) == winner && pcm.offerFromModule(slot, frame)) offered.incrementAndGet() },
            pollPcm = { id -> if (session.audioDialog(id) == winner) pcm.pollForModule() else null },
            audioCounters = { session.audioCounters(it) }, maxWaitMillis = 5,
        )
        val leg = ModuleLeg(link::dispatch, { link.isReady }, { link.closure })
        session = BridgeSession(
            directory = SipDirectory(listOf(SipAccount("office", "Офис"), SipAccount("desk", "Стол"))),
            timeoutMillis = 25_000, nowMillis = now::get, isCurrent = watch::isCurrent,
            sipReady = { true }, sipUsable = { _, _ -> true }, moduleReady = { link.isReady }, bind = link::bind, release = link::release,
            toSip = sip::add, toModule = { effect ->
                module.add(effect)
                leg.send(effect).also { if (!it) rejected.add(effect) }
            },
            schedule = {}, complete = { results.add(leg.describe(it)) },
        )
        val worker = FutureTask { link.serve() }
        thread(isDaemon = true) { worker.run() }
        try {
            test(Peer(ContractModule(toModule.input, toPhone.output).apply { shake() }))
        } finally {
            link.close()
            worker.get(2, TimeUnit.SECONDS)
            pcm.close()
        }
        while (callbacks.isNotEmpty()) callbacks.remove().invoke(session)
        val result = results.last()
        assertEquals(expectedStatus, result.status, "${result.message}; rejected by ModuleLink: $rejected")
        assertEquals(expectedStatus == RunStatus.DONE, result.actions.single().done)
    }

    private fun eventually(condition: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "Timed out: ${results.map { it.message }}")
            Thread.sleep(2)
        }
    }

    private inner class Peer(val module: ContractModule) {
        /** From the test and, at the same time, from [mayHangup]: the lines are numbered. */
        @Synchronized
        fun send(type: String, id: Long, body: ByteArray) = module.send(type, id, body)
        fun idle() = send("call", 0, ByteArray(6))
        fun ack(id: Long, code: Byte) = send("ack", id, byteArrayOf(code) + token)
        fun expect(type: String, id: Long): ByteArray = module.expect(type, id)
        fun expectSilence() {
            toModule.timeoutMillis = 100
            assertFailsWith<SocketTimeoutException> { module.next() }
            toModule.timeoutMillis = 2_000
        }

        fun sound(id: Long): ByteArray = module.sound().let {
            assertEquals(id, it.sid)
            it.ulaw
        }
    }

    private companion object {
        const val TAKEN = "Звук переведён на телефон; вызов оставлен на телефоне."
        const val AUDIO = "Звук 0 с. Окно 6. Модуль→Robby 1/1, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. " +
            "Robby→модуль 2/1, пропущено 0, в пути до 1. SIP→Robby 1/1. Robby→SIP 2/1."
    }
}
