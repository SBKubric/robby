package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.BytePipe
import com.sbkubric.robby.applets.module.ChannelLife
import com.sbkubric.robby.applets.module.ContractModule
import com.sbkubric.robby.applets.module.FirmwareFiles
import com.sbkubric.robby.applets.module.ModuleCalls
import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.applets.module.ModuleLink
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.bridge.ReverseSession.Target
import com.sbkubric.robby.core.bridge.SipEnd
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialState
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.time.Instant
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A call from the phone over the link's real threads and the bridge's queue, against a module written from the contract. */
class ServerBridgeReverseTest {
    private val now = AtomicLong(10_000)
    private val table = """{"schema":1,"features":[{"id":"incoming_bridge","nameRu":"Мост","minFirmware":"0.0.0"},
        {"id":"firmware_update","nameRu":"Обновление","minFirmware":"0.2.0-rc1"},{"id":"reverse_bridge","nameRu":"Обратный мост","minFirmware":"0.2.0-rc1"}]}"""
    private val compatibility = ModuleCompatibility.parse(table.toByteArray())
    private val old = FirmwareFiles("0.2.0-rc1")
    private val updates = FirmwareUpdate({ compatibility }, {}, wakeAt = ::tickAt).apply { serving(true) }
    /** The process's: it outlives the bridge and its [scope]. */
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private fun tickAt(time: Long) {
        process.launch {
            while (now.get() < time) delay(2)
            updates.tick(now.get())
        }
    }
    private val rows = CopyOnWriteArrayList<Run>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = Channel<() -> Unit>(Channel.UNLIMITED)
    @Volatile private var calm = true
    @Volatile private var atBind: () -> Unit = {}
    /** Runs on the writer, which asks for the phone's state right before the number leaves. */
    @Volatile private var atLastCheck: () -> Unit = {}
    @Volatile private var configured = true
    @Volatile private var link: ModuleLink? = null
    private val token = byteArrayOf(0, 0, 0, 7)
    private val rigs = CopyOnWriteArrayList<Rig>()
    private fun channel(number: Long) = rigs.firstOrNull { it.channel == number }?.own
    /** Of the last channel. */
    private val call get() = Target(rigs.size.toLong(), SID)
    private val hung = CountDownLatch(1)

    private val sip = object : ReverseSip {
        val said = LinkedBlockingQueue<String>()
        private val lines = ConcurrentHashMap<SipDialog, Long>()
        @Volatile var live = true
        /** SIP reports at once that a reply has been sent. */
        @Volatile var prompt = true
        override fun reply(dialog: SipDialog, sid: Long?, status: Int): Boolean {
            // As in SipAdapter: a refusal names the line that 180 has given to the call, or none.
            if (status >= 300 && sid != lines[dialog]) return false
            if (status == 180) lines[dialog] = checkNotNull(sid)
            said += "$status"
            if (prompt) reverse.onReply(dialog, status, true, now.get())
            return true
        }
        override fun close(dialog: SipDialog) { said += "bye" }
        override fun isLive(dialog: SipDialog) = live
        override fun dispatch(effect: Effect): Boolean {
            said += checkNotNull(effect::class.simpleName)
            return true
        }
        fun expect(what: String) = assertEquals(what, said.poll(2, TimeUnit.SECONDS))
    }

    private val reverse: ServerBridgeReverse = ServerBridgeReverse(
        scope, events,
        object : ReverseModule {
            override val ready get() = link?.isReady == true
            override fun quiet() = link?.quiet() == true
            override fun bind() = link?.bindOutgoing()?.let { Target(rigs.size.toLong(), it) }.also { atBind() }
            override fun release(target: Target) { channel(target.channel)?.release(target.sid) }
            override fun dispatch(channel: Long, effect: Effect) = channel(channel)?.dispatch(effect) == true
            override fun holdsBack(channel: Long, deadline: Long) = channel(channel)?.holdsBack(deadline) == true
        },
        sip, updates, ReverseRights({ it == "anna" }, { it }, { true }), { configured },
        { if (Thread.currentThread().name == "Robby module writer") atLastCheck(); calm }, now::get,
        handle = { event ->
            val offer = assertNotNull(event.liveSip)
            assertEquals(listOf("sip.incoming", offer.caller, offer.number), listOf(event.triggerId, event.values["sip.caller"], event.values["sip.number"]))
            val run = Run(
                "reverse", "Звонок с SIM", Instant.EPOCH, RunStatus.FAILED, "guard", id = ids.incrementAndGet(),
                actions = listOf(RunAction("module.dial", mapOf("number" to offer.number))),
            )
            assertEquals(LiveStart.Accepted, reverseStart(offer, run))
            listOf(run)
        },
        add = { run -> rows += run; run }, complete = { rows += it }, maxWaitMillis = 2,
    )
    private val ids = AtomicLong(100)
    private fun reverseStart(offer: LiveSip, run: Run) = reverse.session.tryStart(offer, run)

    init {
        scope.launch { for (event in events) event() }
    }

