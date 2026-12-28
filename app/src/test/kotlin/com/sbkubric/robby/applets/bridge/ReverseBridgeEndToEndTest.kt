package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.BytePipe
import com.sbkubric.robby.applets.module.ChannelLife
import com.sbkubric.robby.applets.module.ContractModule
import com.sbkubric.robby.applets.module.FirmwareFiles
import com.sbkubric.robby.applets.module.ModuleLink
import com.sbkubric.robby.applets.sip.SipAdapter
import com.sbkubric.robby.applets.sip.SipConfig
import com.sbkubric.robby.applets.sip.SipDriver
import com.sbkubric.robby.applets.sip.SipInvite
import com.sbkubric.robby.applets.sip.SipPcm
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.DialRules
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.bridge.ReverseSession.Target
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.bridge.SipEnd
import com.sbkubric.robby.core.engine.Event as TriggerEvent
import com.sbkubric.robby.core.engine.HandleEvent
import com.sbkubric.robby.core.engine.LiveScenarios
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.engine.TestScenario
import com.sbkubric.robby.core.log.ActivityLog
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialWire
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.ScenarioProblem
import com.sbkubric.robby.core.scenario.ScenarioRepository
import com.sbkubric.robby.core.scenario.ScenarioValidator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.SocketTimeoutException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reverse bridge from an INVITE to a line of the log: the SIP adapter, the engine with the phone's own catalog and the
 * scenario that the editor suggests, the call runtime, the reverse session and the module's link, on their own threads.
 * Fixtures: the SIP stack behind [SipDriver], the module ([ContractModule]), the storage and the clock.
 *
 * [ServerBridge] itself needs Android and the native library; [wire] repeats how it connects its adapters.
 */
class ReverseBridgeEndToEndTest {
    private val now = AtomicLong(10_000)
    private val time: Instant = Instant.parse("2026-12-01T10:00:00Z")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = Channel<() -> Unit>(Channel.UNLIMITED)

    private val config = CallSettings(
        enabled = true,
        accounts = listOf(SipAccount("office", "Офис", canCallViaSim = true), SipAccount("desk", "Стол", true), SipAccount("mobile", "Мобильный")),
        dialRules = DialRules(denyExact = listOf(DENIED)),
    )
    private val settings = MutableStateFlow<CallSettings?>(config)
    private val directory = SipDirectory(config.accounts)
    private fun configured() = settings.value === config

    // --- Storage -------------------------------------------------------------------------------------------------------

    private val log = object : ActivityLog {
        private var lastId = 0L
        private val runs = mutableListOf<Run>()
        /** Every write, in order. */
        val writes = CopyOnWriteArrayList<Run>()
        val rows: List<Run> get() = synchronized(this) { runs.toList() }
        override suspend fun add(run: Run): Run = synchronized(this) { run.copy(id = ++lastId).also { runs += it; writes += it } }
        override suspend fun update(run: Run): Unit = synchronized(this) { runs.replaceAll { if (it.id == run.id) run else it }; writes += run }
        override suspend fun pending() = rows.filter { it.status == RunStatus.PENDING }
        override fun observeRecent(): Flow<List<Run>> = emptyFlow()
        override fun observeLastRuns(): Flow<Map<String, Run>> = emptyFlow()
        override suspend fun lastExecuted(scenarioId: String): Run? = null
        override suspend fun prune(olderThan: Instant, keepNewest: Int) = Unit
    }

    private val scenario = ExternalModuleApplet.reverseBridgeDraft().let {
        Scenario("reverse", it.name, enabled = true, trigger = checkNotNull(it.trigger), actions = it.actions)
    }

    private val stored = object : ScenarioRepository {
        val items = ConcurrentHashMap<String, Scenario>()
        override fun observeAll(): Flow<List<Scenario>> = emptyFlow()
        override suspend fun all() = items.values.toList()
        override suspend fun get(id: String) = items[id]
        override suspend fun save(scenario: Scenario) { items[scenario.id] = scenario }
        override suspend fun delete(id: String) { items.remove(id) }
        override suspend fun replaceAll(scenarios: List<Scenario>) { items.clear(); scenarios.forEach { items[it.id] = it } }
    }

    // --- The SIP stack -------------------------------------------------------------------------------------------------

