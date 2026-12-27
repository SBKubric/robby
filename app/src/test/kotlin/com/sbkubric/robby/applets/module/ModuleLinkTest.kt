package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

/** The link's real threads against a module written from the contract. Only the test moves the clock. */
class ModuleLinkTest {
    private val time = AtomicLong(100)
    private val events = LinkedBlockingQueue<Event>()
    private val ready = LinkedBlockingQueue<Boolean>()
    private val sco = LinkedBlockingQueue<Pair<Long, Boolean>>()
    private val started = LinkedBlockingQueue<Pair<Long, Boolean>>()
    private val pcmIn = LinkedBlockingQueue<Pair<Long, ByteArray>>()
    private val closures = LinkedBlockingQueue<ModuleClosure>()
    private val awake = LinkedBlockingQueue<Boolean>()
    private val counters = mutableMapOf(22L to BridgeAudioCounters(), 23L to BridgeAudioCounters())
    private val trusted = AtomicBoolean(true)
    private var mayAnswer: (Long) -> Boolean = { true }
    private var pollPcm: (Long) -> ByteArray? = { null }
    private var onEvent: (Event) -> Unit = { events.add(it) }
    private val slots = LinkedBlockingQueue<Long>()
    private var mayHangup: () -> Boolean = { true }
    private val rigs = mutableListOf<Rig>()
    private val token = byteArrayOf(0, 0, 0, 8)

    private inner class Rig(
        val frames: Int = 1, val window: Int = 6, toGsm: (ByteArray) -> ByteArray = { it }, wrap: (InputStream) -> InputStream = { it },
    ) {
        val toModule = BytePipe().apply { timeoutMillis = 2_000 }
        val toPhone = BytePipe()
        val transportCloses = AtomicInteger()
        val writes = AtomicInteger()
        private val looks = AtomicInteger() // How many times the worker has asked for [trusted].
        val module = ContractModule(toModule.input, toPhone.output)
        val link: ModuleLink = ModuleLink(
            wrap(toPhone.input),
            object : OutputStream() {
                override fun write(octet: Int) = throw UnsupportedOperationException()
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    writes.incrementAndGet()
                    beforeWrite?.invoke()
                    toModule.output.write(bytes, offset, length)
                }
            },
            closeTransport = {
                transportCloses.incrementAndGet()
                toModule.close()
                toPhone.close()
            },
            clock = time::get, onReady = { ready.add(it) }, onEvent = { onEvent(it) }, mayAnswer = { mayAnswer(it) },
            trusted = {
                if (Thread.currentThread() === worker) {
                    looks.incrementAndGet()
                    gate?.invoke()
                }
                trusted.get()
            },
            onMediaReady = { id, on -> sco.add(id to on) },
            onAudioStarted = { id, on -> started.add(id to on) },
            onPcm = { id, slot, pcm -> slots.add(slot); pcmIn.add(id to pcm) },
            pollPcm = { pollPcm(it) }, mayHangup = { mayHangup() }, audioCounters = { counters[it] }, onClosed = { closures.add(it) },
            keepAwake = { awake.add(it) }, frames = frames, window = window, toGsm = toGsm, maxWaitMillis = 5,
        )
        /** By the writer, when nothing can stop the record any more. */
        @Volatile var beforeWrite: (() -> Unit)? = null
        @Volatile private var gate: (() -> Unit)? = null
        private val worker: Thread = thread(isDaemon = true) { link.serve() }
        init { rigs += this }

        /** Android gives the worker no processor until the result is called; the reader and the writer go on. */
        fun holdWorker(): () -> Unit {
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            gate = {
                entered.countDown()
                resume.await()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            return {
                settle()
                gate = null
                resume.countDown()
            }
        }

        /** The worker has gone round several times and written nothing: at this time there is nothing left to do. */
        fun awaitIdleWorker() = await {
            val before = writes.get() to looks.get()
            await { gate != null || !worker.isAlive || looks.get() >= before.second + 12 }
            writes.get() == before.first
        }

        fun expectSilence() {
            toModule.timeoutMillis = 100
            assertFailsWith<SocketTimeoutException> { module.next() }
            toModule.timeoutMillis = 2_000
        }

        fun stop() {
            link.close()
            worker.join(2_000)
            assertFalse(worker.isAlive)
        }
    }

    @AfterTest
    fun stopAll() = rigs.forEach { it.stop() }

    private fun event() = events.poll(2, TimeUnit.SECONDS)

    /** The link must end for exactly this reason, close the transport once and take no more commands. */
    private fun assertCloses(reason: ModuleClosure, rig: Rig) {
        assertEquals(reason, closures.poll(2, TimeUnit.SECONDS))
        assertFalse(rig.link.isReady)
        assertEquals(1, rig.transportCloses.get())
        assertFalse(rig.link.dispatch(Effect.HangUpGsm(22)))
    }

    private fun assertStays(rig: Rig) {
        Thread.sleep(40) // Several rounds of the worker.
        assertNull(closures.peek())
        assertEquals(0, rig.transportCloses.get())
    }

    private fun open(frames: Int = 1, window: Int = 6, toGsm: (ByteArray) -> ByteArray = { it }): Rig = Rig(frames, window, toGsm).apply {
        module.shake(flags = if (window == 6) 0 else window)
        // HFP last: once the link is ready, the call state is known as well.
        module.send("call", 0, ByteArray(6))
        module.send("hfp", 0, byteArrayOf(1))
        assertEquals(true, ready.poll(2, TimeUnit.SECONDS))
    }

    private fun Rig.ring(id: Long, ring: ByteArray = token) {
        module.send("call", 0, byteArrayOf(1) + ring + byteArrayOf(0))
        await { link.bind(id) }
        assertTrue(link.dispatch(Effect.CheckIncoming(id)))
        assertContentEquals(ring, module.expect("check", id))
    }

    /** Up to AUDIO_START, which the module has not answered yet. */
    private fun Rig.answer(id: Long, ring: ByteArray = token) {
        ring(id, ring)
        module.send("ack", id, byteArrayOf(10) + ring)
        assertEquals(Event.IncomingConfirmed(id), event())
        assertTrue(link.dispatch(Effect.AnswerGsm(id, time.get() + 1_000)))
        assertContentEquals(ring, module.expect("answer", id))
        module.send("call", 0, byteArrayOf(2) + ring + byteArrayOf(1))
        assertEquals(id to true, sco.poll(2, TimeUnit.SECONDS))
        module.send("ack", id, byteArrayOf(5) + ring)
        assertEquals(Event.GsmAnswered(id), event())
        assertTrue(link.dispatch(Effect.StartAudio(id, SipDialog("office", "dialog"))))
        assertContentEquals(byteArrayOf(1, frames.toByte()), module.expect("audio_start", id))
        assertNull(started.poll())
    }

    private fun Rig.talk(id: Long, ring: ByteArray = token) {
        answer(id, ring)
        module.send("ack", id, byteArrayOf(7) + ring)
        assertEquals(id to true, started.poll(2, TimeUnit.SECONDS))
    }

    /** The phone's next records of sound, one source interval apart; the module confirms nothing. */
    private fun Rig.sounds(count: Int): List<ContractModule.Sound> = List(count) { index ->
        if (index > 0 || frames > 1) advance(20L * if (index == 0) frames - 1 else frames)
        module.sound()
    }

    // --- Opening: 3.2 ------------------------------------------------------------------------------------------------

