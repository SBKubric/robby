package com.sbkubric.robby.applets.module

import android.content.Context
import com.sbkubric.robby.core.bridge.CallBridge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModuleSetupTest {
    @Test
    fun androidAdapterExposesTheBridgeContract() {
        val adapter = ModuleAdapter::class.java
        val listener = ModuleAdapter.Listener::class.java
        assertNotNull(adapter.getConstructor(Context::class.java, String::class.java, listener, ModuleTuning::class.java))
        assertTrue(AutoCloseable::class.java.isAssignableFrom(adapter))
        assertEquals(Boolean::class.javaPrimitiveType, adapter.getMethod("isReady").returnType)
        assertEquals(Boolean::class.javaPrimitiveType, adapter.getMethod("bind", Long::class.javaPrimitiveType).returnType)
        assertNotNull(adapter.getMethod("release", Long::class.javaPrimitiveType))
        assertEquals(Boolean::class.javaPrimitiveType, adapter.getMethod("dispatch", CallBridge.Effect::class.java).returnType)
        assertNotNull(adapter.getMethod("start"))
        assertNotNull(listener.getMethod("onReady", Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType))
        assertNotNull(listener.getMethod("onEvent", CallBridge.Event::class.java))
        assertNotNull(listener.getMethod("onPcm", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, ByteArray::class.java))
        assertEquals(ByteArray::class.java, listener.getMethod("pollPcm", Long::class.javaPrimitiveType).returnType)
    }

    /** One attempt against a module that ends the channel itself. */
    private fun ModuleHealth.attempt(now: Long, window: Int = 6, module: (ContractModule) -> Unit) {
        val toModule = BytePipe().apply { timeoutMillis = 2_000 }
        val toPhone = BytePipe()
        val link = ModuleLink(toPhone.input, toModule.output, { toModule.close(); toPhone.close() }, clock = { now }, onReady = {}, window = window)
        val worker = thread(isDaemon = true) { link.serve() }
        module(ContractModule(toModule.input, toPhone.output))
        toPhone.close()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        closed(assertNotNull(link.closure), link.greeted, now, window = window)
    }

    @Test
    fun anOldModuleGetsTheFirstWindowFromTheSecondChannelOnAndIsNamedOnce() {
        val health = ModuleHealth()
        val asked = mutableListOf<Int>()
        val told = mutableListOf<Boolean>()
        repeat(5) { attempt ->
            val window = health.window(if (attempt < 3) 9 else 12) // Another choice does not start it over.
            asked += window
            health.attempt(attempt * 2_000L, window) { module ->
                if (window != 6) module.takeSetup(flags = window) // It knows nothing but zero and closes.
                else {
                    module.shake()
                    told += health.ready()
                }
            }
        }
        assertEquals(listOf(9, 6, 6, 6, 6), asked)
        assertEquals(listOf(true, false, false, false), told)
        assertEquals(9, ModuleHealth().window(9), "A restarted bridge tries again")
    }

    @Test
    fun noOtherLossSaysAnythingAboutTheWindow() {
        for (reason in ModuleClosure.entries - ModuleClosure.CLOSED) {
            val health = ModuleHealth()
            health.closed(reason, greeted = false, now = 0, window = 9)
            assertEquals(9, health.window(9), "$reason")
            assertFalse(health.ready(), "$reason")
        }
        val health = ModuleHealth()
        health.closed(ModuleClosure.CLOSED, greeted = true, now = 0, window = 9)
        health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, phoneIdle = false, window = 9)
        health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, window = 6)
        assertEquals(9, health.window(9))
        assertFalse(health.ready())
    }

    @Test
    fun aModuleThatRefusesTheFirstWindowAsWellIsNotBlamedForTheOther() {
        val health = ModuleHealth()
        for ((attempt, problem) in listOf(ModuleClosure.CLOSED, ModuleClosure.CLOSED, ModuleClosure.OUTDATED).withIndex()) {
            val window = health.window(9)
            health.attempt(attempt * 2_000L, window) { it.takeSetup(flags = if (attempt == 0) 9 else 0) }
            assertEquals(problem, health.problem)
        }
        assertEquals(6, health.window(9))
    }

    @Test
    fun threeChannelsInARowClosedBeforeHelloAskForNewFirmware() {
        val health = ModuleHealth()
        repeat(2) {
            health.attempt(now = it * 2_000L) { module -> module.takeSetup() }
            assertEquals(ModuleClosure.CLOSED, health.problem)
        }
        // A module that says hello knows the protocol, whatever goes wrong next.
        health.attempt(now = 4_000) { it.takeSetup(); it.hello(); it.next() }
        assertEquals(ModuleClosure.CLOSED, health.problem)
        repeat(2) {
            health.attempt(now = 6_000) { module -> module.takeSetup() }
            assertEquals(ModuleClosure.CLOSED, health.problem, "Counting starts again after a hello")
        }
        health.attempt(now = 8_000) { it.takeSetup() }
        assertEquals(ModuleClosure.OUTDATED, health.problem)
        // Neither an unanswered connection nor a lost headset says anything about the firmware.
        health.closed(ModuleClosure.NOT_OPENED, greeted = false, now = 8_000)
        assertEquals(ModuleClosure.OUTDATED, health.problem)
        health.ready()
        assertNull(health.problem)
        health.attempt(now = 9_000) { it.takeSetup() }
        assertEquals(ModuleClosure.CLOSED, health.problem)
    }

    @Test
    fun aSilentOldModuleIsRecognisedToo() {
        // The previous firmware waits for a longer packet, so it is the phone's own 5 s that end the channel.
        val health = ModuleHealth()
        repeat(3) { health.closed(ModuleClosure.NO_ANSWER, greeted = false, now = 0) }
        assertEquals(ModuleClosure.OUTDATED, health.problem)

        val away = ModuleHealth()
        repeat(5) { away.closed(if (it % 2 == 0) ModuleClosure.HEADSET_LOST else ModuleClosure.NOT_OPENED, greeted = false, now = 0) }
        assertEquals(ModuleClosure.HEADSET_LOST, away.problem)
    }

    @Test
    fun aModuleBusyWithACallOfItsOwnIsNotTakenForAnOldOne() {
        val health = ModuleHealth()
        repeat(5) { health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, phoneIdle = false) }
        assertEquals(ModuleClosure.CLOSED, health.problem)
        // They neither count nor break the row.
        repeat(2) { health.closed(ModuleClosure.CLOSED, greeted = false, now = 0) }
        health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, phoneIdle = false)
        assertEquals(ModuleClosure.CLOSED, health.problem)
        health.closed(ModuleClosure.CLOSED, greeted = false, now = 0)
        assertEquals(ModuleClosure.OUTDATED, health.problem)
    }

    @Test
    fun theLastWordAboutAChannelPrecedesTheNextOne() {
        val life = ChannelLife()
        var overAtNotice = true
        life.run(work = {}, release = life::closeTransport, notice = { overAtNotice = life.over })
        assertFalse(overAtNotice, "The next channel could begin before the loss of this one was reported")
        assertTrue(life.over)
    }

    @Test
    fun aChannelIsOverOnlyWhenItsTransportHasBeenReleased() {
        val life = ChannelLife()
        val releasing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            runCatching {
                life.run(work = { error("Synthetic failure") }, release = { releasing.countDown(); closed.await() }, notice = {})
            }
        }
        assertTrue(releasing.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertFalse(life.over)
        closed.countDown()
        worker.join(2_000)
        life.closeTransport() // There is none.
        assertTrue(life.over)
    }

    /** An attempt that hangs inside Android at one of its steps and notes whatever it does after that. */
    private class StuckAttempt(private val beforeOpen: Boolean, private val close: () -> Unit = {}) {
        val life = ChannelLife()
        val deeds = LinkedBlockingQueue<String>()
        val wake = CountDownLatch(1)
        private val stuck = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            life.run(::work, release = life::closeTransport, notice = { deeds += "notice" })
        }
        init { assertTrue(stuck.await(2, TimeUnit.SECONDS)) }

        private fun hang() { stuck.countDown(); wake.await() }
        private fun work() {
            if (beforeOpen) hang()
            if (!life.open(close, probe = {}, connect = {})) return
            if (beforeOpen) deeds += "connect" else hang()
            if (!life.stopped) deeds += "write"
            life.report { deeds += "event" }
        }
    }

    @Test
    fun aChannelIsFreeOnceItsTransportIsClosedEvenIfTheAttemptHangsForever() = runBlocking {
        for (beforeOpen in listOf(true, false)) {
            val attempt = StuckAttempt(beforeOpen)
            val release = ChannelRelease(limitMillis = 1_000)
            thread(isDaemon = true) { release.run(attempt.life) {} }
            assertTrue(withTimeout(3_000) { release.await() }, "Stuck before open: $beforeOpen")
            assertTrue(attempt.worker.isAlive)
            // It wakes up when the next channel is already in use.
            attempt.wake.countDown()
            attempt.worker.join(2_000)
            assertFalse(attempt.worker.isAlive)
            assertEquals(emptyList(), attempt.deeds.toList(), "Stuck before open: $beforeOpen")
        }
    }

    @Test
    fun aChannelWhoseClosingHangsIsNotFreeUntilItReturns() = runBlocking {
        val closed = CountDownLatch(1)
        val attempt = StuckAttempt(beforeOpen = false, close = closed::await)
        attempt.life.closeTransport() // Someone else has begun to close it; a second call must not count as the end.
        val release = ChannelRelease(limitMillis = 80)
        thread(isDaemon = true) { release.run(attempt.life) {} }
        assertEquals(false, withTimeout(2_000) { release.await() })
        attempt.wake.countDown()
        attempt.worker.join(2_000)
        assertFalse(attempt.life.over)
        assertFalse(release.done.value, "The end of the thread says nothing about the socket")
        closed.countDown()
        withTimeout(2_000) { release.done.first { it } }
        assertTrue(release.await())
    }

    @Test
    fun aRunningBridgeGivesAStuckAttemptUpOnlyAfterItsTransportHasClosed() {
        val closed = CountDownLatch(1)
        val attempt = StuckAttempt(beforeOpen = false, close = closed::await)
        fun finish(now: Long) = attempt.life.finish(now, limitMillis = 5_000)
        assertEquals(ChannelLife.End.WAIT, finish(100))
        assertEquals(ChannelLife.End.WAIT, finish(5_099))
        assertEquals(ChannelLife.End.STUCK, finish(5_100))
        closed.countDown()
        val until = System.nanoTime() + 2_000_000_000
        while (!attempt.life.transportClosed && System.nanoTime() < until) Thread.sleep(2)
        assertEquals(ChannelLife.End.ABANDONED, finish(5_200))
        attempt.wake.countDown()
        attempt.worker.join(2_000)
        assertEquals(emptyList(), attempt.deeds.toList())
        assertEquals(ChannelLife.End.OVER, finish(5_300))
    }

    @Test
    fun theWriterAsksOnceMoreWhetherTheAttemptIsStillAllowed() {
        val toModule = BytePipe().apply { timeoutMillis = 2_000 }
        val toPhone = BytePipe()
        val ready = CountDownLatch(1)
        val now = AtomicLong()
        val stopped = AtomicBoolean()
        // Stopped right after the worker has handed a record over: only the writer can see it.
        val link = ModuleLink(toPhone.input, toModule.output, { toModule.close(); toPhone.close() }, now::get, { ready.countDown() },
            trusted = { !stopped.get() || Thread.currentThread().name != "Robby module writer" }, maxWaitMillis = 5)
        val worker = thread(isDaemon = true) { link.serve() }
        val module = ContractModule(toModule.input, toPhone.output)
        module.shake()
        module.send("call", 0, ByteArray(6))
        module.send("hfp", 0, byteArrayOf(1))
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        stopped.set(true)
        now.set(5_000)
        assertNull(module.next(), "A ping was due")
        worker.join(2_000)
        assertEquals(ModuleClosure.HEADSET_LOST, link.closure)
    }

    @Test
    fun aLinkWhoseTransportNeverReturnsItsThreadsWritesAndReportsNothingAfterTheEnd() {
        val toModule = BytePipe().apply { timeoutMillis = 200 }
        val toPhone = BytePipe()
        val reports = LinkedBlockingQueue<Any>()
        val now = AtomicLong()
        // Closing it frees neither a blocked read nor a blocked write.
        val link = ModuleLink(toPhone.input, toModule.output, closeTransport = {}, clock = now::get, onReady = { reports += it },
            onEvent = { reports += it }, maxWaitMillis = 5)
        val worker = thread(isDaemon = true) { link.serve() }
        val module = ContractModule(toModule.input, toPhone.output)
        module.shake()
        module.send("call", 0, ByteArray(6))
        module.send("hfp", 0, byteArrayOf(1))
        assertEquals(true, reports.poll(2, TimeUnit.SECONDS))
        toModule.held = true
        now.set(5_000)
        toModule.awaitWork() // A ping.
        val written = toModule.sizes.size
        link.close()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        assertEquals(false, reports.poll(2, TimeUnit.SECONDS))
        toModule.held = false
        repeat(2) { module.send("call", 0, byteArrayOf(1, 0, 0, 0, 8, 0)) }
        Thread.sleep(60)
        assertEquals(written, toModule.sizes.size)
        assertNull(reports.poll())
    }

    @Test
    fun aCleanUpThatNeverReturnsDoesNotKeepAClosedChannel() = runBlocking {
        val never = CountDownLatch(1)
        for (attempt in listOf(null, StuckAttempt(beforeOpen = false))) {
            val release = ChannelRelease(limitMillis = 1_000)
            thread(isDaemon = true) { release.run(attempt?.life) { never.await() } }
            assertTrue(withTimeout(3_000) { release.await() })
        }
        never.countDown()
    }

    @Test
    fun aTransportThatDoesNotCloseDoesNotKeepTheCleanUpAway() {
        val closed = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val attempt = StuckAttempt(beforeOpen = false, close = closed::await)
        thread(isDaemon = true) { ChannelRelease(limitMillis = 80).run(attempt.life) { cleaned.countDown() } }
        assertTrue(cleaned.await(2, TimeUnit.SECONDS))
        closed.countDown()
    }

    @Test
    fun aCloseThatFailsProvesNothingAboutTheChannel() = runBlocking {
        for (failure in listOf(IOException("Synthetic"), SecurityException("Synthetic"))) {
            val attempt = StuckAttempt(beforeOpen = false, close = { throw failure })
            val release = ChannelRelease(limitMillis = 80)
            thread(isDaemon = true) { release.run(attempt.life) {} }
            assertFalse(withTimeout(2_000) { release.await() })
            attempt.wake.countDown()
            attempt.worker.join(2_000)
            assertFalse(release.done.value || attempt.life.transportClosed || attempt.life.over)
            // In a running bridge it is the same as a close that hangs.
            assertEquals(ChannelLife.End.WAIT, attempt.life.finish(100, limitMillis = 5_000))
            assertEquals(ChannelLife.End.STUCK, attempt.life.finish(5_100, limitMillis = 5_000))
        }
    }

    /**
     * The order of steps inside `BluetoothSocket` of Android 12: a call to the Bluetooth service, which returns the
     * descriptor, and only then a look at whether the socket has been closed meanwhile.
     */
    private class PlatformSocket {
        val calling = CountDownLatch(1)
        val serviceReturns = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val answer = LinkedBlockingQueue<Boolean>()
        val closes = AtomicInteger()
        @Volatile var descriptorOpen = false
            private set
        @Volatile private var stream: Any? = null
        private var closed = false

        fun connect() {
            synchronized(this) { if (closed) throw IOException("socket closed") }
            calling.countDown()
            serviceReturns.await()
            descriptorOpen = true
            synchronized(this) {
                if (closed) throw IOException("socket closed")
                stream = Any()
            }
            waiting.countDown()
            val connected = answer.take()
            synchronized(this) { if (closed || !connected) throw IOException("bt socket closed") }
        }

        fun available(): Int = stream!!.let { 0 }

        @Synchronized
        fun close() {
            closes.incrementAndGet()
            if (closed) return
            closed = true
            descriptorOpen = false
            answer.add(false)
        }
    }

    private fun connecting(life: ChannelLife, close: () -> Unit, probe: () -> Unit, connect: () -> Unit) = thread(isDaemon = true) {
        life.run({ runCatching { life.open(close, probe, connect) } }, life::closeTransport, {})
    }

    private fun connecting(life: ChannelLife, socket: PlatformSocket) =
        connecting(life, socket::close, probe = { socket.available() }, connect = socket::connect)

    private fun freeing(life: ChannelLife, limitMillis: Long = 80) = ChannelRelease(limitMillis).also {
        thread(isDaemon = true) { it.run(life) {} }
    }

    @Test
    fun aSocketClosedWhileTheServiceIsAskedForItIsNotFreeUntilItsDescriptorIsClosed() = runBlocking {
        // What the service comes back to: a module that answers, one that refuses and one that says nothing.
        for (answer in listOf(true, false, null)) {
            val life = ChannelLife()
            val socket = PlatformSocket()
            val worker = connecting(life, socket)
            assertTrue(socket.calling.await(2, TimeUnit.SECONDS))
            val release = freeing(life)
            assertFalse(release.await(), "$answer")
            assertEquals(ChannelLife.End.WAIT, life.finish(100, limitMillis = 5_000))
            assertEquals(ChannelLife.End.STUCK, life.finish(5_100, limitMillis = 5_000), "The owner is told")

            answer?.let(socket.answer::add)
            socket.serviceReturns.countDown()
            withTimeout(2_000) { release.done.first { it } }
            assertFalse(socket.descriptorOpen, "$answer")
            worker.join(2_000)
            assertFalse(socket.descriptorOpen, "$answer")
            assertEquals(ChannelLife.End.OVER, life.finish(5_200, limitMillis = 5_000))
        }
    }

    @Test
    fun aModuleThatDoesNotAnswerDoesNotHoldTheReleaseUp() = runBlocking {
        val life = ChannelLife()
        val socket = PlatformSocket().apply { serviceReturns.countDown() }
        connecting(life, socket)
        assertTrue(socket.waiting.await(2, TimeUnit.SECONDS))
        assertTrue(freeing(life, limitMillis = 2_000).await())
        assertFalse(socket.descriptorOpen)
        assertEquals(1, socket.closes.get())
    }

    /** Closing has been allowed in the middle of connecting and has returned first. */
    private class Overtaken(succeeds: Boolean) {
        val life = ChannelLife()
        val closes = LinkedBlockingQueue<Int>()
        val secondClose = CountDownLatch(1)
        val connectReturns = CountDownLatch(1)
        private val started = CountDownLatch(1)
        private var count = 0
        val close = {
            closes += ++count
            if (count == 2) secondClose.await()
        }
        val connect = {
            started.countDown()
            connectReturns.await()
            if (!succeeds) throw IOException("Synthetic")
        }
        fun awaitStart() = assertTrue(started.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun aConnectThatSucceedsAfterTheCloseIsClosedAgainBeforeTheChannelIsFree() = runBlocking {
        val socket = Overtaken(succeeds = true)
        connecting(socket.life, socket.close, probe = {}, socket.connect)
        socket.awaitStart()
        val release = freeing(socket.life)
        assertEquals(1, socket.closes.poll(2, TimeUnit.SECONDS))
        assertFalse(release.await(), "Still connecting")
        socket.connectReturns.countDown()
        assertEquals(2, socket.closes.poll(2, TimeUnit.SECONDS))
        assertFalse(release.await(), "Still closing")
        socket.secondClose.countDown()
        withTimeout(2_000) { release.done.first { it } }
        assertNull(socket.closes.poll())
    }

    @Test
    fun aConnectThatFailsAfterTheCloseLeavesNothingToClose() = runBlocking {
        val socket = Overtaken(succeeds = false)
        connecting(socket.life, socket.close, probe = {}, socket.connect)
        socket.awaitStart()
        val release = freeing(socket.life)
        assertEquals(1, socket.closes.poll(2, TimeUnit.SECONDS))
        assertFalse(release.await(), "Still connecting")
        socket.connectReturns.countDown()
        withTimeout(2_000) { release.done.first { it } }
        assertNull(socket.closes.poll())
    }

    @Test
    fun aSocketThatIsNotConnectingIsClosedAtOnceAndOnce() = runBlocking {
        for (connected in listOf(true, false)) {
            val life = ChannelLife()
            val done = CountDownLatch(1)
            val hung = CountDownLatch(1)
            val closes = AtomicInteger()
            thread(isDaemon = true) {
                life.run({
                    runCatching {
                        life.open({ closes.incrementAndGet() }, probe = { hung.await() }) { if (!connected) throw IOException("Synthetic") }
                    }
                    done.countDown()
                    hung.await()
                }, life::closeTransport, {})
            }
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(freeing(life, limitMillis = 2_000).await(), "connected $connected")
            assertEquals(1, closes.get())
            hung.countDown()
        }
    }

    @Test
    fun theNextChannelOpensNoSoonerThanASecondAfterTheLoss() {
        val health = ModuleHealth()
        assertTrue(health.mayOpen(0))
        health.closed(ModuleClosure.SILENT, greeted = true, now = 5_000)
        assertFalse(health.mayOpen(5_999))
        assertTrue(health.mayOpen(6_000))
    }
}