    private val stack = object : SipDriver {
        val inbound = LinkedBlockingQueue<SipDriver.Notice>()
        /** What has left for the callers: a status, or 0 for a BYE. */
        val sent = LinkedBlockingQueue<Pair<String, Int>>()
        val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Runs on the SIP thread right before an answer would leave. */
        @Volatile var beforeAnswer: (token: String, status: Int) -> Unit = { _, _ -> }
        @Volatile var pcm: SipPcm? = null
        /** Runs on the SIP thread before each look for news. */
        @Volatile var beforePoll: () -> Unit = {}
        /** Of a connection that is the registration's no more; the stack itself still has them. */
        val unbound: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private var invites = 0

        override fun start(config: SipConfig) { inbound += SipDriver.Notice.Registration(true) }
        override fun poll(): List<SipDriver.Notice> {
            beforePoll()
            return listOfNotNull(inbound.poll(5, TimeUnit.MILLISECONDS))
        }
        override fun invite(token: String, recipient: String) = error("The reverse bridge rings nobody")
        override fun answer(token: String, status: Int): Boolean {
            beforeAnswer(token, status)
            if (token in dead) return false
            sent += token to status
            if (status == 200) {
                inbound += SipDriver.Notice.Confirmed(token)
                inbound += SipDriver.Notice.Media(token, true)
            }
            if (status >= 300) end(token, status)
            return true
        }
        override fun hangup(token: String) {
            if (token in dead) return
            sent += token to 0
            end(token, 200)
        }
        override fun attach(token: String, pcm: SipPcm) {
            this.pcm = pcm
            inbound += SipDriver.Notice.Attached(token, pcm, true)
        }
        override fun detach(token: String, pcm: SipPcm) = Unit
        override fun canCarrySound(token: String) = token !in dead
        override fun isAlive(token: String) = token !in dead && token !in unbound
        override fun close() = Unit

        fun end(token: String, status: Int) {
            dead += token
            inbound += SipDriver.Notice.Ended(token, status)
        }
        /** The TLS connection of the registration is another one now. */
        fun unbind(token: String) {
            unbound += token
            inbound += SipDriver.Notice.Unbound(token)
        }
        fun ring(from: String = "office", asked: String = "8" + NUMBER.drop(2)): String {
            val message = "INVITE sip:robby@$DOMAIN SIP/2.0\r\nFrom: \"Someone\" <sip:$from@$DOMAIN>;tag=1\r\n" +
                "To: <sip:robby@$DOMAIN>\r\nX-Robby-Number: $asked\r\nCSeq: 20 INVITE\r\n\r\n"
            val token = "rx:${++invites}"
            inbound += SipDriver.Notice.Incoming(token, SipInvite.read(message, DOMAIN), onRegistration = true)
            return token
        }
        fun expect(token: String, status: Int) = assertEquals(token to status, sent.poll(3, TimeUnit.SECONDS), "log: ${log.rows.map { it.message }}")
        fun silence() = assertNull(sent.poll(100, TimeUnit.MILLISECONDS))
    }

    // --- As ServerBridge connects them -----------------------------------------------------------------------------------

    private val updates = FirmwareUpdate({ table }, {}).apply { serving(true) }
    @Volatile private var link: ModuleLink? = null
    private fun link(channel: Long) = link.takeIf { channel == CHANNEL }
    /** Runs on the writer of the module's channel when it asks whether the number may leave. */
    @Volatile private var beforeDial: () -> Unit = {}
    /** The answers that the SIP adapter has taken into its queue. */
    private val taken = CopyOnWriteArrayList<Int>()
    /** Runs after the line of the module's channel has been taken, before the scenario's start returns. */
    @Volatile private var afterBind: () -> Unit = {}
    /** Runs on the SIP thread when the adapter asks whether the settings are in force. */
    @Volatile private var atSipCheck: () -> Unit = {}
    private val sipThread = "robby-pjsua2"