    @Test
    fun `the phone sends SETUP first and is ready only after hfp`() {
        val rig = Rig()
        rig.module.takeSetup()
        rig.expectSilence()
        assertFalse(rig.link.greeted)
        rig.module.hello()
        rig.module.finish()
        assertTrue(rig.link.greeted)
        assertEquals(true, awake.poll(2, TimeUnit.SECONDS), "The processor stays awake from READY on")
        assertFalse(rig.link.isReady)
        rig.module.send("hfp", 0, byteArrayOf(1))
        assertEquals(true, ready.poll(2, TimeUnit.SECONDS))
        assertTrue(rig.link.isReady)
        rig.toPhone.close()
        assertCloses(ModuleClosure.CLOSED, rig)
        assertEquals(false, ready.poll(2, TimeUnit.SECONDS))
        assertEquals(false, awake.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun `every channel has a key of its own`() {
        val keys = List(3) { Rig().run { module.takeSetup(); module.key.toHexString() } }
        assertEquals(3, keys.toSet().size)
    }

    @Test
    fun `nothing but the lines of the handshake is accepted before READY`() {
        val sound = "a58000c8" + "00".repeat(200)
        for (hex in listOf("a581000400000000", sound, "a5010026" + "00".repeat(38), "a571", "3f", "a50200027b7d", "a50200020a0a")) {
            for (greeted in listOf(false, true)) {
                val rig = Rig()
                rig.module.takeSetup()
                if (greeted) rig.module.hello().also { assertEquals(2, rig.module.next()?.type) }
                rig.module.raw(hex)
                assertCloses(ModuleClosure.BAD_DATA, rig)
                assertEquals(greeted, rig.link.greeted, hex.take(12))
            }
        }
        assertNull(ready.poll())
        assertNull(awake.firstOrNull { it }, "A channel that is not READY must not keep the processor awake")
    }

    @Test
    fun `the handshake has five seconds, with or without hello`() {
        for (greeted in listOf(false, true)) {
            jump(100)
            val rig = Rig()
            rig.module.takeSetup()
            if (greeted) rig.module.hello().also { assertEquals(2, rig.module.next()?.type) }
            jump(5_099)
            assertStays(rig)
            jump(5_100)
            assertCloses(ModuleClosure.NO_ANSWER, rig)
            assertEquals(greeted, rig.link.greeted)
        }
    }

    @Test
    fun `a wrong proof is a failed tag`() {
        val rig = Rig()
        rig.module.takeSetup()
        rig.module.hello()
        assertEquals(2, rig.module.next()?.type)
        rig.module.line("""{"v":1,"type":"finish","proof":"7YeMei6pNE8AKwVrmLk2pd1/3/kIghQpc3SxRTOJMS8="}""" + "\n")
        assertCloses(ModuleClosure.BAD_TAG, rig)
    }

    @Test
    fun `records may arrive in any pieces`() {
        val rig = Rig(wrap = { source ->
            object : InputStream() {
                override fun read() = source.read()
                override fun read(target: ByteArray, offset: Int, length: Int) = source.read(target, offset, minOf(length, 1))
            }
        })
        rig.module.shake()
        rig.module.send("hfp", 0, byteArrayOf(1))
        assertEquals(true, ready.poll(2, TimeUnit.SECONDS))
    }

    // --- READY: errors and silence, 3.5 -----------------------------------------------------------------------------

    @Test
    fun `an unknown record, a broken line, a repeated or a forged one closes the channel`() {
        val cases = listOf<Pair<ModuleClosure, ContractModule.() -> Unit>>(
            ModuleClosure.BAD_DATA to { raw("3f") },
            ModuleClosure.BAD_DATA to { raw("a573") },
            ModuleClosure.BAD_DATA to { line("{}\n") },
            ModuleClosure.BAD_DATA to { send("call", 0, byteArrayOf(9, 0, 0, 0, 0, 0)) },
            ModuleClosure.BAD_ORDER to { send("ping", 0, byteArrayOf(), seq = 0) },
            ModuleClosure.BAD_TAG to { send("ping", 0, byteArrayOf(), key = wrongKey()) },
            ModuleClosure.HEADSET_LOST to { send("hfp", 0, byteArrayOf(0)) },
            ModuleClosure.BAD_ORDER to { sendSound(1, 0, ByteArray(160), seq = 1) },
            ModuleClosure.BAD_TAG to { sendSound(1, 0, ByteArray(160)) { it[199] = (it[199] + 1).toByte() } },
            ModuleClosure.BAD_ORDER to { sendAck(1) },
        )
        for ((index, case) in cases.withIndex()) {
            val rig = open()
            case.second(rig.module)
            assertEquals(case.first, closures.poll(2, TimeUnit.SECONDS), "case $index")
            assertEquals(false, ready.poll(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `heartbeat every 5 s and 15 s of silence end the call's binding`() {
        val rig = open()
        rig.module.send("call", 0, byteArrayOf(1) + token + byteArrayOf(0))
        await { rig.link.bind(17) }
        awake.clear()
        for (now in listOf(5_100L, 10_100L)) {
            jump(now)
            assertContentEquals(byteArrayOf(), rig.module.expect("ping", 0))
            assertEquals(true, awake.poll(2, TimeUnit.SECONDS), "The wake lock has a time limit and is renewed")
        }
        jump(15_099)
        assertStays(rig)
        jump(15_100)
        assertCloses(ModuleClosure.SILENT, rig)
        assertEquals(Event.ModuleLost(17), event())
        assertEquals(false, ready.poll(2, TimeUnit.SECONDS))
        assertFalse(rig.link.dispatch(Effect.HangUpGsm(17)))
    }

    @Test
    fun `records that came in time keep the channel although the worker saw them late`() {
        val rig = open()
        val resume = rig.holdWorker()
        for (now in listOf(15_099L, 30_098L)) {
            jump(now)
            rig.module.sendAck(0)
        }
        settle()
        jump(45_097)
        resume()
        rig.module.expect("ping", 0)
        assertStays(rig)
    }

    @Test
    fun `a record that came after its deadline does not bring the channel back`() {
        val rig = open()
        val resume = rig.holdWorker()
        jump(15_100)
        rig.module.sendAck(0)
        resume()
        assertCloses(ModuleClosure.SILENT, rig)
    }

    @Test
    fun `during a call a record after 3 s of silence is late as well`() {
        val rig = open()
        rig.talk(22)
        val resume = rig.holdWorker()
        advance(3_000)
        rig.module.sendAck(0)
        resume()
        assertCloses(ModuleClosure.SILENT_IN_CALL, rig)
    }

    @Test
    fun `a finish that came after 5 s does not open the channel`() {
        val rig = Rig()
        rig.module.takeSetup()
        rig.module.hello()
        await { !rig.toModule.empty }
        val resume = rig.holdWorker()
        jump(5_100)
        rig.module.finish()
        resume()
        assertCloses(ModuleClosure.NO_ANSWER, rig)
        assertNull(awake.firstOrNull { it })
    }

    @Test
    fun `the first state that came after 5 s is late`() {
        val rig = Rig()
        rig.module.shake()
        assertEquals(true, awake.poll(2, TimeUnit.SECONDS))
        val resume = rig.holdWorker()
        jump(5_100)
        rig.module.send("call", 0, ByteArray(6))
        rig.module.send("hfp", 0, byteArrayOf(1))
        resume()
        assertCloses(ModuleClosure.NO_CALL_STATE, rig)
        assertNull(ready.firstOrNull { it })
    }

    @Test
    fun `a write that returned after 2 s does not lift its deadline`() {
        val rig = open()
        rig.toModule.held = true
        jump(5_100)
        rig.toModule.awaitWork()
        val resume = rig.holdWorker()
        jump(7_100)
        rig.toModule.held = false
        await { rig.toModule.inWork == 0 }
        resume()
        assertCloses(ModuleClosure.WRITE_STALLED, rig)
    }

    @Test
    fun `any correct record, a bare confirmation too, proves that the module is alive`() {
        val rig = open()
        jump(15_000)
        rig.module.expect("ping", 0)
        rig.module.sendAck(0)
        Thread.sleep(40)
        jump(29_999)
        assertStays(rig)
        jump(30_000)
        assertCloses(ModuleClosure.SILENT, rig)
    }

    @Test
    fun `a ping cannot replace the first call state`() {
        val rig = Rig()
        rig.module.shake()
        rig.module.send("hfp", 0, byteArrayOf(1))
        assertEquals(true, ready.poll(2, TimeUnit.SECONDS))
        jump(4_100)
        rig.module.send("ping", 0, byteArrayOf())
        assertStays(rig)
        jump(5_100)
        assertCloses(ModuleClosure.NO_CALL_STATE, rig)
    }

    @Test
    fun `a write that does not return for 2 s closes the channel`() {
        val rig = open()
        rig.toModule.held = true
        jump(5_100)
        rig.toModule.awaitWork()
        jump(7_099)
        assertStays(rig)
        jump(7_100)
        assertCloses(ModuleClosure.WRITE_STALLED, rig)
    }

    @Test
    fun `a failed write closes the channel`() {
        val rig = open()
        rig.toModule.broken = true
        jump(5_100)
        assertCloses(ModuleClosure.WRITE_FAILED, rig)
    }

    @Test
    fun `losing the headset closes the channel`() {
        val rig = open()
        trusted.set(false)
        assertCloses(ModuleClosure.HEADSET_LOST, rig)
    }

    @Test
    fun `sixteen commands may wait and the next one closes the channel`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(1)
        rig.toModule.held = true
        assertTrue(rig.link.dispatch(Effect.StopAudio(22)))
        rig.toModule.awaitWork()
        repeat(16) { assertTrue(rig.link.dispatch(Effect.StopAudio(22)), "command $it") }
        assertStays(rig)
        assertFalse(rig.link.dispatch(Effect.StopAudio(22)))
        assertCloses(ModuleClosure.QUEUE_FULL, rig)
    }

    // --- Audio: 3.3 and 3.4 ------------------------------------------------------------------------------------------

    /** Twenty milliseconds of the recipient, sample 1000: `ce` in µ-law. */
    private val speech = ByteArray(320) { if (it % 2 == 0) 0xe8.toByte() else 3 }

    @Test
    fun `audio starts on the module's ACK and flows both ways as mu-law`() {
        pollPcm = { speech }
        val rig = open()
        rig.answer(22)
        advance(40)
        rig.expectSilence()
        rig.module.send("ack", 22, byteArrayOf(7) + token)
        assertEquals(22L to true, started.poll(2, TimeUnit.SECONDS))
        val sent = rig.sounds(3)
        assertEquals(listOf(0L, 1L, 2L), sent.map { it.slot })
        assertTrue(sent.all { it.sid == 22L && it.ulaw.contentEquals(ByteArray(160) { 0xce.toByte() }) })
        assertEquals(3, rig.toModule.sizes.count { it == 204 }, "One record is one write")

        val codes = ByteArray(160) { (it * 3).toByte() }
        rig.module.sendSound(22, slot = 0, ulaw = codes)
        val (id, pcm) = assertNotNull(pcmIn.poll(2, TimeUnit.SECONDS))
        assertEquals(22L, id)
        assertContentEquals(ContractModule.pcm(codes), pcm)
        rig.module.sendSound(22, slot = 1, ulaw = ByteArray(160) { -1 })
        assertContentEquals(ByteArray(320), pcmIn.poll(2, TimeUnit.SECONDS)?.second)
        advance(20)
        assertEquals(2L, rig.module.sound().ack)
        await { "Модуль→Robby 2/1, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. Robby→модуль 4/4, пропущено 0, в пути до 3." in counters.getValue(22).summary(0) }
        assertEquals(BridgeAudioCounters().summary(0), counters.getValue(23).summary(0))
    }

    @Test
    fun `a window that the module would refuse never reaches the wire`() {
        for ((window, flags) in listOf(5 to null, 6 to 0, 12 to 12, 13 to null)) {
            val toModule = BytePipe().apply { timeoutMillis = 200 }
            val toPhone = BytePipe()
            val link = ModuleLink(toPhone.input, toModule.output, { toModule.close(); toPhone.close() }, time::get, onReady = {}, window = window)
            val worker = thread(isDaemon = true) { runCatching { link.serve() } }
            if (flags == null) {
                worker.join(2_000)
                assertFalse(worker.isAlive, "$window")
                assertEquals(emptyList(), toModule.sizes.toList(), "$window")
            } else ContractModule(toModule.input, toPhone.output).takeSetup(flags)
            link.close()
            worker.join(2_000)
        }
    }

    @Test
    fun `numbers that the module leaves out are the frames it has not sent`() {
        val rig = open()
        rig.talk(22)
        for (slot in listOf(3L, 4, 7, 8, 10)) rig.module.sendSound(22, slot, ByteArray(160))
        await { "Модуль→Robby 5/5, пропущено 3, опоздало" in counters.getValue(22).summary(0) }
    }

    @Test
    fun `whatever is done to the sound for GSM comes last and is not counted as sound of the recipient`() {
        val hiss = ByteArray(320) { if (it % 2 == 0) 30 else 0 }
        pollPcm = { hiss }
        val rig = open(frames = 2, toGsm = { pcm ->
            assertEquals(640, pcm.size)
            speech + speech
        })
        rig.talk(22)
        assertContentEquals(ByteArray(320) { 0xce.toByte() }, rig.sounds(1).single().ulaw)
        await { "Robby→модуль 2/0," in counters.getValue(22).summary(0) }
    }

    @Test
    fun `one frame per record - the window closes at six frames, a skip moves the slot and not the seq`() = fillWindow(1)

    @Test
    fun `the module hears of another window in SETUP and the phone keeps to it`() {
        for (window in listOf(9, 12)) for (frames in 1..2) {
            fillWindow(frames, window)
            stopAll()
            rigs.clear()
            listOf(started, closures).forEach { it.clear() }
            forget()
        }
    }

    @Test
    fun `two frames per record - the window closes at six frames, a skip moves the slot and not the seq`() = fillWindow(2)

    private fun fillWindow(frames: Int, window: Int = 6) {
        val counters = BridgeAudioCounters()
        this.counters[22] = counters
        val rig = open(frames, window)
        rig.talk(22)
        val sent = rig.sounds(window / frames)
        assertEquals(List(window / frames) { it * frames.toLong() }, sent.map { it.slot })
        assertTrue(sent.all { it.ulaw.size == 160 * frames })
        repeat(4) {
            advance(20L * frames)
            rig.expectSilence()
        }
        rig.module.sendAck()
        rig.expectSilence() // Nothing is sent to catch up.
        advance(20L * frames)
        val next = rig.module.sound()
        assertEquals(listOf(sent.size.toLong(), sent.last().slot + 5L * frames), listOf(next.seq, next.slot))
        val summary = counters.summary(0)
        assertTrue("Окно $window. " in summary && "пропущено ${4 * frames}, в пути до ${window / frames * frames}" in summary, summary)
    }

    @Test
    fun `a window closed for 2 s closes the channel`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(6)
        val closedAt = time.get()
        jump(closedAt + 1_999)
        assertStays(rig)
        jump(closedAt + 2_000)
        assertCloses(ModuleClosure.UNCONFIRMED, rig)
        assertEquals(Event.ModuleLost(22), event())
        assertEquals(22L to false, sco.poll(2, TimeUnit.SECONDS))
        assertEquals(22L to false, started.poll(2, TimeUnit.SECONDS))
    }

    @Test
    fun `a confirmation that came while the worker was held up opens the window`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(6)
        val resume = rig.holdWorker()
        advance(1_999)
        rig.module.sendAck()
        settle()
        advance(500)
        resume()
        assertEquals(6L, rig.module.sound().seq)
        assertStays(rig)
    }

    @Test
    fun `a confirmation that came after the window had been closed for 2 s is late`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(6)
        val resume = rig.holdWorker()
        advance(2_000)
        rig.module.sendAck()
        resume()
        assertCloses(ModuleClosure.UNCONFIRMED, rig)
    }

    @Test
    fun `the 100 ms to confirm count from the arrival of the sound and not from its processing`() {
        val rig = open()
        val resume = rig.holdWorker()
        rig.module.sendSound(1, 0, ByteArray(160))
        settle()
        advance(100)
        resume()
        assertEquals(1L, rig.module.ack())
    }

    @Test
    fun `a record holds as many frames as the current call has agreed on`() {
        for (frames in 1..2) {
            val rig = open(frames)
            rig.talk(22)
            rig.module.sendSound(23, 0, ByteArray(160 * (3 - frames))) // Another call: counted and dropped.
            rig.module.sendSound(22, 0, ByteArray(160 * frames))
            assertEquals(320 * frames, pcmIn.poll(2, TimeUnit.SECONDS)?.second?.size, "The frames of a record stay together")
            assertEquals(listOf(0L), slots.toList())
            slots.clear()
            assertStays(rig)
            rig.module.sendSound(22, frames.toLong(), ByteArray(160 * (3 - frames)))
            assertCloses(ModuleClosure.BAD_DATA, rig)
            assertNull(pcmIn.poll())
            rig.stop()
            listOf(events, ready, sco, started, closures).forEach { it.clear() }
        }
    }

    @Test
    fun `during a call 3 s without a record close the channel`() {
        val rig = open()
        rig.talk(22)
        val heardAt = time.get()
        jump(heardAt + 2_999)
        assertStays(rig)
        jump(heardAt + 3_000)
        assertCloses(ModuleClosure.SILENT_IN_CALL, rig)
    }

    @Test
    fun `sound of the module is confirmed after 100 ms even if the phone cannot send its own`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(6)
        repeat(6) { rig.module.sendSound(22, it.toLong(), ByteArray(160), ack = 0) } // Both windows are closed now.
        repeat(6) { assertNotNull(pcmIn.poll(2, TimeUnit.SECONDS)) }
        val heardAt = time.get()
        jump(heardAt + 99)
        rig.expectSilence()
        jump(heardAt + 100)
        assertEquals(6L, rig.module.ack())
    }

    @Test
    fun `sound of a finished call is counted and dropped, and confirmed without a call`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(1)
        rig.module.sendAck()
        assertTrue(rig.link.dispatch(Effect.StopAudio(22)))
        assertContentEquals(byteArrayOf(), rig.module.expect("audio_stop", 22))
        assertEquals(22L to false, started.poll(2, TimeUnit.SECONDS))
        repeat(3) { rig.module.sendSound(22, it.toLong(), ByteArray(160)) }
        rig.module.send("ack", 22, byteArrayOf(8) + token)
        rig.expectSilence()
        advance(100)
        assertEquals(3L, rig.module.ack())
        assertNull(pcmIn.poll())
        assertTrue("Модуль→Robby 0/0," in counters.getValue(22).summary(0))
        assertTrue(rig.module.sounds.isEmpty(), "No audio after audio_stop")
        // The next call goes on in the same channel: seq continues, slot starts again.
        rig.module.send("call", 0, ByteArray(6))
        assertEquals(Event.GsmEnded(22), event())
        assertEquals(22L to false, sco.poll(2, TimeUnit.SECONDS))
        rig.talk(23, byteArrayOf(0, 0, 0, 9))
        val next = rig.module.sound()
        assertEquals(listOf(23L, 1L, 0L, 3L), listOf(next.sid, next.seq, next.slot, next.ack))
    }