    /** Wired as in [com.sbkubric.robby.applets.module.ModuleAdapter]. */
    private inner class Rig(maxWait: Long = 5) {
        val channel = rigs.size + 1L
        private val target = Target(channel, SID)
        val toModule = BytePipe().apply { timeoutMillis = 2_000 }
        val toPhone = BytePipe()
        val module = ContractModule(toModule.input, toPhone.output)
        val closures = LinkedBlockingQueue<ModuleClosure>()
        val heard = LinkedBlockingQueue<Long>()
        @Volatile var noted: CountDownLatch? = null
        val goOn = CountDownLatch(1)
        /** The reader stops right after it has noted when a record came. */
        private fun clock(): Long = now.get().also {
            val stop = noted
            if (stop != null && Thread.currentThread().name == "Robby module reader") {
                stop.countDown()
                goOn.await()
            }
            if (holdWriter && Thread.currentThread().name == "Robby module writer") {
                writerHeld.countDown()
                writerGo.await()
            }
            if (holdWorker && Thread.currentThread() === worker) {
                workerHeld.countDown()
                goOn.await()
            }
        }
        /** The worker stops at its next look at the clock, and the writer right after its next record has left. */
        @Volatile var holdWorker = false
        val workerHeld = CountDownLatch(1)
        @Volatile var holdWriter = false
        val writerHeld = CountDownLatch(1)
        val writerGo = CountDownLatch(1)
        /** The worker stops with the answer in its hand, on its way from the channel to the bridge. */
        @Volatile var holdAnswer = false
        val answerHeld = CountDownLatch(1)
        fun holdWorker() {
            holdWorker = true
            assertTrue(workerHeld.await(2, TimeUnit.SECONDS))
        }
        /** The worker, which has been waiting for a signal, stops with it in its hand: before it looks whether the channel is over. */
        @Volatile var holdTaken = false
        val takenHeld = CountDownLatch(1)
        /** The reader has taken everything that the module has sent. */
        fun taken() {
            eventually { toPhone.empty }
            Thread.sleep(50)
        }
        val life: ChannelLife = ChannelLife { own.transportClosed() }
        val own: ModuleLink = ModuleLink(
            toPhone.input, toModule.output, life::closeTransport, clock = ::clock,
            onReady = { ready -> if (!ready) reverse.onLost(channel) },
            onEvent = { event ->
                if (holdAnswer && event is Event.DialProgress && event.state.phase == DialState.Phase.ANSWERED) {
                    answerHeld.countDown()
                    goOn.await()
                }
                reverse.onEvent(channel, event)
            }, onClosed = { closures.add(it) }, window = 9, maxWaitMillis = maxWait,
            trusted = {
                if (holdTaken && Thread.currentThread() === worker) {
                    takenHeld.countDown()
                    goOn.await()
                }
                !life.stopped
            },
            onMediaReady = { sid, ready -> reverse.onMediaReady(Target(channel, sid), ready) },
            onAudioStarted = { sid, started -> reverse.onAudioStarted(Target(channel, sid), started) },
            onPcm = { sid, slot, _ -> if (reverse.session.audioDialog(Target(channel, sid)) != null) heard += slot },
            pollPcm = { sid -> if (reverse.session.audioDialog(Target(channel, sid)) != null) ByteArray(320) { 1 } else null },
            firmware = updates.open("module", true, now.get()) { own.updateExpired() },
            phoneCalm = { calm }, mayUpdate = { configured }, mayDial = { reverse.session.mayDial(Target(channel, it)) },
        )
        private val worker: Thread = thread(isDaemon = true) {
            life.open({ toModule.close(); toPhone.close() }, probe = {}, connect = {})
            own.serve()
        }

        init {
            rigs += this
            module.shake(flags = 0x89)
            module.send("hfp", 0, byteArrayOf(1))
            call(0)
            module.expect("fw_query", 0)
            link = own
        }

        fun name() = apply {
            module.send("fw_info", 0, old.info)
            eventually { updates.dialling() == FirmwareUpdate.Dialling.READY && own.isReady && own.quiet() }
        }
        fun call(state: Int, sco: Int = 0, token: ByteArray = ByteArray(4)) = module.send("call", 0, byteArrayOf(state.toByte()) + token + sco.toByte())
        fun state(phase: Int, code: Int = 0, token: ByteArray = this@ServerBridgeReverseTest.token, sid: Long = SID) =
            module.send("dial_state", sid, byteArrayOf(phase.toByte(), code.toByte()) + token)
        fun started(sid: Long = SID) = state(1, token = ByteArray(4), sid = sid)
        fun end(code: Int, token: ByteArray = this@ServerBridgeReverseTest.token, sid: Long = SID) = state(5, code, token, sid)
        /** No command. Sound and its confirmations are kept aside. */
        fun silence() {
            toModule.timeoutMillis = 100
            assertFailsWith<SocketTimeoutException> { module.control() }
            toModule.timeoutMillis = 2_000
        }
        /** The writer has a confirmation of someone's sound in work, so everything else has to wait. */
        fun occupy() {
            toModule.held = true
            module.sendSound(99, 0, ByteArray(160))
            while (!toPhone.empty) Thread.sleep(2)
            Thread.sleep(30)
            now.addAndGet(100)
            toModule.awaitWork()
        }
        fun stop() {
            goOn.countDown()
            writerGo.countDown()
            toModule.held = false
            own.close()
            worker.join(2_000)
        }
    }

