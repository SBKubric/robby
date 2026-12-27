package com.sbkubric.robby.applets.module

import com.sbkubric.robby.applets.bridge.BridgeUpdates
import com.sbkubric.robby.applets.bridge.CallRuntime
import com.sbkubric.robby.applets.bridge.CallSettings
import com.sbkubric.robby.applets.bridge.CallStatus
import com.sbkubric.robby.applets.bridge.RunningBridge
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.engine.Event
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Entry
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The update over the link's real threads, against a module written from the contract. */
class FirmwareLinkTest {
    private val time = AtomicLong(100)
    private val entries = CopyOnWriteArrayList<Entry>()
    private val compatibility = ModuleCompatibility.parse(FirmwareFiles.compatibility)
    private val new = FirmwareFiles("0.2.0-rc2")
    private val old = FirmwareFiles("0.2.0-rc1")
    private val updates = FirmwareUpdate({ compatibility }, entries::add).apply { offer(new.image); serving(true) }
    private val token = byteArrayOf(0, 0, 0, 8)
    private val rigs = mutableListOf<Rig>()

    /** Wired as in [ModuleAdapter]. */
    private inner class Rig(
        extended: Boolean = true, updates: FirmwareUpdate = this.updates, mayUpdate: () -> Boolean = { true }, calm: () -> Boolean = { true },
    ) {
        val toModule = BytePipe().apply { timeoutMillis = 2_000 }
        val toPhone = BytePipe()
        val module = ContractModule(toModule.input, toPhone.output)
        /** From the next ping on the link's worker is stuck in a callback, until the test is over. */
        @Volatile var stuck = false
        val stuckNow = CountDownLatch(1)
        val unstick = CountDownLatch(1)
        /** Nothing that comes reaches the reader before it is opened, not even the end of the transport. */
        @Volatile var gate = CountDownLatch(0)
        private val input = object : InputStream() {
            override fun read() = error("The link reads in pieces")
            override fun read(target: ByteArray, offset: Int, length: Int): Int =
                toPhone.input.read(target, offset, length).also { gate.await() }
        }
        private val closures = LinkedBlockingQueue<ModuleClosure>()
        /** The reader stops right after it has noted when a record came. */
        @Volatile var noted: CountDownLatch? = null
        val goOn = CountDownLatch(1)
        private fun clock(): Long = time.get().also {
            val stop = noted
            if (stop != null && Thread.currentThread().name == "Robby module reader") {
                stop.countDown()
                goOn.await()
            }
        }
        val life: ChannelLife = ChannelLife { link.transportClosed() }
        val link: ModuleLink = ModuleLink(
            input, toModule.output, life::closeTransport, clock = ::clock, onReady = {}, mayAnswer = { true },
            onClosed = { closures.add(it) }, window = 9, maxWaitMillis = 5,
            firmware = updates.open("module", extended, time.get()) { link.updateExpired() },
            phoneCalm = calm, mayUpdate = mayUpdate,
            keepAwake = { on ->
                if (on && stuck) {
                    stuckNow.countDown()
                    unstick.await()
                }
            },
        )
        private val worker = thread(isDaemon = true) {
            life.open({ toModule.close(); toPhone.close() }, probe = {}, connect = {})
            link.serve()
        }

        init {
            rigs += this
            module.shake(flags = if (extended) 0x89 else 9)
            module.send("hfp", 0, byteArrayOf(1))
        }

        fun idle() = apply { module.send("call", 0, ByteArray(6)) }
        fun ring() = module.send("call", 0, byteArrayOf(1) + token + byteArrayOf(0))
        fun name(running: FirmwareFiles) = apply {
            assertContentEquals(byteArrayOf(), module.expect("fw_query", 0))
            module.send("fw_info", 0, running.info)
        }
        fun say(phase: Int, code: Int = 0, next: Int = 0, id: Int = 1) =
            module.send("fw_status", 0, ByteBuffer.allocate(10).putInt(id).put(phase.toByte()).put(code.toByte()).putInt(next).array())

        fun begin(id: Int = 1) = apply {
            val body = module.expect("fw_begin", 0)
            val version = new.version.toByteArray()
            assertContentEquals(ByteBuffer.allocate(8).putInt(id).putInt(new.file.size).array() + new.sha.hexToByteArray() + version.size.toByte() + version, body)
        }

        fun closed(): ModuleClosure? = closures.poll(2, TimeUnit.SECONDS)
        fun quiet() = assertNull(runCatching { toModule.timeoutMillis = 100; module.next() }.getOrNull()).also { toModule.timeoutMillis = 2_000 }
        fun stop() {
            unstick.countDown()
            gate.countDown()
            goOn.countDown()
            link.close()
            worker.join(2_000)
        }

        /** The worker hangs at the next ping, which it has just handed over. */
        fun hang() {
            stuck = true
            time.addAndGet(5_000)
            module.expect("ping", 0)
            assertTrue(stuckNow.await(2, TimeUnit.SECONDS))
        }

        fun transfer(from: Int = 0) = apply {
            for (offset in from until new.file.size step 512) {
                module.expect("fw_data", 0)
                say(2, next = minOf(offset + 512, new.file.size))
            }
            module.expect("fw_end", 0)
        }
    }