    @Test
    fun `a confirmation that goes back or runs ahead closes the channel`() {
        for (ack in listOf(1L, 4L)) {
            val rig = open()
            rig.talk(22)
            rig.sounds(3)
            rig.module.sendAck(2)
            if (ack < 2) rig.module.sendAck(ack) else rig.module.sendSound(22, 0, ByteArray(160), ack = ack)
            assertCloses(ModuleClosure.BAD_ORDER, rig)
            rig.stop()
            listOf(events, ready, sco, started, closures).forEach { it.clear() }
        }
    }

    @Test
    fun `one record is in work at a time and a command goes before waiting sound`() {
        pollPcm = { speech }
        val rig = open()
        rig.talk(22)
        rig.sounds(1)
        rig.toModule.held = true
        advance(20)
        rig.toModule.awaitWork() // The second record of sound.
        repeat(3) {
            advance(20)
            Thread.sleep(20)
        }
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        val begun = rig.toModule.sizes.size
        Thread.sleep(40)
        assertEquals(1, rig.toModule.inWork)
        assertEquals(begun, rig.toModule.sizes.size)
        rig.toModule.held = false
        assertEquals(listOf(0x80, 0x02), List(2) { assertNotNull(rig.module.next()).type })
    }

    @Test
    fun `an overdue confirmation goes before the commands that wait`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(1)
        rig.toModule.held = true
        advance(20)
        rig.toModule.awaitWork() // The second record of sound.
        rig.module.sendSound(23, 0, ByteArray(160))
        settle()
        assertTrue(rig.link.dispatch(Effect.StopAudio(22)))
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        advance(100)
        rig.toModule.held = false
        assertEquals(listOf(0x80, 0x81, 0x02, 0x02), List(4) { assertNotNull(rig.module.next()).type })
    }

    @Test
    fun `a confirmation that becomes due while the right to answer is checked goes first`() {
        val rig = open()
        rig.ring(11)
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(11), event())
        rig.module.sendSound(99, 0, ByteArray(160))
        settle()
        val once = AtomicBoolean()
        mayAnswer = { if (once.compareAndSet(false, true)) time.addAndGet(100); true }
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        assertEquals(0x81, assertNotNull(rig.module.next()).type)
        assertContentEquals(token, rig.module.expect("answer", 11), "And the command is not forgotten")
        rig.expectSilence()
    }

    @Test
    fun `a confirmation that is due together with a ping goes first`() {
        val rig = open()
        advance(4_999)
        rig.module.sendSound(99, 0, ByteArray(160))
        advance(100) // Both are due by now.
        assertEquals(listOf(0x81, 0x02), List(2) { assertNotNull(rig.module.next()).type })
    }

    @Test
    fun `a refused audio_start leaves the channel open without sound`() {
        val rig = open()
        rig.answer(22)
        rig.module.send("error", 22, byteArrayOf(7) + token)
        assertEquals(22L to false, started.poll(2, TimeUnit.SECONDS))
        advance(200)
        rig.expectSilence()
        assertStays(rig)
    }

    // --- Authority of a call -----------------------------------------------------------------------------------------

    @Test
    fun `a rejected or expired check is reported once and cannot be revived by an ACK`() {
        for (expired in listOf(false, true)) {
            val rig = open()
            rig.ring(11)
            if (expired) advance(2_000)
            rig.module.send(if (expired) "ack" else "error", 11, byteArrayOf(10) + token)
            assertEquals(Event.IncomingCheckFailed(11, expired), event())
            rig.module.send("ack", 11, byteArrayOf(10) + token)
            assertNull(events.poll(100, TimeUnit.MILLISECONDS))
            rig.expectSilence()
        }
    }

    @Test
    fun `revoked authority of the owner never writes ATA`() {
        // The first sample succeeds; by the time the command is about to be written the owner has changed its mind.
        val samples = AtomicLong()
        mayAnswer = { samples.incrementAndGet() == 1L }
        val rig = open()
        rig.ring(11)
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(11), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        assertNull(rig.module.control(), "ATA must not cross the channel after its authority is revoked")
        assertEquals(Event.ModuleLost(11), event())
        assertCloses(ModuleClosure.REVOKED, rig)
    }

    @Test
    fun `ATA is not sent if the winner hangs up or the time runs out after the worker's last check`() {
        for (expired in listOf(false, true)) {
            // The worker asks twice. By the third time the command already waits for the writer.
            val samples = AtomicLong()
            mayAnswer = {
                val last = samples.incrementAndGet() > 2
                if (last && expired) time.addAndGet(1_000)
                !last || expired
            }
            val rig = open()
            rig.ring(11)
            rig.module.send("ack", 11, byteArrayOf(10) + token)
            assertEquals(Event.IncomingConfirmed(11), event())
            assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
            assertNull(rig.module.control(), "expired: $expired")
            assertEquals(Event.ModuleLost(11), event())
            assertCloses(ModuleClosure.REVOKED, rig)
            rig.stop()
            listOf(events, ready, sco, started, closures).forEach { it.clear() }
        }
    }

    @Test
    fun `CHUP is not sent if its right is withdrawn after the worker's last check`() {
        val samples = AtomicLong()
        mayHangup = { samples.incrementAndGet() == 1L }
        val rig = open()
        rig.answer(22)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        assertNull(rig.module.control())
        assertCloses(ModuleClosure.REVOKED, rig)
    }

    @Test
    fun `a report that changes nothing does not stand in the way of CHUP or ATA`() {
        lateinit var rig: Rig
        val samples = AtomicLong()
        // Both rights are asked for the last time but one when the command has just been encoded.
        mayAnswer = { if (samples.incrementAndGet() == 2L) rig.report(1); true }
        mayHangup = { if (samples.incrementAndGet() == 1L) rig.report(2, sco = 1); true }
        rig = open()
        rig.ring(22)
        rig.module.send("ack", 22, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(22), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(22, time.get() + 1_000)))
        assertContentEquals(token, rig.module.expect("answer", 22))
        rig.report(2, sco = 1)
        rig.module.send("ack", 22, byteArrayOf(5) + token)
        assertEquals(Event.GsmAnswered(22), event())
        samples.set(0)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        assertContentEquals(token, rig.module.expect("hangup", 22))
        assertStays(rig)
    }

    @Test
    fun `a report that came before a command was encoded decides without a cost to the channel`() {
        lateinit var rig: Rig
        val samples = AtomicLong()
        mayAnswer = { if (samples.incrementAndGet() == 1L) rig.report(0); true }
        rig = open()
        rig.ring(11)
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(11), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        assertEquals(Event.GsmEnded(11), event())
        rig.expectSilence()
        assertStays(rig)
        rig.ring(12, byteArrayOf(0, 0, 0, 9)) // Neither a hole in the numbers of the lines nor a closed channel.
    }

    @Test
    fun `a report that ends the ring or the call takes an encoded command away with the channel`() {
        // Seen by the worker right after the encoding, or by the writer.
        for (sample in 2L..3L) {
            lateinit var rig: Rig
            val samples = AtomicLong()
            mayAnswer = { if (samples.incrementAndGet() == sample) rig.report(3); true }
            rig = open()
            rig.ring(11)
            rig.module.send("ack", 11, byteArrayOf(10) + token)
            assertEquals(Event.IncomingConfirmed(11), event())
            assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
            assertNull(rig.module.control(), "sample $sample")
            assertCloses(ModuleClosure.REVOKED, rig)
            rig.stop()
            listOf(events, ready, sco, started, closures).forEach { it.clear() }
        }
        mayAnswer = { true }
        lateinit var rig: Rig
        val samples = AtomicLong()
        mayHangup = { if (samples.incrementAndGet() == 1L) rig.report(0); true }
        rig = open()
        rig.answer(22)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        assertNull(rig.module.control())
        assertCloses(ModuleClosure.REVOKED, rig)
    }

    @Test
    fun `the writer sees a report that the worker has had no time for`() {
        for (state in listOf<Byte>(1, 3)) {
            lateinit var rig: Rig
            var resume = {}
            mayAnswer = {
                if (Thread.currentThread().name == "Robby module writer") {
                    resume = rig.holdWorker()
                    rig.report(state)
                }
                true
            }
            rig = open()
            rig.ring(11)
            rig.module.send("ack", 11, byteArrayOf(10) + token)
            assertEquals(Event.IncomingConfirmed(11), event())
            assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
            if (state == 1.toByte()) assertContentEquals(token, rig.module.expect("answer", 11))
            else assertNull(rig.module.control(), "Another call is waiting")
            resume()
            if (state != 1.toByte()) assertCloses(ModuleClosure.REVOKED, rig)
            rig.stop()
            listOf(events, ready, sco, started, closures).forEach { it.clear() }
        }
    }

    /** From any thread of the link but the reader: `call`, which the reader has read and the worker has not seen. */
    private fun Rig.report(state: Byte, sco: Byte = 0) {
        val ring = if (state == 0.toByte()) ByteArray(4) else token
        module.send("call", 0, byteArrayOf(state) + ring + byteArrayOf(sco))
        await {
            toPhone.empty && Thread.getAllStackTraces().keys.filter { it.name == "Robby module reader" }
                .all { it.state != Thread.State.RUNNABLE && it.state != Thread.State.BLOCKED }
        }
    }

    @Test
    fun `a consent to CHECK that came in time stands, although the worker saw it late`() {
        val rig = open()
        rig.ring(11)
        val resume = rig.holdWorker()
        advance(1_999)
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        settle()
        advance(1)
        resume()
        assertEquals(Event.IncomingConfirmed(11), event())
        // ATA is another matter: the consent is two seconds old by now.
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        assertEquals(Event.GsmAnswerRejected(11), event())
        rig.expectSilence()
        assertStays(rig)
    }

    @Test
    fun `CHUP does not grow old in the queue`() {
        val rig = open()
        rig.answer(22)
        val resume = rig.holdWorker()
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        advance(2_500)
        resume()
        assertContentEquals(token, rig.module.expect("hangup", 22))
    }

    @Test
    fun `the first state that came in time makes the link ready, although the worker saw it late`() {
        for (hfpFirst in listOf(false, true)) {
            jump(100)
            val rig = Rig()
            rig.module.shake()
            assertEquals(true, awake.poll(2, TimeUnit.SECONDS))
            val resume = rig.holdWorker()
            advance(4_999)
            val reports = listOf("call" to ByteArray(6), "hfp" to byteArrayOf(1))
            (if (hfpFirst) reports.reversed() else reports).forEach { (type, body) -> rig.module.send(type, 0, body) }
            settle()
            advance(1)
            resume()
            assertEquals(true, ready.poll(2, TimeUnit.SECONDS), "hfp first: $hfpFirst")
            rig.stop()
            listOf(ready, awake, closures).forEach { it.clear() }
        }
    }

    @Test
    fun `the deadline is checked again after the owner's consent`() {
        mayAnswer = {
            time.addAndGet(101)
            true
        }
        val rig = open()
        rig.ring(11)
        rig.module.send("ack", 11, byteArrayOf(10, 0, 0, 0, 4)) // Another ring.
        assertNull(events.poll(50, TimeUnit.MILLISECONDS))
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(11), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 100)))
        assertEquals(Event.GsmAnswerRejected(11), event())
        rig.expectSilence()
    }

    @Test
    fun `a call that was already ringing or active cannot be taken over`() {
        for (state in 1..2) {
            val rig = Rig()
            rig.module.shake()
            rig.module.send("call", 0, byteArrayOf(state.toByte(), 0, 0, 0, 5, 0))
            rig.module.send("hfp", 0, byteArrayOf(1))
            assertEquals(true, ready.poll(2, TimeUnit.SECONDS))
            assertFalse(rig.link.bind(19))
            rig.module.send("call", 0, ByteArray(6))
            rig.ring(20, byteArrayOf(0, 0, 0, 6))
        }
    }

    @Test
    fun `a ring seen before the phone became idle cannot be bound to the next Android call`() {
        val rig = Rig()
        rig.module.shake()
        rig.module.send("call", 0, ByteArray(6))
        rig.module.send("call", 0, byteArrayOf(1, 0, 0, 0, 3, 0))
        // Readiness is an ordered barrier; no scenario has chosen the old ring.
        rig.module.send("hfp", 0, byteArrayOf(1))
        assertEquals(true, ready.poll(2, TimeUnit.SECONDS))
        val phoneIdle = time.incrementAndGet()
        assertFalse(rig.link.bind(22, phoneIdle))
        time.incrementAndGet()
        rig.module.send("call", 0, ByteArray(6))
        rig.module.send("call", 0, byteArrayOf(1, 0, 0, 0, 4, 0))
        await { rig.link.bind(22, phoneIdle) }
        assertTrue(rig.link.dispatch(Effect.CheckIncoming(22)))
        assertContentEquals(byteArrayOf(0, 0, 0, 4), rig.module.expect("check", 22))
    }

    @Test
    fun `check and ACK must prove ownership before a released attempt can hang up`() {
        lateinit var rig: Rig
        onEvent = {
            if (it == Event.GsmAnswered(21)) {
                check(rig.link.dispatch(Effect.HangUpGsm(21)))
                rig.link.release(21)
            }
            events.add(it)
        }
        rig = open()
        rig.ring(21)
        assertTrue(rig.link.bind(21))
        assertFalse(rig.link.bind(22))
        rig.module.send("ack", 21, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(21), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(21, time.get() + 1_000)))
        assertContentEquals(token, rig.module.expect("answer", 21))
        rig.module.send("ack", 21, byteArrayOf(5) + token)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
        rig.module.send("call", 0, byteArrayOf(2) + token + byteArrayOf(0))
        assertEquals(Event.GsmAnswered(21), event())
        assertContentEquals(token, rig.module.expect("hangup", 21))
        assertFalse(rig.link.bind(22))
    }

    // --- A late proof of the answer: 3.11 ----------------------------------------------------------------------------

    /** ATA has reached the module, and the bridge of the call is over before any reply. */
    private fun Rig.abandoned(id: Long) {
        ring(id)
        module.send("ack", id, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(id), event())
        assertTrue(link.dispatch(Effect.AnswerGsm(id, time.get() + 1_000)))
        assertContentEquals(token, module.expect("answer", id))
        link.release(id)
    }

    private fun Rig.reply(type: String, id: Long, code: Byte) = module.send(type, id, byteArrayOf(code) + token)

    private fun Rig.expectNoHangup(id: Long, case: String = "") {
        assertNull(events.poll(75, TimeUnit.MILLISECONDS), case)
        assertFalse(link.dispatch(Effect.HangUpGsm(id)), case)
        expectSilence()
    }

    private fun forget() = listOf(events, ready, awake, closures, sco).forEach { it.clear() }

    @Test
    fun `an answer proved within 5 s after the end of its bridge can be put down once and used for nothing else`() {
        for (activeFirst in listOf(false, true)) {
            val rig = open()
            rig.abandoned(11)
            advance(4_800)
            if (activeFirst) rig.report(2, sco = 1)
            rig.reply("ack", 11, 5)
            if (!activeFirst) rig.report(2, sco = 1)
            assertEquals(Event.GsmAnswered(11), event())
            val dialog = SipDialog("office", "dialog")
            for (effect in listOf(
                Effect.CheckIncoming(11), Effect.AnswerGsm(11, Long.MAX_VALUE), Effect.StartAudio(11, dialog), Effect.StopAudio(11),
            )) assertFalse(rig.link.dispatch(effect), "$effect")
            assertNull(sco.peek(), "No sound for a call without a bridge")
            assertFalse(rig.link.bind(12), "The same ring cannot start another bridge")

            assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
            assertContentEquals(token, rig.module.expect("hangup", 11))
            rig.reply("ack", 11, 5)
            repeat(2) { rig.reply("ack", 11, 6) }
            assertEquals(Event.GsmHungUp(11), event())
            rig.expectNoHangup(11)
            rig.report(0)
            assertNull(events.poll(75, TimeUnit.MILLISECONDS))
            assertStays(rig)
            rig.stop()
            forget()
        }
    }

    @Test
    fun `the 5 s count for both parts of the proof and for the hangup itself`() {
        for (case in listOf("in time", "reply late", "call late")) {
            jump(100)
            val rig = open()
            rig.abandoned(11)
            val resume = rig.holdWorker()
            advance(4_999)
            if (case != "reply late") rig.reply("ack", 11, 5) else rig.report(2, sco = 1)
            if (case == "in time") rig.report(2, sco = 1)
            settle()
            advance(1)
            if (case == "reply late") rig.reply("ack", 11, 5)
            if (case == "call late") rig.report(2, sco = 1)
            settle()
            resume()
            rig.module.expect("ping", 0)
            // The proof came in time and the worker saw it late: a proof, but no reason to be late as well.
            if (case == "in time") assertEquals(Event.GsmAnswered(11), event())
            rig.expectNoHangup(11, case)
            assertStays(rig)
            rig.stop()
            forget()
        }
    }

    /** The bridge is over, its ATA is proved, and the owner has asked to put GSM down. */
    private fun Rig.lateHangup(sco: Byte, after: Long = 0) {
        abandoned(11)
        advance(after)
        report(2, sco)
        reply("ack", 11, 5)
        assertEquals(Event.GsmAnswered(11), event())
        assertTrue(link.dispatch(Effect.HangUpGsm(11, late = true)))
    }

    @Test
    fun `a late hangup waits for the first SCO and goes once`() {
        val rig = open()
        rig.lateHangup(sco = 0)
        advance(4_999)
        rig.expectSilence()
        rig.report(2, sco = 1)
        assertContentEquals(token, rig.module.expect("hangup", 11))
        rig.report(2, sco = 0)
        rig.report(2, sco = 1)
        rig.expectNoHangup(11)
        assertStays(rig)
    }

    @Test
    fun `SCO after 5 s is too late and nobody waits for it any longer`() = runBlocking {
        val rig = open()
        rig.lateHangup(sco = 0)
        val drain = async(Dispatchers.Default) { rig.link.awaitGsmDrain() }
        delay(60)
        assertFalse(drain.isCompleted)
        advance(5_000)
        rig.module.expect("ping", 0)
        withTimeout(2_000) { drain.await() }
        rig.report(2, sco = 1)
        rig.expectNoHangup(11)
        assertStays(rig)
    }

    @Test
    fun `SCO that has gone takes the right away for good`() {
        for (case in listOf("before the proof", "before the request", "before the end of the bridge")) {
            val rig = open()
            rig.ring(11)
            rig.reply("ack", 11, 10)
            assertEquals(Event.IncomingConfirmed(11), event())
            assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
            rig.module.expect("answer", 11)
            if (case != "before the end of the bridge") rig.link.release(11)
            rig.report(2, sco = 1)
            if (case == "before the request") {
                rig.reply("ack", 11, 5)
                assertEquals(Event.GsmAnswered(11), event())
            }
            rig.report(2, sco = 0) // The owner of the phone has taken the sound.
            settle()
            rig.link.release(11)
            if (case != "before the request") {
                rig.reply("ack", 11, 5)
                assertEquals(Event.GsmAnswered(11), event())
            }
            rig.report(2, sco = 1)
            settle()
            rig.expectNoHangup(11, case)
            assertStays(rig)
            rig.stop()
            forget()
        }
    }

    @Test
    fun `SCO of the ringing tone is not the sound of the call`() {
        val rig = open()
        rig.abandoned(11)
        rig.report(1, sco = 1)
        rig.report(2, sco = 0)
        rig.reply("ack", 11, 5)
        assertEquals(Event.GsmAnswered(11), event())
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11, late = true)))
        rig.expectSilence()
        rig.report(2, sco = 1)
        assertContentEquals(token, rig.module.expect("hangup", 11))
    }

    @Test
    fun `a late hangup that waits for the writer until the 5 s are over is not sent`() {
        val rig = open()
        rig.abandoned(11)
        advance(3_600)
        rig.report(2, sco = 1)
        rig.reply("ack", 11, 5)
        assertEquals(Event.GsmAnswered(11), event())
        rig.toModule.held = true
        rig.module.sendSound(99, 0, ByteArray(160))
        advance(100)
        rig.toModule.awaitWork() // A confirmation of that sound.
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11, late = true)))
        advance(1_300)
        rig.toModule.held = false
        assertEquals(0x81, assertNotNull(rig.module.next()).type)
        rig.module.expect("ping", 0)
        rig.expectNoHangup(11)
        assertStays(rig)
    }

    @Test
    fun `the writer does not let a late hangup go after 5 s`() {
        for (goes in listOf(true, false)) {
            val case = if (goes) "in time" else "too late"
            jump(100)
            lateinit var rig: Rig
            mayHangup = {
                if (Thread.currentThread().name == "Robby module writer") time.addAndGet(if (goes) 999 else 1_000)
                true
            }
            rig = open()
            rig.lateHangup(sco = 1, after = 4_000)
            if (goes) assertContentEquals(token, rig.module.expect("hangup", 11), case)
            else assertNull(rig.module.control(), case)
            if (!goes) assertCloses(ModuleClosure.REVOKED, rig)
            mayHangup = { true }
            rig.stop()
            listOf(started, closures).forEach { it.clear() }
            forget()
        }
    }

    @Test
    fun `SCO that goes before the writer lets a hangup go takes it away at no cost to the channel`() {
        val cases = listOf("worker", "writer, unread", "writer, applied", "writer, back, unread", "writer, back, applied")
        for (late in listOf(false, true)) for (case in cases) {
            jump(100)
            lateinit var rig: Rig
            var resume = {}
            val asked = CountDownLatch(1)
            mayHangup = {
                val writer = Thread.currentThread().name == "Robby module writer"
                if (writer == "writer" in case && asked.count > 0) {
                    if ("unread" in case) resume = rig.holdWorker()
                    rig.report(2, sco = 0)
                    if ("back" in case) rig.report(2, sco = 1)
                    if ("applied" in case) rig.awaitIdleWorker()
                    asked.countDown()
                }
                true
            }
            rig = open()
            if (late) rig.lateHangup(sco = 1, after = 4_000) else {
                rig.answer(11)
                assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
                rig.link.release(11)
            }
            assertTrue(asked.await(2, TimeUnit.SECONDS), "late $late, $case")
            resume()
            rig.expectSilence()
            assertEquals(Event.SoundTaken(11).takeUnless { late }, events.poll(if (late) 75 else 2_000, TimeUnit.MILLISECONDS), case)
            assertNull(events.poll(), case)
            assertStays(rig)

            time.addAndGet(10) // Whoever has called hangs up: that is the order of Android.
            rig.report(0)
            assertEquals(Event.GsmEnded(11).takeUnless { late }, events.poll(if (late) 75 else 2_000, TimeUnit.MILLISECONDS), case)
            rig.ring(12, byteArrayOf(0, 0, 0, 9)) // There is no hole in the numbers of the lines.
            assertStays(rig)
            mayHangup = { true }
            rig.stop()
            listOf(started, closures).forEach { it.clear() }
            forget()
        }
    }

    @Test
    fun `SCO that goes once the writer has let a hangup go takes nothing back`() {
        for (applied in listOf(false, true)) {
            var resume = {}
            val rig = open()
            rig.answer(11)
            settle()
            rig.beforeWrite = {
                rig.beforeWrite = null
                if (!applied) resume = rig.holdWorker()
                rig.report(2, sco = 0)
                if (applied) rig.awaitIdleWorker()
            }
            assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
            rig.link.release(11)
            assertContentEquals(token, rig.module.expect("hangup", 11))
            resume()
            rig.reply("ack", 11, 6)
            rig.report(0)
            assertNull(events.poll(75, TimeUnit.MILLISECONDS), "applied $applied")
            rig.ring(12, byteArrayOf(0, 0, 0, 9))
            assertStays(rig)
            rig.stop()
            listOf(started, closures).forEach { it.clear() }
            forget()
        }
    }

    @Test
    fun `an ordinary hangup goes the way of the phone - ack, no SCO after 800 ms, the end, the next call`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(1)
        assertTrue(rig.link.dispatch(Effect.StopAudio(22)))
        repeat(2) { assertTrue(rig.link.dispatch(Effect.HangUpGsm(22))) } // It goes once.
        rig.link.release(22)
        rig.module.expect("audio_stop", 22)
        rig.reply("ack", 22, 8)
        assertContentEquals(token, rig.module.expect("hangup", 22))
        rig.reply("ack", 22, 6)
        advance(800)
        rig.report(2, sco = 0)
        advance(10)
        rig.report(0)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
        listOf(sco, started).forEach { it.clear() }
        rig.talk(23, byteArrayOf(0, 0, 0, 9))
        assertStays(rig)
    }

    @Test
    fun `a hangup stops the sound and lets none begin`() {
        val rig = open()
        rig.talk(22)
        rig.sounds(1)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        rig.module.expect("hangup", 22)
        assertEquals(22L to false, started.poll(2, TimeUnit.SECONDS))
        rig.report(0)
        assertEquals(Event.GsmEnded(22), event())
        rig.link.release(22)

        rig.ring(23, byteArrayOf(0, 0, 0, 9))
        val ring = byteArrayOf(0, 0, 0, 9)
        rig.module.send("ack", 23, byteArrayOf(10) + ring)
        assertEquals(Event.IncomingConfirmed(23), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(23, time.get() + 1_000)))
        rig.module.expect("answer", 23)
        rig.module.send("call", 0, byteArrayOf(2) + ring + byteArrayOf(1))
        rig.module.send("ack", 23, byteArrayOf(5) + ring)
        assertEquals(Event.GsmAnswered(23), event())
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(23)))
        assertContentEquals(ring, rig.module.expect("hangup", 23))
        assertTrue(rig.link.dispatch(Effect.StartAudio(23, SipDialog("office", "dialog"))))
        rig.expectSilence()
    }

    @Test
    fun `a report of an active call that is cut short ends the channel as bad data`() {
        for (size in 1..5) {
            val rig = open()
            rig.module.send("call", 0, (byteArrayOf(2) + token).copyOf(size))
            assertCloses(ModuleClosure.BAD_DATA, rig)
            rig.stop()
            forget()
        }
    }

    @Test
    fun `the right to a prepared hangup ends with the first report read or applied and does not come back with SCO`() {
        for (read in listOf(true, false)) rightToHangUp(read)
    }

    private fun rightToHangUp(read: Boolean) {
        val calls = ModuleCalls({ true }, time::get, 1)
        // Its constructor is internal to :core.
        fun frame(type: ModuleControlType, sid: Long, body: ByteArray) =
            ModuleControlFrame::class.java.constructors.single().newInstance(type, sid, 0L, body) as ModuleControlFrame
        fun report(value: Byte, sco: Byte) =
            frame(ModuleControlType.CALL, 0, byteArrayOf(value) + (if (value == 0.toByte()) ByteArray(4) else token) + byteArrayOf(sco))
        fun state(value: Byte, sco: Byte = 0) = calls.state(report(value, sco), time.get())
        fun prepare(effect: Effect): ModuleCalls.Command {
            lateinit var pending: ModuleCalls.Pending
            assertTrue(calls.enqueue(effect) { pending = it; true })
            return assertNotNull(calls.prepare(pending, true).command)
        }
        state(0)
        state(1)
        assertTrue(calls.bind(11, Long.MIN_VALUE))
        prepare(Effect.CheckIncoming(11))
        calls.reply(frame(ModuleControlType.ACK, 11, byteArrayOf(10) + token), time.get())
        prepare(Effect.AnswerGsm(11, time.get() + 1_000))
        state(2, sco = 1)
        assertEquals(Event.GsmAnswered(11), calls.reply(frame(ModuleControlType.ACK, 11, byteArrayOf(5) + token), time.get()).event)
        val command = prepare(Effect.HangUpGsm(11))
        calls.release(11)
        assertTrue(calls.canWrite(command))
        if (read) {
            calls.heard(report(2, sco = 0))
            assertFalse(calls.hangupLeaves(command))
        }
        assertEquals(Event.SoundTaken(11), state(2, sco = 0))
        assertFalse(calls.canWrite(command))
        assertNull(state(2, sco = 1))
        assertFalse(calls.canWrite(command))
    }

    @Test
    fun `SCO that leaves our own conversation is told once and takes the right to hang up away for good`() = runBlocking {
        val rig = open()
        rig.answer(11)
        rig.report(2, sco = 0)
        assertEquals(Event.SoundTaken(11), event())
        assertEquals(11L to false, sco.poll(2, TimeUnit.SECONDS))
        advance(200)
        rig.report(2, sco = 1)
        rig.report(2, sco = 0)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
        withTimeout(1_000) { rig.link.awaitGsmDrain() }
        rig.report(2, sco = 1)
        rig.link.release(11)
        rig.expectNoHangup(11)
        assertStays(rig)
    }

    @Test
    fun `an ordinary hangup that has not left yet when SCO goes is dropped`() {
        val rig = open()
        rig.answer(11)
        val resume = rig.holdWorker()
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
        rig.link.release(11)
        rig.report(2, sco = 0)
        resume()
        assertEquals(Event.SoundTaken(11), event())
        rig.expectNoHangup(11)
        assertStays(rig)
    }

    @Test
    fun `SCO that goes because of our own hangup has not been taken by anyone`() {
        val rig = open()
        rig.answer(11)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
        assertContentEquals(token, rig.module.expect("hangup", 11))
        rig.report(2, sco = 0)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
        rig.report(0)
        assertEquals(Event.GsmEnded(11), event())
    }

    @Test
    fun `the end of the call within a second after its SCO is told even when the bridge is over`() {
        for ((after, told) in listOf(0L to true, 999L to true, 1_000L to false)) {
            val rig = open()
            rig.answer(11)
            rig.report(2, sco = 0)
            assertEquals(Event.SoundTaken(11), event())
            rig.link.release(11)
            advance(after)
            rig.report(0)
            assertEquals(Event.GsmEnded(11).takeIf { told }, events.poll(if (told) 2_000 else 75, TimeUnit.MILLISECONDS), "after $after")
            rig.stop()
            forget()
        }
    }

    @Test
    fun `a late hangup asked for before the call is let go is bound by the same rules`() {
        val rig = open()
        rig.ring(11)
        rig.reply("ack", 11, 10)
        assertEquals(Event.IncomingConfirmed(11), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        rig.module.expect("answer", 11)
        rig.report(2, sco = 0)
        rig.reply("ack", 11, 5)
        assertEquals(Event.GsmAnswered(11), event())
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11, late = true)))
        rig.expectSilence()
        advance(4_000)
        rig.link.release(11) // It does not begin the 5 s anew.
        advance(1_000)
        rig.module.expect("ping", 0)
        rig.report(2, sco = 1)
        rig.expectNoHangup(11)
    }

    @Test
    fun `a late hangup is confirmed by its ack only, before or after the end of the call`() {
        val rig = open()
        rig.lateHangup(sco = 1)
        rig.module.expect("hangup", 11)
        rig.report(0)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
        val next = byteArrayOf(0, 0, 0, 9)
        rig.ring(12, next)
        rig.module.send("ack", 12, byteArrayOf(6) + token)
        rig.module.send("ack", 11, byteArrayOf(6) + next)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
        rig.reply("ack", 11, 6)
        assertEquals(Event.GsmHungUp(11), event())
    }

    @Test
    fun `a refusal after the end of the call leaves nothing to check`() {
        val rig = open()
        rig.lateHangup(sco = 1)
        rig.module.expect("hangup", 11)
        rig.report(0)
        rig.reply("error", 11, 6)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a refusal with a second call around is told`() {
        val rig = open()
        rig.lateHangup(sco = 1)
        rig.module.expect("hangup", 11)
        rig.report(3, sco = 1)
        rig.reply("error", 11, 6)
        assertEquals(Event.GsmHangupRefused(11), event())
    }

    @Test
    fun `an ordinary hangup that the module refuses is not repeated and costs nothing else`() {
        val rig = open()
        rig.answer(22)
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(22)))
        rig.module.expect("hangup", 22)
        repeat(2) { rig.reply("error", 22, 6) }
        assertEquals(Event.GsmHangupRefused(22), event())
        rig.report(2, sco = 1)
        rig.expectSilence()
        assertNull(events.peek())
        assertStays(rig)
        assertTrue(rig.link.isReady)
    }

    @Test
    fun `nothing is put down after a refusal, the end of the call, another call or a local answer`() {
        val other = byteArrayOf(0, 0, 0, 9)
        val cases = mapOf<String, Rig.() -> Unit>(
            "refused" to {
                reply("error", 11, 5)
                assertEquals(Event.GsmAnswerRejected(11), event())
            },
            "ended" to { report(0) },
            "waiting" to { report(3) },
            "outgoing" to { report(4) },
            "another ring" to { module.send("call", 0, byteArrayOf(1) + other + byteArrayOf(0)) },
            "another call" to { module.send("call", 0, byteArrayOf(2) + other + byteArrayOf(0)) },
        )
        for ((case, happen) in cases) {
            val rig = open()
            rig.abandoned(11)
            rig.happen()
            rig.report(2, sco = 1)
            rig.reply("ack", 11, 5)
            rig.expectNoHangup(11, case)
            assertStays(rig)
            rig.stop()
            forget()
        }
    }

    @Test
    fun `the end of the call or a second one takes the right away even after the proof`() {
        for (state in listOf<Byte>(0, 1, 3, 4)) {
            val rig = open()
            rig.abandoned(11)
            rig.reply("ack", 11, 5)
            rig.report(2, sco = 1)
            assertEquals(Event.GsmAnswered(11), event())
            rig.report(state, sco = 1)
            rig.expectNoHangup(11, "state $state")
            rig.stop()
            forget()
        }
    }

    @Test
    fun `a proof that waited for the owner until the bridge had ended counts as well`() {
        val rig = open()
        rig.ring(11)
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(11), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        rig.module.expect("answer", 11)
        rig.reply("ack", 11, 5)
        rig.report(2, sco = 1)
        assertEquals(Event.GsmAnswered(11), event())
        rig.link.release(11) // The owner's queue had the timeout before the proof.
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(11)))
        assertContentEquals(token, rig.module.expect("hangup", 11))
        rig.expectNoHangup(11)
    }

    @Test
    fun `a proof just before the end of the bridge gives 5 s from that end`() {
        val rig = open()
        rig.ring(11)
        rig.reply("ack", 11, 10)
        assertEquals(Event.IncomingConfirmed(11), event())
        assertTrue(rig.link.dispatch(Effect.AnswerGsm(11, time.get() + 1_000)))
        rig.module.expect("answer", 11)
        rig.report(2, sco = 1)
        rig.reply("ack", 11, 5)
        assertEquals(Event.GsmAnswered(11), event())
        rig.link.release(11)
        advance(5_000)
        rig.module.expect("ping", 0)
        rig.expectNoHangup(11)
    }

    @Test
    fun `without ATA no reply proves anything`() {
        val rig = open()
        rig.ring(11)
        rig.module.send("ack", 11, byteArrayOf(10) + token)
        assertEquals(Event.IncomingConfirmed(11), event())
        rig.link.release(11)
        rig.reply("ack", 11, 5)
        rig.report(2, sco = 1) // Somebody has picked up the phone.
        rig.expectNoHangup(11)
    }

    @Test
    fun `a late proof of the previous call does not touch the next one`() {
        val rig = open()
        rig.abandoned(11)
        rig.report(0)
        val next = byteArrayOf(0, 0, 0, 9)
        rig.ring(12, next)
        rig.reply("ack", 11, 5)
        rig.expectNoHangup(11)
        rig.module.send("ack", 12, byteArrayOf(10) + next)
        assertEquals(Event.IncomingConfirmed(12), event(), "And the next call goes on")
        assertTrue(rig.link.dispatch(Effect.HangUpGsm(12)))
        rig.expectSilence() // Nobody has proved yet that the bridge has answered it.
    }

    @Test
    fun `the right does not pass to another channel`() {
        val rig = open()
        rig.abandoned(11)
        rig.stop()
        assertFalse(rig.link.dispatch(Effect.HangUpGsm(11)))
        forget()
        val next = open()
        next.report(2, sco = 1)
        next.reply("ack", 11, 5)
        next.expectNoHangup(11)
        assertStays(next)
    }

    @Test
    fun `a late hangup that the module has refused is not repeated`() {
        val rig = open()
        rig.lateHangup(sco = 1)
        rig.module.expect("hangup", 11)
        rig.reply("error", 11, 6)
        assertEquals(Event.GsmHangupRefused(11), event())
        rig.expectNoHangup(11)
        rig.reply("ack", 11, 6)
        rig.report(0)
        assertNull(events.poll(75, TimeUnit.MILLISECONDS))
        assertStays(rig)
    }

    private fun advance(millis: Long) = jump(time.get() + millis)

    private fun jump(to: Long) {
        settle()
        time.set(to)
    }

    /** Every thread has done whatever it can at this time, so moving the clock does not catch one in the middle of it. */
    private fun settle() {
        fun awaitIo() = await {
            rigs.all { it.toPhone.empty } && Thread.getAllStackTraces().keys
                .filter { it.name == "Robby module reader" || it.name == "Robby module writer" }
                .all { it.state != Thread.State.RUNNABLE && it.state != Thread.State.BLOCKED }
        }
        awaitIo()
        rigs.forEach { it.awaitIdleWorker() }
        awaitIo()
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "Timed out waiting for the link")
            Thread.sleep(2)
        }
    }
}