    private fun eventually(condition: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "Timed out; rows: ${rows.map { it.message }}, SIP: ${sip.said}")
            Thread.sleep(2)
        }
    }

    private fun offer(id: String = "rx:1") = LiveSip(SipDialog("anna", id), now.get(), "anna", NUMBER).also(reverse::onIncoming)
    private fun row(): Pair<RunStatus, String> {
        eventually { rows.isNotEmpty() }
        return rows.removeAt(0).let { it.status to it.message.orEmpty().removePrefix("Обратный мост: anna → $NUMBER; ") }
    }

    private fun dialled(rig: Rig, id: String = "rx:1", sid: Long = SID): LiveSip = offer(id).also {
        sip.expect("180")
        assertContentEquals(NUMBER.toByteArray(), rig.module.expect("dial", sid))
        rig.started(sid)
    }

    private fun bridged(rig: Rig): LiveSip = dialled(rig).also { offer ->
        rig.call(4)
        rig.state(2)
        rig.state(4)
        sip.expect("200")
        rig.silence()
        rig.call(2, sco = 1)
        events.trySend { reverse.session.sipMedia(SID, offer.dialog, true) }
        sip.expect("StartAudio")
        assertContentEquals(byteArrayOf(1, 1), rig.module.expect("audio_start", SID))
        rig.module.send("ack", SID, byteArrayOf(7) + token)
        events.trySend { reverse.session.sipStarted(SID, offer.dialog, true) }
        eventually { reverse.session.audioDialog(call) == offer.dialog }
    }

    @AfterTest
    fun stop() {
        hung.countDown()
        rigs.forEach { it.stop() }
        scope.cancel()
        process.cancel()
    }

    @Test
    fun `a call is dialled, heard both ways and put down, and the next one has the next number`() {
        val rig = Rig().name()
        val offer = bridged(rig)
        assertEquals(SID, rig.module.sound().sid)
        rig.module.sendSound(SID, 5, ByteArray(160))
        assertEquals(5, rig.heard.poll(2, TimeUnit.SECONDS))
        now.addAndGet(1_000)
        reverse.onEnded(offer.dialog, SipEnd.REMOTE_BYE, now.get())
        assertContentEquals(byteArrayOf(), rig.module.expect("audio_stop", SID))
        assertContentEquals(token, rig.module.expect("hangup", SID))
        assertEquals(emptyList(), rows)
        rig.module.send("ack", SID, byteArrayOf(8) + token)
        rig.module.send("ack", SID, byteArrayOf(6) + token)
        rig.call(0)
        rig.end(0)
        assertEquals(RunStatus.DONE to "1 с. Звонок завершён.", row())
        sip.said.clear()
        eventually { link?.quiet() == true }
        dialled(rig, "rx:2", SID + 1)
    }

    @Test
    fun `an unknown token is cancelled and a known one is hung up, once`() {
        val rig = Rig().name()
        val first = dialled(rig)
        reverse.onEnded(first.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        assertContentEquals(byteArrayOf(), rig.module.expect("dial_cancel", SID))
        rig.state(2) // It has crossed the command.
        reverse.session.cancel()
        rig.silence()
        rig.end(1)
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", row())
        eventually { link?.quiet() == true }
        val second = dialled(rig, "rx:2", SID + 1)
        rig.state(2, sid = SID + 1, token = byteArrayOf(0, 0, 0, 9))
        Thread.sleep(50)
        reverse.onEnded(second.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        assertContentEquals(byteArrayOf(0, 0, 0, 9), rig.module.expect("hangup", SID + 1))
        rig.end(8, token = byteArrayOf(0, 0, 0, 9), sid = SID + 1)
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов. Отбой GSM не подтверждён.", row())
    }

    @Test
    fun `CANCEL while the number waits for the writer leaves no trace on the channel`() {
        val rig = Rig().name()
        rig.occupy()
        val offer = offer()
        sip.expect("180")
        Thread.sleep(50)
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        Thread.sleep(50)
        rig.toModule.held = false
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", row())
        rig.silence()
        dialled(rig, "rx:2", SID) // The first real one has the first number.
    }

    @Test
    fun `a GSM call that has been read before the last check keeps the number back`() {
        val rig = Rig().name()
        rig.occupy()
        offer()
        sip.expect("180")
        rig.call(1, token = byteArrayOf(0, 0, 0, 5))
        Thread.sleep(50)
        rig.toModule.held = false
        assertEquals(RunStatus.FAILED to "0 с. Не удалось подтвердить, что линия свободна.", row())
        sip.expect("480")
        rig.silence()
        assertFalse(checkNotNull(link).bind(1), "The ring belongs to nobody who came later") // See the next test.
    }

    @Test
    fun `a GSM call that has been read but not applied by the last check keeps the number back`() {
        val rig = Rig().name()
        atLastCheck = {
            rig.holdWorker = true
            assertTrue(rig.workerHeld.await(2, TimeUnit.SECONDS))
            rig.call(1, token = byteArrayOf(0, 0, 0, 5))
            eventually { link?.quiet() == false && rig.toPhone.empty }
            Thread.sleep(50)
        }
        offer()
        sip.expect("180")
        rig.silence()
        rig.goOn.countDown()
        assertEquals("0 с. Не удалось подтвердить, что линия свободна.", row().second)
    }

    @Test
    fun `a ring during the reverse bridge gives the bridge no token afterwards`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        rig.call(1, token = byteArrayOf(0, 0, 0, 5))
        sip.expect("480")
        rig.end(6, token = ByteArray(4))
        assertEquals("0 с. Не удалось подтвердить свой вызов; GSM-вызов не тронут.", row().second)
        rig.silence()
        assertFalse(checkNotNull(link).bind(1))
        reverse.onEnded(offer.dialog, SipEnd.LOCAL_END, now.get())
        rig.call(0)
        rig.call(1, token = byteArrayOf(0, 0, 0, 6))
        eventually { checkNotNull(link).bind(2) }
    }

    @Test
    fun `a phone that is no longer idle keeps the number back`() {
        val rig = Rig().name()
        rig.occupy()
        offer()
        sip.expect("180")
        Thread.sleep(30)
        calm = false
        rig.toModule.held = false
        assertEquals("0 с. Не удалось подтвердить, что линия свободна.", row().second)
        rig.silence()
    }

    @Test
    fun `a number that has waited for a second is not dialled`() {
        val rig = Rig().name()
        rig.occupy()
        offer()
        sip.expect("180")
        Thread.sleep(30)
        now.addAndGet(1_000)
        rig.toModule.held = false
        assertEquals("0 с. Управление вызовом потеряно.", row().second)
        sip.expect("480")
        rig.silence()
        dialled(rig, "rx:2", SID)
    }

    @Test
    fun `an update that has not left gives the line to the call and one that has does not`() {
        val rig = Rig().name()
        rig.occupy() // From here on `fw_begin` can only wait.
        updates.offer(FirmwareFiles("0.2.0-rc2").image)
        Thread.sleep(50)
        offer()
        sip.expect("180")
        Thread.sleep(50)
        rig.toModule.held = false
        assertContentEquals(NUMBER.toByteArray(), rig.module.expect("dial", SID))
        rig.state(0x7f, 4, ByteArray(4))
        assertEquals("0 с. Не удалось подтвердить, что линия свободна.", row().second)
        rig.module.expect("fw_begin", 0)
        sip.said.clear()
        offer("rx:2")
        assertEquals("0 с. Обновляется прошивка модуля.", row().second)
        sip.expect("480")
        rig.silence()
    }

    @Test
    fun `an answer that came a millisecond before the deadline counts although everybody is held up`() {
        for ((early, reply) in listOf(1L to "200", 0L to "480")) {
            sip.said.clear()
            val rig = Rig().name()
            dialled(rig)
            rig.state(2)
            Thread.sleep(50)
            val started = now.get()
            // The channel would not survive a minute of silence.
            while (now.get() < started + 60_000 - 10_000) {
                now.addAndGet(5_000)
                rig.module.send("ping", 0, byteArrayOf())
                rig.module.expect("ping", 0)
            }
            now.set(started + 60_000 - early)
            rig.noted = CountDownLatch(1)
            rig.state(4)
            assertTrue(checkNotNull(rig.noted).await(2, TimeUnit.SECONDS))
            now.addAndGet(2_000)
            Thread.sleep(100) // The timer has come and has to wait.
            if (early > 0) assertNull(sip.said.peek())
            rig.noted = null
            rig.goOn.countDown()
            sip.expect(reply)
            if (early == 0L) assertContentEquals(token, generateSequence { rig.module.control() }.first { it.type != "ping" }.also { assertEquals("hangup", it.type) }.body)
            rig.stop()
            eventually { rows.isNotEmpty() }
            rows.clear()
            now.addAndGet(40_000) // For the line of the lost module.
            eventually { updates.reserveReverse(-1_000 - early) == FirmwareUpdate.Line.GRANTED }
            updates.bridgeOver(-1_000 - early)
        }
    }

    /** 60 s after the start less [early]; the module has said something not long ago. */
    private fun shortBeforeTheEnd(rig: Rig, early: Long) {
        rig.state(2)
        Thread.sleep(50)
        val started = now.get()
        repeat(10) {
            now.addAndGet(5_000)
            rig.module.send("ping", 0, byteArrayOf())
            rig.module.expect("ping", 0)
        }
        now.set(started + 60_000 - early)
    }

    @Test
    fun `an answer that came in time counts although the bridge's queue is held up past the deadline`() {
        val rig = Rig().name()
        dialled(rig)
        shortBeforeTheEnd(rig, early = 1)
        events.trySend { hung.await() }
        rig.state(4)
        rig.taken()
        now.addAndGet(3_000)
        Thread.sleep(50)
        hung.countDown()
        sip.expect("200")
        assertEquals(emptyList(), sip.said.toList())
    }

    @Test
    fun `an answer that came in time counts although the channel seems to have stalled meanwhile`() {
        val rig = Rig().name()
        dialled(rig)
        shortBeforeTheEnd(rig, early = 10_000)
        rig.holdWriter = true
        now.addAndGet(8_500)
        assertTrue(rig.writerHeld.await(2, TimeUnit.SECONDS))
        rig.module.expect("ping", 0)
        rig.holdWorker()
        now.addAndGet(1_499)
        rig.state(4)
        rig.taken()
        now.addAndGet(1_000)
        assertFalse(rig.own.isReady)
        Thread.sleep(50)
        assertNull(sip.said.peek())
        rig.writerGo.countDown()
        Thread.sleep(50)
        rig.goOn.countDown()
        sip.expect("200")
    }

    @Test
    fun `CANCEL between the answer and 200 ends the GSM call and lets no 200 out`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        rig.state(2)
        Thread.sleep(50)
        events.trySend { hung.await() }
        rig.state(4)
        rig.taken()
        sip.live = false
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        hung.countDown()
        assertContentEquals(token, rig.module.expect("hangup", SID))
        rig.end(1)
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", row())
        assertEquals(emptyList(), sip.said.toList())
        rig.silence()
    }

    @Test
    fun `an answer of the last channel that is applied late does not answer the call of the next one`() {
        val first = Rig().name()
        val offer = dialled(first)
        first.holdAnswer = true
        first.state(4)
        assertTrue(first.answerHeld.await(2, TimeUnit.SECONDS))
        first.toPhone.close()
        reverse.onLost(first.channel) // By the adapter, which has given the thread up.
        sip.expect("480")
        reverse.onEnded(offer.dialog, SipEnd.LOCAL_END, now.get())
        row()
        now.addAndGet(33_000)
        eventually { updates.reserveReverse(-1_000) == FirmwareUpdate.Line.GRANTED }
        updates.bridgeOver(-1_000)
        val second = Rig().name()
        dialled(second, "rx:2", SID)
        first.goOn.countDown()
        Thread.sleep(200)
        assertEquals(emptyList(), sip.said.toList())
        assertEquals(emptyList(), rows)
        second.state(4)
        sip.expect("200")
    }

    /** The writer has let a ping go and is held up past its time, and nobody has noticed yet. */
    private fun seemsStalled(rig: Rig) {
        rig.holdWriter = true
        now.addAndGet(5_000)
        assertTrue(rig.writerHeld.await(2, TimeUnit.SECONDS))
        rig.module.expect("ping", 0)
        rig.holdWorker()
        now.addAndGet(2_000)
        assertFalse(rig.own.isReady)
    }

    @Test
    fun `a stop that comes while the channel seems to have stalled leaves as soon as it goes on`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        Thread.sleep(50)
        seemsStalled(rig)
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        Thread.sleep(50)
        rig.writerGo.countDown()
        Thread.sleep(50)
        rig.goOn.countDown()
        assertContentEquals(byteArrayOf(), rig.module.expect("dial_cancel", SID))
        rig.silence()
        assertNull(rig.closures.peek())
        rig.end(1, ByteArray(4))
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", row())
    }

    @Test
    fun `a stop that cannot leave any more ends the channel instead`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        Thread.sleep(50)
        seemsStalled(rig)
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        Thread.sleep(50)
        rig.goOn.countDown() // The worker sees the time before the writer comes back.
        assertEquals(ModuleClosure.WRITE_STALLED, rig.closures.poll(2, TimeUnit.SECONDS))
        assertEquals("0 с. Звонящий отменил вызов. Отбой GSM не подтверждён.", row().second)
        assertNull(rig.module.next())
    }

    private fun lineIsBusy() = updates.reserveReverse(-1_000) == FirmwareUpdate.Line.BUSY
    private fun lineIsFree() = updates.reserveReverse(-1_000) == FirmwareUpdate.Line.GRANTED

    /** From now on, whatever has become of the bridge: 33 s and not a millisecond more or less. */
    private fun keepsTheLine(from: Long) {
        now.set(from + 32_999)
        Thread.sleep(50)
        assertTrue(lineIsBusy())
        now.set(from + 33_000)
        eventually(::lineIsFree)
    }

    @Test
    fun `new settings after a lost channel do not free the line before its time`() {
        val rig = Rig().name()
        val offer = bridged(rig)
        val lostAt = now.get()
        rig.toPhone.close()
        row()
        reverse.onEnded(offer.dialog, SipEnd.LOCAL_END, now.get())
        runBlocking { reverse.retire() }
        scope.cancel()
        keepsTheLine(lostAt)
    }

    @Test
    fun `a lost channel does not keep the line for ever although the queue hangs and nobody closes the bridge`() {
        val rig = Rig().name()
        dialled(rig)
        rig.taken()
        events.trySend { hung.await() }
        val lostAt = now.get()
        rig.toPhone.close()
        assertEquals(ModuleClosure.CLOSED, rig.closures.poll(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        keepsTheLine(lostAt)
    }

    @Test
    fun `the late loss of an earlier channel does not limit the call of the next one`() {
        val first = Rig().name()
        val second = Rig().name()
        dialled(second)
        second.taken()
        events.trySend { hung.await() }
        reverse.onLost(first.channel)
        now.addAndGet(33_000)
        Thread.sleep(50)
        assertTrue(lineIsBusy())
    }

    private fun closesWhileHung(hang: () -> Unit) {
        val rig = Rig().name()
        dialled(rig)
        rig.taken()
        events.trySend(hang)
        val closedAt = now.get()
        process.launch { reverse.retire() }
        Thread.sleep(50)
        rig.end(1, ByteArray(4)) // Nobody hears of it any more.
        scope.cancel()
        keepsTheLine(closedAt)
    }

    @Test
    fun `a bridge that closes with a hung queue does not keep the line for ever`() = closesWhileHung { hung.await() }

    @Test
    fun `not even if whoever hangs has the call in hand`() = closesWhileHung { synchronized(reverse.session) { hung.await() } }

    /** The runtime cancels the call before it closes the bridge, and that may already hang. */
    private fun endsWhileCancelHangs(end: suspend (CallRuntime) -> Unit) {
        val served = CountDownLatch(1)
        val runtime = CallRuntime(process, MutableStateFlow(CallSettings(enabled = true)), MutableStateFlow(CallStatus())) { _, _ ->
            object : RunningBridge { // As in ServerBridge.
                override fun tryStart(event: com.sbkubric.robby.core.engine.Event, run: Run) = LiveStart.Accepted
                override fun cancel(scenarioId: String?) = reverse.session.cancel(scenarioId)
                override fun serve() = served.countDown()
                override fun retire() = reverse.limitLease()
                override suspend fun close() = reverse.retire()
            }
        }
        runtime.start()
        assertTrue(served.await(2, TimeUnit.SECONDS))
        val rig = Rig().name()
        dialled(rig)
        rig.taken()
        events.trySend { synchronized(reverse.session) { hung.await() } }
        Thread.sleep(50)
        val endedAt = now.get()
        thread(isDaemon = true) { runBlocking { end(runtime) } }
        Thread.sleep(50)
        keepsTheLine(endedAt)
    }

    @Test
    fun `a stop whose cancel hangs does not keep the line for ever`() = endsWhileCancelHangs { it.stop() }

    @Test
    fun `a hold whose cancel hangs does not keep the line for ever`() = endsWhileCancelHangs { it.hold("стенд") }

    @Test
    fun `an end that came before the channel's own confirms the hangup and frees the line at once`() {
        val rig = Rig().name()
        val offer = bridged(rig)
        reverse.onEnded(offer.dialog, SipEnd.REMOTE_BYE, now.get())
        rig.module.expect("audio_stop", SID)
        rig.module.expect("hangup", SID)
        rig.holdWorker()
        rig.end(0)
        rig.taken()
        rig.toPhone.close()
        Thread.sleep(50)
        rig.goOn.countDown()
        assertEquals(RunStatus.DONE to "0 с. Звонок завершён.", row())
        eventually(::lineIsFree)
    }

    @Test
    fun `an end that is still on its way when the channel is closed counts as well`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        rig.module.expect("dial_cancel", SID)
        rig.noted = CountDownLatch(1)
        rig.module.send("ping", 0, byteArrayOf())
        assertTrue(checkNotNull(rig.noted).await(2, TimeUnit.SECONDS))
        rig.end(1, ByteArray(4))
        rig.own.close()
        Thread.sleep(50)
        rig.noted = null
        rig.goOn.countDown()
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", row())
        eventually(::lineIsFree)
    }

    @Test
    fun `an end that the worker has in its hand when the channel is closed counts as well`() {
        val rig = Rig(maxWait = 60_000).name()
        val offer = dialled(rig)
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        rig.module.expect("dial_cancel", SID)
        Thread.sleep(50) // The worker waits for a signal again.
        rig.holdTaken = true
        rig.end(1, ByteArray(4))
        assertTrue(rig.takenHeld.await(2, TimeUnit.SECONDS))
        rig.toPhone.close()
        eventually { rig.own.closure == ModuleClosure.CLOSED && rig.life.stopped }
        rig.goOn.countDown()
        assertEquals(RunStatus.CANCELLED to "0 с. Звонящий отменил вызов.", row())
        eventually(::lineIsFree)
    }

    @Test
    fun `nothing that follows a wrong record is believed at the end of the channel`() {
        val rig = Rig().name()
        offer()
        rig.module.expect("dial", SID)
        rig.holdWorker()
        rig.started(); rig.started(); rig.end(2, ByteArray(4))
        rig.taken() // The worker finds the wrong one while the channel is open, and the end is already behind it.
        rig.goOn.countDown()
        assertEquals(ModuleClosure.BAD_DATA, rig.closures.poll(2, TimeUnit.SECONDS))
        assertEquals("0 с. Управление вызовом потеряно. Отбой GSM не подтверждён.", row().second)
        assertTrue(lineIsBusy())
    }

    @Test
    fun `a command does not print its body`() {
        val command = ModuleCalls.Command(ModuleControlType.DIAL, SID, NUMBER.toByteArray(), 1)
        for (printed in listOf("$command", "${ModuleCalls.Decision(command)}", "${ModuleCalls.Pending(Effect.Dial(SID, NUMBER, 1), 1)}")) {
            assertFalse(NUMBER in printed || NUMBER.toByteArray().joinToString() in printed, printed)
        }
        assertEquals("Command(redacted)", "$command")
    }

    @Test
    fun `SCO that comes back goes on with the same sound`() {
        val rig = Rig().name()
        val offer = bridged(rig)
        now.addAndGet(20)
        var last = rig.module.sound().slot
        rig.call(2, sco = 0)
        eventually { reverse.session.audioDialog(call) == null }
        rig.silence()
        rig.module.sounds.clear()
        now.addAndGet(400)
        rig.silence()
        assertEquals(0, rig.module.sounds.size)
        assertEquals(emptyList(), sip.said.toList())
        rig.call(2, sco = 1)
        eventually { reverse.session.audioDialog(call) == offer.dialog }
        now.addAndGet(20)
        val next = rig.module.sound()
        assertEquals(SID, next.sid)
        assertTrue(next.slot >= last + 20, "The time of the pause counts: $last, ${next.slot}")
        last = next.slot
        rig.end(7)
        sip.expect("StopAudio")
        sip.expect("bye")
        assertEquals("0 с. Звук ушёл на телефон; GSM-вызов оставлен.", row().second)
        rig.silence()
    }

    @Test
    fun `a call whose time runs out while the line is being taken is refused all the same`() {
        val rig = Rig().name()
        atBind = { now.addAndGet(2_000) }
        offer()
        sip.expect("404")
        assertEquals(RunStatus.SKIPPED to "0 с. Нет подходящего сценария для звонка с SIM.", row())
        rig.silence()
    }

    @Test
    fun `the module's end between the end of the sound and that of the dialog leaves BYE a normal end`() {
        val rig = Rig().name()
        val offer = bridged(rig)
        now.addAndGet(1_000)
        events.trySend { reverse.session.sipMedia(SID, offer.dialog, false) }
        rig.module.expect("audio_stop", SID)
        rig.module.expect("hangup", SID)
        rig.end(0)
        rig.taken()
        assertEquals(emptyList(), rows)
        reverse.onEnded(offer.dialog, SipEnd.REMOTE_BYE, now.get())
        assertEquals(RunStatus.DONE to "1 с. Звонок завершён.", row())
        eventually(::lineIsFree)
        rig.silence()
    }

    @Test
    fun `before the answer only the module tells whether there is a second GSM call`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        rig.call(4)
        rig.state(2)
        rig.call(3) // `call` has changed already and `callsetup` has not.
        rig.taken()
        assertEquals(emptyList(), sip.said.toList())
        rig.call(2)
        rig.state(4)
        sip.expect("200")
        reverse.onEnded(offer.dialog, SipEnd.REMOTE_BYE, now.get())
        rig.module.expect("hangup", SID)
        rig.call(0)
        rig.end(0)
        row()
        eventually { rig.own.quiet() }

        dialled(rig, "rx:2", SID + 1)
        rig.call(3)
        rig.end(6, ByteArray(4), SID + 1)
        sip.expect("480")
        assertEquals("0 с. Не удалось подтвердить свой вызов; GSM-вызов не тронут.", row().second)
        rig.silence()
    }

    @Test
    fun `a second GSM call mutes at once and is not touched`() {
        val rig = Rig().name()
        bridged(rig)
        rig.call(3, sco = 1)
        sip.expect("StopAudio")
        sip.expect("bye")
        rig.module.expect("audio_stop", SID)
        rig.end(6)
        assertEquals("0 с. Не удалось подтвердить свой вызов; GSM-вызов не тронут.", row().second)
        rig.silence()
    }

    @Test
    fun `a channel lost in the conversation ends SIP and keeps the line for the module's own hangup`() {
        val rig = Rig().name()
        bridged(rig)
        rig.toPhone.close()
        sip.expect("StopAudio")
        sip.expect("bye")
        assertEquals(RunStatus.FAILED to "0 с. Управление вызовом потеряно. Отбой GSM не подтверждён.", row())
        val next = Rig().name()
        assertEquals(FirmwareUpdate.Line.BUSY, updates.reserveReverse(-1_000))
        now.addAndGet(5_000)
        offer("rx:2")
        sip.expect("486")
        now.addAndGet(28_000)
        next.module.send("ping", 0, byteArrayOf())
        eventually { updates.reserveReverse(-1_000) == FirmwareUpdate.Line.GRANTED }
    }

    @Test
    fun `an order that the protocol does not know closes the channel`() {
        val other = byteArrayOf(0, 0, 0, 8)
        val cases = mapOf<String, (Rig) -> Unit>(
            "an answer before the start" to { it.state(4) }, "the start twice" to { it.started(); it.started() }, "another token" to { it.started(); it.state(2); it.state(4, token = other) },
            "back to owned" to { it.started(); it.state(4); it.state(2) }, "a refusal after the start" to { it.started(); it.state(0x7f, 1, ByteArray(4)) },
            "busy before the start" to { it.end(2, ByteArray(4)) }, "an end that forgets the token" to { it.started(); it.state(2); it.end(4, ByteArray(4)) },
            "an ordinary end of the attempt" to { it.started(); it.end(0, ByteArray(4)) }, "an ordinary end without an answer" to { it.started(); it.state(2); it.end(0) },
            "busy after the answer" to { it.started(); it.state(4); it.end(2) }, "no answer after the answer" to { it.started(); it.state(4); it.end(3) },
            "unavailable after the answer" to { it.started(); it.state(4); it.end(4) }, "out of time after the answer" to { it.started(); it.state(4); it.end(5) },
            "no sound before the start" to { it.end(9, ByteArray(4)) },
            "a call that has not been dialled" to { it.started(SID + 1) }, "news after the end" to { it.started(); it.end(2, ByteArray(4)); it.end(2, ByteArray(4)) },
        )
        for ((case, say) in cases) {
            sip.said.clear()
            val rig = Rig().name()
            offer()
            rig.module.expect("dial", SID)
            say(rig)
            assertEquals(ModuleClosure.BAD_DATA, rig.closures.poll(2, TimeUnit.SECONDS), case)
            rig.stop()
            eventually { rows.isNotEmpty() }
            rows.clear()
            now.addAndGet(33_000)
            eventually { updates.reserveReverse(-1_000) == FirmwareUpdate.Line.GRANTED }
            updates.bridgeOver(-1_000)
        }
    }

    @Test
    fun `a module may stop by itself and put down a call whose answer it has never told`() {
        val rig = Rig().name()
        val before = mapOf<String, (Long) -> Unit>("the start" to {}, "the proof" to { sid -> rig.state(2, sid = sid) })
        for ((index, case) in before.entries.withIndex()) {
            val sid = SID + index
            val offer = dialled(rig, "rx:$index", sid)
            case.value(sid)
            rig.end(9, if (index == 0) ByteArray(4) else token, sid)
            sip.expect("480")
            assertEquals(RunStatus.FAILED to "0 с. Звук моста не запустился.", row(), case.key)
            eventually(::lineIsFree)
            updates.bridgeOver(-1_000)
            reverse.onEnded(offer.dialog, SipEnd.LOCAL_END, now.get())
            rig.silence()
            assertNull(rig.closures.peek(), case.key)
            eventually { rig.own.quiet() }
        }
    }

    @Test
    fun `an early end instead of the start is a verdict, and one from the past means nothing`() {
        val rig = Rig().name()
        val offer = dialled(rig)
        reverse.onEnded(offer.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        rig.module.expect("dial_cancel", SID)
        repeat(4) { // Until the drain is over the module says nothing of the call.
            now.addAndGet(9_000)
            rig.module.send("ping", 0, byteArrayOf())
            rig.module.expect("ping", 0)
        }
        assertEquals("0 с. Звонящий отменил вызов. Отбой GSM не подтверждён.", row().second)
        sip.said.clear()
        offer("rx:2")
        assertEquals("0 с. Не удалось подтвердить, что линия свободна.", row().second)
        rig.call(0)
        eventually { link?.quiet() == true }
        sip.said.clear()
        val next = offer("rx:3")
        rig.module.expect("dial", SID + 1)
        rig.end(1, ByteArray(4), SID)
        reverse.onEnded(next.dialog, SipEnd.CANCEL_BEFORE_200, now.get())
        rig.module.expect("dial_cancel", SID + 1)
        rig.end(1, ByteArray(4), SID + 1)
        assertEquals("0 с. Звонящий отменил вызов.", row().second)
        assertNull(rig.closures.poll())
    }

    @Test
    fun `a module that has not named its firmware is not asked to dial`() {
        val rig = Rig()
        eventually { link?.isReady == true && link?.quiet() == true }
        offer()
        sip.expect("480")
        assertEquals("0 с. Внешний модуль не готов.", row().second)
        rig.silence()
    }

    @Test
    fun `the phone's own state is asked for before the module's`() {
        val rig = Rig().name()
        updates.phone(CallState.OFFHOOK)
        offer()
        sip.expect("486")
        updates.phone(CallState.IDLE)
        assertEquals("0 с. Линия занята.", row().second)
        rig.silence()
    }

    private companion object {
        const val SID = 0x4000000000000001
        const val NUMBER = "+70000000001"
    }
}