    private val wire = object : SipAdapter.Listener {
        val registered = CountDownLatch(1)
        override fun onRegistrationChanged(registered: Boolean) { if (registered) this.registered.countDown() }
        override fun onEvent(event: Event) = Unit
        override fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean) {
            assertTrue(DialWire.outgoing(callId))
            events.trySend { reverse.session.sipMedia(callId, dialog, ready) }
        }
        override fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean) {
            events.trySend { reverse.session.sipStarted(callId, dialog, started) }
        }
        override fun audioCounters(callId: Long): BridgeAudioCounters? = null
        override fun onIncoming(offer: LiveSip) = reverse.onIncoming(offer)
        override fun onIncomingEnded(dialog: SipDialog, reason: SipEnd, atMs: Long) = reverse.onEnded(dialog, reason, atMs)
        override fun onIncomingReply(dialog: SipDialog, status: Int, sent: Boolean, atMs: Long) = reverse.onReply(dialog, status, sent, atMs)
    }

    private val sip: SipAdapter = SipAdapter(
        SipConfig(File("/unused/test.pem"), "not-a-credential"), wire, directory, config.dialRules,
        configured = {
            if (Thread.currentThread().name == sipThread) atSipCheck()
            configured()
        },
        record = log::add, elapsedMs = now::get, now = { time },
    ) { stack }

    private val reverse: ServerBridgeReverse = ServerBridgeReverse(
        scope, events,
        object : ReverseModule {
            override val ready get() = link?.isReady == true
            override fun quiet() = link?.quiet() == true
            override fun bind() = link?.bindOutgoing()?.let { Target(CHANNEL, it) }.also { afterBind() }
            override fun release(target: Target) { link(target.channel)?.release(target.sid) }
            override fun dispatch(channel: Long, effect: Effect) = link(channel)?.dispatch(effect) == true
            override fun holdsBack(channel: Long, deadline: Long) = link(channel)?.holdsBack(deadline) == true
        },
        object : ReverseSip {
            override fun reply(dialog: SipDialog, sid: Long?, status: Int) =
                sip.replyIncoming(dialog, sid, status).also { if (it) taken += status }
            override fun close(dialog: SipDialog) { sip.closeIncoming(dialog) }
            override fun isLive(dialog: SipDialog) = sip.isIncomingLive(dialog)
            override fun dispatch(effect: Effect) = sip.dispatch(effect)
        },
        updates, ReverseRights(directory::canCallViaSim, config.dialRules::normalize, config.dialRules::allows),
        ::configured, { true }, now::get, handle = { handleEvent(it) }, add = log::add, complete = { run -> scope.launch { log.update(run) } },
        maxWaitMillis = 2,
    )

    private val served = CountDownLatch(1)
    private val runtime = CallRuntime(scope, settings, MutableStateFlow(CallStatus())) { _, _ ->
        object : RunningBridge {
            override fun tryStart(event: TriggerEvent, run: Run): LiveStart =
                event.liveSip?.let { reverse.session.tryStart(it, run) } ?: LiveStart.Rejected("Нет входящего звонка.")
            override fun cancel(scenarioId: String?) = reverse.session.cancel(scenarioId)
            override fun serve() = served.countDown()
            override suspend fun close() = reverse.session.cancel()
        }
    }

    private val scenarios: ScenarioRepository = LiveScenarios(stored) { id -> runtime.cancel(id) }
    private val clock = Clock.fixed(time, ZoneOffset.UTC)
    private val handleEvent = HandleEvent(scenarios, ServerBridge.catalog, log, { "Pixel" }, { null }, { CallState.IDLE }, clock, runtime)

    // --- The module ------------------------------------------------------------------------------------------------------

    private inner class Module {
        private val toModule = BytePipe().apply { timeoutMillis = 3_000 }
        private val toPhone = BytePipe()
        val wire = ContractModule(toModule.input, toPhone.output)
        private val life: ChannelLife = ChannelLife { own.transportClosed() }
        private val own: ModuleLink = ModuleLink(
            toPhone.input, toModule.output, life::closeTransport, clock = now::get, onReady = { if (!it) reverse.onLost(CHANNEL) },
            onEvent = { reverse.onEvent(CHANNEL, it) },
            window = 9, maxWaitMillis = 5,
            onMediaReady = { sid, ready -> reverse.onMediaReady(Target(CHANNEL, sid), ready) },
            onAudioStarted = { sid, started -> reverse.onAudioStarted(Target(CHANNEL, sid), started) },
            onPcm = { sid, slot, pcm -> reverse.session.audioDialog(Target(CHANNEL, sid))?.let { sip.offerPcm(sid, it, slot, pcm) } },
            pollPcm = { sid -> reverse.session.audioDialog(Target(CHANNEL, sid))?.let { sip.pollPcm(sid, it) } },
            firmware = updates.open("module", true, now.get()) { own.updateExpired() },
            phoneCalm = { true }, mayUpdate = { false }, mayDial = { sid ->
                beforeDial()
                reverse.session.mayDial(Target(CHANNEL, sid))
            },
        )
        private val worker = thread(isDaemon = true) {
            life.open({ toModule.close(); toPhone.close() }, probe = {}, connect = {})
            own.serve()
        }

        init {
            wire.shake(flags = 0x89)
            wire.send("hfp", 0, byteArrayOf(1))
            call(0)
            wire.expect("fw_query", 0)
            link = own
            wire.send("fw_info", 0, FirmwareFiles("0.2.0-rc1").info)
            eventually { updates.dialling() == FirmwareUpdate.Dialling.READY && own.isReady && own.quiet() }
        }

        /** 0: idle, 1: ringing, 2: active, 3: waiting, 4: outgoing. */
        fun call(state: Int, sco: Int = 0) = wire.send("call", 0, byteArrayOf(state.toByte(), 0, 0, 0, 0, sco.toByte()))
        fun state(phase: Int, code: Int = 0, token: ByteArray = TOKEN, sid: Long = SID) =
            wire.send("dial_state", sid, byteArrayOf(phase.toByte(), code.toByte()) + token)
        fun ack(command: Int) = wire.send("ack", SID, byteArrayOf(command.toByte()) + TOKEN)
        fun expectDial(number: String = NUMBER, sid: Long = SID) = assertContentEquals(number.toByteArray(), wire.expect("dial", sid))
        fun silence() {
            toModule.timeoutMillis = 100
            assertFailsWith<SocketTimeoutException> { wire.control() }
            toModule.timeoutMillis = 3_000
        }
        fun stop() {
            own.close()
            worker.join(2_000)
        }
    }

    private val module: Module

    init {
        stored.items[scenario.id] = scenario
        scope.launch { for (event in events) event() }
        runtime.start()
        assertTrue(served.await(3, TimeUnit.SECONDS))
        assertTrue(sip.start())
        assertTrue(wire.registered.await(3, TimeUnit.SECONDS))
        module = Module()
    }

    @AfterTest
    fun stop() {
        module.stop()
        sip.close()
        sip.termination.toCompletableFuture().handle { _, _ -> }.get(3, TimeUnit.SECONDS)
        scope.cancel()
    }

    private fun eventually(condition: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "Timed out; log: ${log.rows.map { it.message }}, SIP: ${stack.sent}")
            Thread.sleep(2)
        }
    }

    private fun lines() = log.rows.map { Triple(it.scenarioId, it.status, it.message) }

    /** The whole log is this one line, and it stays so. */
    private fun assertOnlyLine(scenarioId: String, status: RunStatus, text: String, caller: String = "office", number: String = NUMBER) {
        val expected = listOf(Triple(scenarioId, status, "Обратный мост: $caller → $number; $text"))
        eventually { lines() == expected }
        Thread.sleep(50)
        assertEquals(expected, lines())
    }

    private fun dialled(): String = stack.ring().also {
        stack.expect(it, 180)
        module.expectDial()
        module.state(1, token = ByteArray(4))
    }

    /** The reader and the worker of the link and the queue of the bridge have had time to apply what has been sent. */
    private fun settle() = Thread.sleep(60)

    // --- The cases -------------------------------------------------------------------------------------------------------

    @Test
    fun `a - from the INVITE through the number, the answer and the sound to the end of the GSM call and one line of the log`() {
        val call = talking()
        module.call(0)
        module.state(5)
        stack.expect(call, 0)
        assertOnlyLine("reverse", RunStatus.DONE, "1 с. Звонок завершён.")
        assertTrue(log.rows.single().actions.single().done)
        assertEquals(2, log.writes.size, "The guard and the outcome")
        module.silence()

        // The line is free, and the next call has the next number of the channel.
        eventually { link?.quiet() == true }
        val next = stack.ring("desk")
        stack.expect(next, 180)
        module.expectDial(sid = SID + 1)
    }

    /** A second of conversation, heard both ways. */
    private fun talking(): String {
        val call = stack.ring()
        stack.expect(call, 180)
        module.expectDial()
        assertEquals(listOf("reverse" to RunStatus.FAILED), log.rows.map { it.scenarioId to it.status }, "The engine's guard")
        module.state(1, token = ByteArray(4))
        module.call(4)
        module.state(2)
        stack.silence() // No 200 for a call that has not been answered.
        module.state(4)
        stack.expect(call, 200)
        module.call(2, sco = 1)
        assertContentEquals(byteArrayOf(1, 1), module.wire.expect("audio_start", SID))
        module.ack(7)
        eventually { reverse.session.audioDialog(Target(CHANNEL, SID)) == SipDialog("office", call) }

        val pcm = checkNotNull(stack.pcm)
        val heard = ByteArray(SipPcm.FRAME_BYTES)
        var slot = 0L
        eventually {
            if (slot < 4) module.wire.sendSound(SID, slot++, ByteArray(160) { 0x10 })
            pcm.readForSip(heard)
            heard.any { it != 0.toByte() }
        }
        assertContentEquals(ContractModule.pcm(ByteArray(160) { 0x10 }), heard)
        var said = module.wire.sound() // Silence so far.
        val silent = said.ulaw
        repeat(5) {
            if (said.ulaw.contentEquals(silent)) {
                assertTrue(pcm.offerFromSip(ByteArray(SipPcm.FRAME_BYTES) { 0x11 }))
                now.addAndGet(20)
                said = module.wire.sound()
                module.wire.sendAck()
            }
        }
        assertEquals(SID, said.sid)
        assertFalse(said.ulaw.contentEquals(silent), "The caller's sound has not reached the module")

        now.addAndGet(1_000)
        return call
    }

    @Test
    fun `a - BYE hangs the GSM call up and is a normal end in the log`() {
        stack.end(talking(), 200)
        assertContentEquals(byteArrayOf(), module.wire.expect("audio_stop", SID))
        assertContentEquals(TOKEN, module.wire.expect("hangup", SID))
        module.ack(8)
        module.ack(6)
        module.call(0)
        module.state(5)
        module.silence()
        stack.silence()
        assertOnlyLine("reverse", RunStatus.DONE, "1 с. Звонок завершён.")
    }

    @Test
    fun `b - an account without the right gets 403 and a line`() {
        stack.expect(stack.ring("mobile"), 403)
        assertOnlyLine("reverse-bridge", RunStatus.FAILED, "0 с. Учётке запрещено звонить через телефон-сервер.", "mobile")
        module.silence()
    }

    @Test
    fun `c - a number that the rules deny gets 403 and a line`() {
        stack.expect(stack.ring(asked = DENIED), 403)
        assertOnlyLine("reverse-bridge", RunStatus.FAILED, "0 с. Номер не разрешён.", number = DENIED)
        module.silence()
    }

    @Test
    fun `d - anonymous gets 403 and a line without a name`() {
        stack.expect(stack.ring("anonymous"), 403)
        assertOnlyLine("reverse-bridge", RunStatus.FAILED, "0 с. Личность звонящего не подтверждена.", "не установлен")
        module.silence()
    }

    @Test
    fun `e - without a scenario that is switched on it is 404`() {
        stored.items[scenario.id] = scenario.copy(enabled = false)
        stack.expect(stack.ring(), 404)
        assertOnlyLine("reverse-bridge", RunStatus.SKIPPED, "0 с. Нет подходящего сценария для звонка с SIM.")
        module.silence()
        eventually { updates.reserveReverse(-1_000) == FirmwareUpdate.Line.GRANTED }
    }

    @Test
    fun `f - CANCEL before the answer sends one command for the end and no final answer of ours`() {
        for (owned in listOf(false, true)) {
            val sid = if (owned) SID + 1 else SID
            val call = stack.ring()
            stack.expect(call, 180)
            module.expectDial(sid = sid)
            module.state(1, token = ByteArray(4), sid = sid)
            if (owned) module.state(2, sid = sid)
            settle()
            stack.end(call, 487)
            if (owned) assertContentEquals(TOKEN, module.wire.expect("hangup", sid)) else assertContentEquals(byteArrayOf(), module.wire.expect("dial_cancel", sid))
            module.silence()
            module.state(5, 1, if (owned) TOKEN else ByteArray(4), sid)
            eventually { log.rows.last().status == RunStatus.CANCELLED }
            stack.silence()
            assertEquals(if (owned) 2 else 1, log.rows.size)
            assertEquals("Обратный мост: office → $NUMBER; 0 с. Звонящий отменил вызов.", log.rows.last().message)
            eventually { link?.quiet() == true }
        }
    }

    @Test
    fun `g - a module that finds the line busy makes it 486`() {
        val call = stack.ring()
        stack.expect(call, 180)
        module.expectDial()
        module.state(0x7f, 1, ByteArray(4))
        stack.expect(call, 486)
        assertOnlyLine("reverse", RunStatus.FAILED, "0 с. Линия занята.")
        module.silence()
        stack.silence()
    }

    @Test
    fun `h - a second INVITE gets 486 and the first call goes on`() {
        val first = dialled()
        module.state(2)
        val second = stack.ring("desk")
        stack.expect(second, 486)
        eventually { log.rows.size == 2 }
        assertEquals(Triple("reverse-bridge", RunStatus.FAILED, "Обратный мост: desk → $NUMBER; 0 с. Линия занята."), lines().last())
        module.silence()
        assertTrue(sip.isIncomingLive(SipDialog("office", first)))
        module.state(4)
        stack.expect(first, 200)
        assertEquals("Выполнение действия прервано.", log.rows.first().message, "Not over yet")
    }

    @Test
    fun `i - the editor's test never dials`() = runBlocking {
        val test = TestScenario(ScenarioValidator(ServerBridge.catalog), ServerBridge.catalog, log, { "Pixel" }, clock)
        assertEquals(TestScenario.Result.Invalid(listOf(ScenarioProblem.LiveActionNotTestable)), test(ExternalModuleApplet.reverseBridgeDraft()))
        assertEquals(emptyList(), log.rows)
        // Nor does an event without a call behind it, whatever has made it up.
        val run = handleEvent(TriggerEvent("sip.incoming", mapOf("sip.caller" to "office", "sip.number" to NUMBER), time)).single()
        assertEquals(RunStatus.FAILED to "Нет входящего звонка.", run.status to run.message)
        module.silence()
        stack.silence()
    }

    @Test
    fun `k - a 200 that still waits for the SIP thread when the call is closed never leaves, and GSM is ended`() {
        val call = dialled()
        module.state(2)
        settle()
        val held = CountDownLatch(1)
        val go = CountDownLatch(1)
        stack.beforePoll = {
            held.countDown()
            go.await(3, TimeUnit.SECONDS)
        }
        assertTrue(held.await(3, TimeUnit.SECONDS))
        module.state(4)
        eventually { 200 in taken }
        runBlocking { scenarios.save(scenario.copy(name = "Другое имя")) }
        assertContentEquals(TOKEN, module.wire.expect("hangup", SID))
        assertFalse(sip.isIncomingLive(SipDialog("office", call)))
        stack.beforePoll = {}
        go.countDown()
        stack.expect(call, 480) // The only final answer.
        stack.silence()
        module.ack(6)
        module.state(5)
        assertOnlyLine("reverse", RunStatus.CANCELLED, "0 с. Обратный мост отменён настройкой или сценарием.")
        module.silence()
    }

    @Test
    fun `l - the registration's connection lost before the number leaves keeps it here`() {
        beforeDial = {
            stack.inbound += SipDriver.Notice.Registration(false)
            eventually { !sip.isIncomingLive(SipDialog("office", "rx:1")) }
        }
        val call = stack.ring()
        stack.expect(call, 180)
        stack.expect(call, 480)
        assertOnlyLine("reverse", RunStatus.FAILED, "0 с. Управление вызовом потеряно.")
        module.silence()
        stack.silence()
        eventually { link?.quiet() == true }
    }

    @Test
    fun `l - the registration's connection lost after the number has left costs one command for the end`() {
        for (owned in listOf(false, true)) {
            val sid = if (owned) SID + 1 else SID
            val call = stack.ring()
            stack.expect(call, 180)
            module.expectDial(sid = sid)
            module.state(1, token = ByteArray(4), sid = sid)
            if (owned) module.state(2, sid = sid)
            settle()
            if (owned) stack.unbind(call) else stack.inbound += SipDriver.Notice.Registration(false)
            if (owned) assertContentEquals(TOKEN, module.wire.expect("hangup", sid)) else assertContentEquals(byteArrayOf(), module.wire.expect("dial_cancel", sid))
            stack.expect(call, 480)
            module.state(5, 1, if (owned) TOKEN else ByteArray(4), sid)
            eventually { log.rows.last().message == "Обратный мост: office → $NUMBER; 0 с. Управление вызовом потеряно." }
            assertEquals(if (owned) 2 else 1, log.rows.size)
            module.silence()
            stack.silence()
            eventually { link?.quiet() == true }
        }
    }

    // --- More of the joint -----------------------------------------------------------------------------------------------

    @Test
    fun `a number that the scenario itself makes up is judged as well, and the engine alone writes the refusal`() {
        stored.items[scenario.id] = scenario.copy(actions = listOf(Action("module.dial", mapOf("number" to DENIED))))
        stack.expect(stack.ring(), 403)
        assertOnlyLine("reverse", RunStatus.FAILED, "0 с. Номер не разрешён.")
        assertEquals(2, log.writes.size)
        module.silence()
    }

    @Test
    fun `the number that is dialled is the scenario's, and so is the one in the log`() {
        stored.items[scenario.id] = scenario.copy(actions = listOf(Action("module.dial", mapOf("number" to "8 (800) 000-00-00"))))
        val call = stack.ring()
        stack.expect(call, 180)
        module.expectDial("+7800" + "0000000")
        module.state(0x7f, 5, ByteArray(4))
        stack.expect(call, 480)
        assertOnlyLine("reverse", RunStatus.FAILED, "0 с. Абонент временно недоступен.", number = "+7800" + "0000000")
    }

    @Test
    fun `a scenario that is changed during the call ends it`() {
        val call = dialled()
        settle()
        runBlocking { scenarios.save(scenario.copy(name = "Другое имя")) }
        stack.expect(call, 480)
        module.wire.expect("dial_cancel", SID)
        module.state(5, 1, ByteArray(4))
        assertOnlyLine("reverse", RunStatus.CANCELLED, "0 с. Обратный мост отменён настройкой или сценарием.")
    }

    // --- Where the halves differ: see the contract, C and E ----------------------------------------------------------------

    /** Android tells `call=1` before `callsetup=0`, and the firmware reports what is between them as state 3: ReverseLoopback.kt, dial-answer. */
    @Test
    fun `the answer of the GSM call as the firmware reports it is not a second call`() {
        val call = stack.ring()
        stack.expect(call, 180)
        module.expectDial()
        module.state(1, token = ByteArray(4))
        module.call(4)
        module.state(2)
        module.call(3)
        module.call(2)
        module.state(4)
        stack.expect(call, 200)
    }

    @Test
    fun `CANCEL that overtakes our 200 is the caller's, not a failure of SIP`() {
        val call = dialled()
        module.state(2)
        settle()
        stack.beforeAnswer = { token, status -> if (status == 200) stack.end(token, 487) }
        module.state(4)
        module.wire.expect("hangup", SID)
        module.state(5)
        stack.silence()
        assertFalse(sip.isIncomingLive(SipDialog("office", call)))
        assertOnlyLine("reverse", RunStatus.CANCELLED, "0 с. Звонящий отменил вызов.")
    }

    @Test
    fun `CANCEL that overtakes our 180 is the caller's, not a failure of SIP`() {
        stack.beforeAnswer = { token, status -> if (status == 180) stack.end(token, 487) }
        stack.ring()
        assertOnlyLine("reverse", RunStatus.CANCELLED, "0 с. Звонящий отменил вызов.")
        module.silence()
    }

    @Test
    fun `an INVITE whose time runs out while the line is being taken is still answered`() {
        afterBind = { now.addAndGet(2_000) }
        val call = stack.ring()
        assertOnlyLine("reverse", RunStatus.SKIPPED, "0 с. Нет подходящего сценария для звонка с SIM.")
        module.silence()
        stack.expect(call, 404)
    }

    @Test
    fun `settings that are withdrawn right before 180 cancel the call`() {
        var checks = 0
        atSipCheck = { if (++checks == 2) settings.value = config.copy(timeoutSeconds = config.timeoutSeconds + 1) }
        val call = stack.ring()
        stack.expect(call, 480)
        assertOnlyLine("reverse", RunStatus.CANCELLED, "0 с. Обратный мост отменён настройкой или сценарием.")
        module.silence()
    }

    private companion object {
        const val DOMAIN = "sip.example.test"
        const val CHANNEL = 5L
        const val SID = 0x4000000000000001
        val TOKEN = byteArrayOf(0, 0, 0, 7)
        // Fixtures that nobody owns.
        const val NUMBER = "+7300" + "0000000"
        const val DENIED = "+7900" + "0000000"
        /** The table that the app is built with. */
        val table = checkNotNull(ModuleCompatibility.parse(File("../config/module-compatibility.json").readBytes()))
    }
}