    @AfterTest
    fun stopAll() = rigs.forEach { it.stop() }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "Timed out waiting for the link")
            Thread.sleep(2)
        }
    }

    @Test
    fun `the module gets the very file and the next channel proves it`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        val written = ByteArrayOutputStream()
        while (written.size() < new.file.size) {
            val block = ByteBuffer.wrap(rig.module.expect("fw_data", 0))
            assertEquals(listOf(1, written.size()), listOf(block.int, block.int))
            written.write(block.array(), 8, block.remaining())
            rig.say(2, next = written.size())
        }
        assertContentEquals(new.file, written.toByteArray())
        assertContentEquals(byteArrayOf(0, 0, 0, 1), rig.module.expect("fw_end", 0))
        rig.say(3, next = new.file.size)
        await { entries.last().text.startsWith("Образ") }
        rig.toPhone.close()
        assertEquals(ModuleClosure.CLOSED, rig.closed())
        val next = Rig().idle().name(new)
        await { entries.last() == Entry(1, RunStatus.DONE, "Прошивка модуля обновлена: 0.2.0-rc2.") }
        next.quiet()
        assertEquals(setOf<Long?>(1), entries.map { it.attempt }.toSet())
    }

    @Test
    fun `a channel without the bit is the channel of today`() {
        val rig = Rig(extended = false).idle()
        rig.quiet()
        rig.module.send("fw_info", 0, old.info)
        assertEquals(ModuleClosure.BAD_DATA, rig.closed())
    }

    @Test
    fun `an answer that nobody has asked for closes the channel`() {
        val rig = Rig().idle().name(new)
        rig.module.send("fw_info", 0, new.info)
        assertEquals(ModuleClosure.UPDATE, rig.closed())
        val status = Rig().idle().name(new)
        status.say(1)
        assertEquals(ModuleClosure.UPDATE, status.closed())
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `the bridge does not wait for the module's identity`() {
        val rig = Rig().idle()
        rig.module.expect("fw_query", 0)
        rig.ring()
        await { rig.link.bind(7) }
        assertTrue(rig.link.dispatch(Effect.CheckIncoming(7)))
        assertContentEquals(token, rig.module.expect("check", 7))
    }

    @Test
    fun `an update waits until the module has no call and no sound`() {
        val rig = Rig()
        rig.module.send("call", 0, byteArrayOf(2, 0, 0, 0, 0, 1))
        rig.name(old)
        rig.quiet()
        rig.module.send("call", 0, byteArrayOf(0, 0, 0, 0, 0, 1))
        rig.quiet()
        rig.idle()
        rig.begin()
    }

    @Test
    fun `a call at the writer's last look leaves no trace of fw_begin`() {
        val refused = AtomicBoolean()
        val rig = Rig(calm = {
            if (Thread.currentThread().name == "Robby module writer") refused.set(true)
            !refused.get() // The call goes on, so the worker sees it as well from now on.
        }).idle().name(old)
        await { refused.get() }
        rig.quiet()
        time.addAndGet(5_000)
        assertContentEquals(byteArrayOf(), rig.module.expect("ping", 0), "Its number is the next one")
        assertEquals(Turn.GRANTED, updates.bridge(1))
        rig.toPhone.close()
        rig.closed()
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `after CALL_BUSY the bridge goes on with the same token`() {
        val rig = Rig().idle().name(old).begin()
        updates.phone(CallState.RINGING)
        assertEquals(Turn.WAIT, updates.bridge(7))
        rig.ring()
        rig.say(0x7f, code = 1)
        await { updates.bridge(7) == Turn.GRANTED }
        assertTrue(rig.link.bind(7))
        assertTrue(rig.link.dispatch(Effect.CheckIncoming(7)))
        assertContentEquals(token, rig.module.expect("check", 7))
        assertEquals(emptyList(), entries)
        updates.bridgeOver(7)
        updates.phone(CallState.IDLE)
        rig.idle()
        rig.begin(id = 2)
    }

    @Test
    fun `ringing does not stop a transfer and pings go on between the blocks`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.module.expect("fw_data", 0)
        rig.ring()
        time.addAndGet(5_000)
        rig.module.expect("ping", 0)
        rig.say(2, next = 512)
        rig.module.expect("fw_data", 0)
        assertEquals(Turn.SUPPRESSED, updates.bridge(7))
    }

    @Test
    fun `the phone closes after a refusal at once, but leaves it to the module after a wrong order`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(0x7f, code = 4)
        assertEquals(ModuleClosure.UPDATE, rig.closed())
        assertEquals("Обновление прошивки модуля прервано: образ недопустим.", entries.last().text)
        time.addAndGet(5_000)
        val ordered = Rig().idle().name(old).begin()
        ordered.say(0x7f, code = 5)
        await { entries.size == 2 }
        ordered.quiet()
        ordered.toPhone.close()
        assertEquals(ModuleClosure.CLOSED, ordered.closed())
        assertEquals(2, entries.size)
    }

    @Test
    fun `a status that makes no sense is an answer out of order`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(0x7f, code = 0)
        assertEquals(ModuleClosure.UPDATE, rig.closed())
        assertEquals("Обновление прошивки модуля прервано: нарушен порядок передачи.", entries.single().text)
    }

    @Test
    fun `a module that falls silent in the middle is given up`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.module.expect("fw_data", 0)
        time.addAndGet(10_000)
        assertEquals(ModuleClosure.UPDATE, rig.closed())
        assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.last().text)
    }

    // --- The end of the bridge ---------------------------------------------------------------------------------------

    private val view = MutableStateFlow(FirmwareUpdate.View())
    private val published = FirmwareUpdate({ compatibility }, entries::add, { view.value = it }).apply { offer(new.image) }

    @Test
    fun `a bridge that is switched off at the writer's last look begins no update`() {
        val ends = mapOf<String, (AtomicBoolean, BridgeUpdates) -> Unit>(
            "other settings" to { configured, _ -> configured.set(false) }, "the service or the stand" to { _, bridge -> bridge.retire() },
        )
        for ((case, end) in ends) {
            val configured = AtomicBoolean(true)
            val bridge = BridgeUpdates(updates, view, configured::get).apply { start() }
            val asked = CountDownLatch(1)
            val answer = CountDownLatch(1)
            val rig = Rig(mayUpdate = bridge::mayBegin, calm = {
                if (Thread.currentThread().name == "Robby module writer") {
                    asked.countDown()
                    answer.await(2, TimeUnit.SECONDS)
                }
                true
            }).idle().name(old)
            assertTrue(asked.await(2, TimeUnit.SECONDS), case)
            end(configured, bridge) // The channel is still open: the bridge has a call to put down first.
            answer.countDown()
            rig.quiet()
            assertFalse(updates.transferring(), case)
            assertEquals(Turn.GRANTED, updates.bridge(7), case)
            updates.bridgeOver(7)
            rig.stop()
            assertEquals(emptyList(), entries, case)
        }
    }

    @Test
    fun `what the module has accepted goes on to its end before a retired bridge lets the channel go`() = runBlocking {
        val updates = published
        val bridge = BridgeUpdates(updates, view) { true }.apply { start() }
        bridge.awaitTransfer() // Nothing to wait for.
        val rig = Rig(updates = updates, mayUpdate = bridge::mayBegin).idle().name(old).begin()
        bridge.retire() // Before the module has answered.
        val left = async(Dispatchers.Default) { bridge.awaitTransfer() }
        rig.say(1)
        assertNull(withTimeoutOrNull(100) { left.await() })
        updates.phone(CallState.RINGING)
        updates.phone(CallState.IDLE)
        rig.transfer()
        assertNull(withTimeoutOrNull(100) { left.await() }, "The module is still checking the image")
        rig.say(3, next = new.file.size)
        withTimeout(2_000) { left.await() }
        assertEquals("Образ прошивки модуля принят. Ожидается перезапуск модуля.", entries.last().text)
        assertTrue(entries.none { it.status == RunStatus.SKIPPED }, "There was no bridge to miss the call")
        assertFalse(bridge.mayBegin())
    }

    @Test
    fun `an adapter that is running before its bridge is registered begins no update until then`() = runBlocking {
        val ends = mapOf<String, suspend (CallRuntime) -> Unit>("stop" to { it.stop() }, "hold" to { it.hold("стенд") }, "nothing" to {})
        for ((case, end) in ends) {
            val scope = CoroutineScope(Dispatchers.Default)
            val ended = CompletableDeferred<Unit>()
            val opened = CompletableDeferred<Rig>()
            val settings = MutableStateFlow<CallSettings?>(CallSettings(enabled = true))
            val runtime = CallRuntime(scope, settings, MutableStateFlow(CallStatus())) { config, _ ->
                val bridge = BridgeUpdates(updates, view) { settings.value === config } // As in ServerBridge.
                val rig = Rig(mayUpdate = bridge::mayBegin).idle().name(old)
                opened.complete(rig)
                withContext(NonCancellable) { ended.await() } // Not registered yet.
                object : RunningBridge {
                    override fun tryStart(event: Event, run: Run) = LiveStart.Accepted
                    override fun cancel(scenarioId: String?) = Unit
                    override fun serve() = bridge.start()
                    override fun retire() = bridge.retire()
                    override suspend fun close() = bridge.retire()
                }
            }
            runtime.start()
            val rig = opened.await()
            rig.quiet()
            val ending = launch(Dispatchers.Default) { end(runtime) }
            if (case == "hold") delay(50) else ending.join() // hold() waits for the bridge to be closed.
            rig.quiet()
            ended.complete(Unit)
            ending.join()
            if (case == "nothing") rig.begin() else rig.quiet()
            assertEquals(case == "nothing", updates.transferring(), case)
            runtime.stop()
            rig.stop()
            scope.cancel()
        }
    }

    // --- Threads that hang -------------------------------------------------------------------------------------------

    /** After READY its worker hangs, and nothing but the process's own timer notices that the time is over. */
    private fun outOfTime(hang: (Rig) -> Unit) {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.module.expect("fw_data", 0)
        hang(rig)
        time.addAndGet(5_000)
        assertFalse(rig.life.transportClosed)
        updates.tick(time.get())
        await { rig.life.transportClosed && updates.bridge(8) == Turn.GRANTED }
        updates.bridgeOver(8)
        assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.last().text)
        assertEquals(ModuleClosure.UPDATE, rig.link.closure)
        assertNull(rig.closed(), "Its worker still hangs")
        assertEquals(ChannelLife.End.ABANDONED, rig.life.finish(0, limitMillis = 0), "The adapter does not wait for it")
        time.addAndGet(5_000)
        Rig().idle().name(old).begin()
    }

    @Test
    fun `a deadline closes the transport under a hanging read, and the next channel opens`() = outOfTime { it.hang() }

    @Test
    fun `a deadline closes the transport under a hanging write, and the next channel opens`() = outOfTime { rig ->
        rig.toModule.held = true
        rig.stuck = true
        time.addAndGet(5_000)
        rig.toModule.awaitWork()
        assertTrue(rig.stuckNow.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `an answer that came a millisecond before its deadline counts although the reader is held up`() {
        for (early in listOf(1L, 0L)) {
            entries.clear()
            val rig = Rig().idle().name(old).begin()
            rig.hang() // So that nobody but the timer and the reader looks at the clock.
            val reads = CountDownLatch(1)
            rig.noted = reads
            time.addAndGet(5_000 - early)
            rig.say(1)
            assertTrue(reads.await(2, TimeUnit.SECONDS))
            time.addAndGet(3_000)
            val timer = thread(isDaemon = true) { updates.tick(time.get()) }
            timer.join(200)
            rig.noted = null
            rig.goOn.countDown()
            timer.join(2_000)
            await { entries.isNotEmpty() }
            val expected = if (early > 0) "Начато обновление прошивки модуля: 0.2.0-rc1 → 0.2.0-rc2." else "Обновление прошивки модуля прервано: истёк срок передачи."
            assertEquals(expected, entries.first().text)
            rig.stop()
            await { updates.bridge(8) == Turn.GRANTED }
            updates.bridgeOver(8)
            time.addAndGet(5_000)
        }
    }

    @Test
    fun `the line is free soon after the transport is closed although the worker hangs`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.module.expect("fw_data", 0)
        rig.hang()
        assertEquals(Turn.SUPPRESSED, updates.bridge(7))
        rig.life.closeTransport() // As the adapter does when it stops, without Bluetooth and without permission.
        await { updates.bridge(8) == Turn.GRANTED }
        assertEquals("Обновление прошивки модуля прервано: связь прервана.", entries.last().text)
        assertNull(rig.closed(), "Its worker still hangs")
    }

    @Test
    fun `the line is free soon after the transport is closed although the reader hangs as well`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.module.expect("fw_data", 0)
        rig.gate = CountDownLatch(1)
        rig.hang()
        rig.life.closeTransport()
        await { updates.bridge(8) == Turn.GRANTED }
        assertEquals("Обновление прошивки модуля прервано: связь прервана.", entries.last().text)
    }

    @Test
    fun `after fw_end a hanging worker does not cost the outcome`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.transfer()
        rig.hang()
        rig.life.closeTransport()
        await { !updates.transferring() }
        Rig().idle().name(new)
        await { entries.last().text == "Прошивка модуля обновлена: 0.2.0-rc2." }
        assertEquals(Turn.GRANTED, updates.bridge(7))
    }

    // --- What has come before the end --------------------------------------------------------------------------------

    @Test
    fun `an answer that came before the end of the channel counts although the worker was busy`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.transfer()
        rig.hang()
        rig.say(3, next = new.file.size)
        rig.toPhone.close()
        await { rig.link.closure != null }
        rig.unstick.countDown()
        assertEquals(ModuleClosure.CLOSED, rig.closed())
        await { entries.last().text == "Образ прошивки модуля принят. Ожидается перезапуск модуля." }
        Rig().idle().name(old)
        await { entries.last().text == "Модуль вернулся к прежней прошивке: 0.2.0-rc1." }
    }

    @Test
    fun `an answer that came before a failed write counts as well`() {
        val rig = Rig().idle().name(old).begin()
        rig.say(1)
        rig.transfer()
        rig.gate = CountDownLatch(1)
        rig.say(3, next = new.file.size)
        rig.toModule.broken = true
        time.addAndGet(5_000) // The ping finds out that the module has gone.
        await { rig.link.closure == ModuleClosure.WRITE_FAILED }
        Thread.sleep(100) // Enough for the worker to finish if it does not wait for the reader.
        rig.gate.countDown()
        await { entries.last().text == "Образ прошивки модуля принят. Ожидается перезапуск модуля." }
        assertEquals(ModuleClosure.WRITE_FAILED, rig.closed())

        val next = Rig().idle()
        next.module.expect("fw_query", 0)
        next.gate = CountDownLatch(1)
        next.module.send("fw_info", 0, new.info)
        next.link.close()
        Thread.sleep(100) // Enough for the worker to finish if it does not wait for the reader.
        next.gate.countDown()
        await { entries.last().text == "Прошивка модуля обновлена: 0.2.0-rc2." }
    }

    // --- No identity -------------------------------------------------------------------------------------------------

    @Test
    fun `a module that does not name its firmware is told and goes on with the bridge`() {
        val impossible = new.info.also { it[3] = 0x7f } // A size of some gigabytes.
        for (answer in listOf(null, impossible)) {
            entries.clear()
            val rig = Rig().idle()
            rig.module.expect("fw_query", 0)
            rig.ring()
            if (answer == null) {
                time.addAndGet(5_000)
                rig.module.expect("ping", 0)
            } else rig.module.send("fw_info", 0, answer)
            await { rig.link.bind(7) }
            assertTrue(rig.link.dispatch(Effect.CheckIncoming(7)))
            assertContentEquals(token, rig.module.expect("check", 7))
            if (answer == null) rig.module.send("fw_info", 0, old.info)
            rig.quiet()
            assertNull(rig.link.closure)
            if (answer == null) assertEquals(listOf(RunStatus.FAILED), entries.map { it.status })
            rig.stop()
        }
    }

    @Test
    fun `an update that is over before its record has left is no failure`() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val rig = Rig(calm = {
            if (Thread.currentThread().name == "Robby module writer") {
                asked.countDown()
                answer.await(2, TimeUnit.SECONDS)
            }
            true
        }).idle().name(old)
        assertTrue(asked.await(2, TimeUnit.SECONDS))
        updates.phone(CallState.RINGING)
        answer.countDown()
        rig.quiet()
        assertEquals(emptyList(), entries)
        assertEquals(Turn.GRANTED, updates.bridge(7))
    }
}
