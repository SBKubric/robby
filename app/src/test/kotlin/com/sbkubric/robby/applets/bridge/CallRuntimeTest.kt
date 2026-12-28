package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ChannelLife
import com.sbkubric.robby.applets.module.ChannelRelease
import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.CallWatch
import com.sbkubric.robby.core.applets.CallWatchStore
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.engine.Event
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val STAND = "Приостановлен: стенд"

class CallRuntimeTest {
    private val watch = CallWatch(object : CallWatchStore {
        override fun load(): CallWatch.Ringing? = null
        override fun save(ringing: CallWatch.Ringing?) = Unit
    }) { null }
    private val settings = MutableStateFlow<CallSettings?>(null)
    private val status = MutableStateFlow(CallStatus())
    private val run = Run("s", "Дом", Instant.EPOCH, RunStatus.FAILED, null, id = 1)
    private val changes = Channel<String>(Channel.UNLIMITED)
    private val stopped = CompletableDeferred<Unit>()
    private val connection = object : RunningBridge {
        override fun tryStart(event: Event, run: Run): LiveStart {
            changes.trySend("offered")
            return LiveStart.Accepted
        }
        override fun cancel(scenarioId: String?) { changes.trySend("cancel:$scenarioId") }
        override suspend fun close() { changes.trySend("closed"); stopped.complete(Unit) }
    }

    @Test
    fun `a call from the phone without a bridge is refused in the words of its row`() {
        val offer = LiveSip(SipDialog("anna", "rx:1"), 1, "anna", "+70000000001")
        val start = CallRuntime(CoroutineScope(Dispatchers.Default), settings, status) { _, _ -> connection }
            .tryStart(Event("sip.incoming", emptyMap(), Instant.EPOCH, liveSip = offer), run)
        assertEquals("Обратный мост: anna → не указан; 0 с. Мост выключен или не настроен.", assertIs<LiveStart.Rejected>(start).reason)
    }

    @Test
    fun `cancelled restart cannot bypass an outstanding close`() = runBlocking<Unit> {
        val draining = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        val opened = Channel<Unit>(Channel.UNLIMITED)
        var first = true
        val runtime = CallRuntime(this, MutableStateFlow(CallSettings(enabled = true)), status) { _, _ ->
            opened.trySend(Unit)
            if (!first) connection else {
                first = false
                object : RunningBridge by connection {
                    override suspend fun close() {
                        draining.complete(Unit)
                        retired.await()
                    }
                }
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            runtime.stop()
            withTimeout(2_000) { draining.await() }
            runtime.start()
            yield()
            runtime.stop()
            runtime.start()
            assertNull(withTimeoutOrNull(120) { opened.receive() }, "A new bridge opened during the original drain")
            retired.complete(Unit)
            withTimeout(2_000) { opened.receive() }
        } finally {
            retired.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `a bridge is retired at the very moment it is stopped or held and not when its close begins`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        for (hold in listOf(false, true)) {
            val opened = CompletableDeferred<Unit>()
            val runtime = CallRuntime(this, settings, status) { _, _ ->
                object : RunningBridge by connection {
                    override fun phoneIdle(atMillis: Long) { opened.complete(Unit) }
                    override fun retire() { changes.trySend("retired") }
                }
            }
            runtime.start()
            withTimeout(2_000) { opened.await() }
            if (hold) runtime.hold(STAND) else {
                runtime.stop()
                assertEquals("retired", changes.tryReceive().getOrNull(), "Nothing else has had a chance to run")
                assertEquals("cancel:null", changes.tryReceive().getOrNull())
                assertEquals("closed", withTimeout(2_000) { changes.receive() })
                continue
            }
            assertEquals(listOf("retired", "cancel:null", "closed"), List(3) { changes.tryReceive().getOrNull() })
            runtime.stop()
        }
    }

    @Test
    fun `a held bridge releases the module and returns only after resume with untouched settings`() = runBlocking<Unit> {
        val draining = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        val opened = Channel<CallSettings>(Channel.UNLIMITED)
        val configured = CallSettings(enabled = true)
        settings.value = configured
        val runtime = CallRuntime(this, settings, status) { config, _ ->
            opened.trySend(config)
            object : RunningBridge by connection {
                override suspend fun close() {
                    draining.complete(Unit)
                    retired.await()
                }
            }
        }
        val event = watch.receive(CallState.RINGING, null, Instant.EPOCH, false) { 1L }().single()
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            val held = async { runtime.hold(STAND) }
            withTimeout(2_000) { draining.await() }
            assertNull(withTimeoutOrNull(100) { held.await() }, "The module channel is still owned by the bridge")
            retired.complete(Unit)
            withTimeout(2_000) { held.await() }

            // The service restarts and the settings change while the lab stand is open.
            runtime.start()
            settings.value = configured.copy(timeoutSeconds = 7)
            assertNull(withTimeoutOrNull(100) { opened.receive() }, "The bridge opened the module channel while held")
            assertIs<LiveStart.Rejected>(runtime.tryStart(event, run))

            runtime.resume()
            assertEquals(7, withTimeout(2_000) { opened.receive() }.timeoutSeconds)
        } finally {
            retired.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `a channel that the bridge could not free is not handed over until it is free`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val free = MutableStateFlow(false)
        val runtime = CallRuntime(this, settings, status) { _, _ ->
            opened.trySend(Unit)
            if (free.value) connection else object : RunningBridge by connection {
                override val released = free
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            assertFalse(withTimeout(2_000) { runtime.hold(STAND) })
            assertNull(withTimeoutOrNull(100) { opened.receive() }, "A refused hold still keeps the bridge away until resume()")
            assertFalse(withTimeout(2_000) { runtime.hold(STAND) }, "The old channel is still in the way")
            free.value = true
            assertTrue(withTimeout(2_000) { runtime.hold(STAND) })
            runtime.resume()
            withTimeout(2_000) { opened.receive() }
            assertTrue(withTimeout(2_000) { runtime.hold(STAND) })
        } finally {
            runtime.stop()
        }
    }

    /** A running bridge whose channel stays taken after its end, until [test] says otherwise. */
    private fun withStuckChannel(test: suspend CoroutineScope.(CallRuntime, Channel<CallSettings>, MutableStateFlow<Boolean>) -> Unit) = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<CallSettings>(Channel.UNLIMITED)
        val free = MutableStateFlow(false)
        val runtime = CallRuntime(this, settings, status) { config, _ ->
            opened.trySend(config)
            if (free.value) connection else object : RunningBridge by connection {
                override val released = free
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            test(runtime, opened, free)
        } finally {
            runtime.stop()
        }
    }

    private suspend fun expectWaiting(opened: Channel<CallSettings>) {
        assertNull(withTimeoutOrNull(100) { opened.receive() }, "A second channel to the module")
        assertEquals(CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED), status.value)
    }

    @Test
    fun `an attempt that hangs after its socket has closed does not keep the next bridge away`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val hung = CountDownLatch(1)
        val closes = AtomicInteger()
        val runtime = CallRuntime(this, settings, status) { _, _ ->
            opened.trySend(Unit)
            val life = ChannelLife()
            thread(isDaemon = true) {
                life.run({ life.open({ closes.incrementAndGet() }, probe = {}, connect = {}); hung.await() }, life::closeTransport, {})
            }
            val release = ChannelRelease(limitMillis = 1_000)
            object : RunningBridge by connection {
                override val released = release.done
                override suspend fun close() {
                    thread(isDaemon = true) { release.run(life) {} }
                    release.await()
                }
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            runtime.stop()
            runtime.start()
            withTimeout(3_000) { opened.receive() }
            settings.value = CallSettings(enabled = true, timeoutSeconds = 7)
            withTimeout(3_000) { opened.receive() }
            assertEquals(2, closes.get())
            assertTrue(withTimeout(3_000) { runtime.hold(STAND) }, "The stand gets the channel as well")
        } finally {
            hung.countDown()
            runtime.stop()
        }
    }

    @Test
    fun `a bridge whose old socket is still connecting asks for a restart of the app and comes back when it is done`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val connecting = CountDownLatch(1)
        val returns = CountDownLatch(1)
        var reports = 0
        val runtime = CallRuntime(this, settings, status, onStuck = { reports++ }) { _, _ ->
            opened.trySend(Unit)
            val life = ChannelLife()
            thread(isDaemon = true) {
                life.run({
                    life.open({}, probe = { error("Not yet") }) { connecting.countDown(); returns.await() }
                }, life::closeTransport, {})
            }
            val release = ChannelRelease(limitMillis = 80)
            object : RunningBridge by connection {
                override val released = release.done
                override suspend fun close() {
                    thread(isDaemon = true) { release.run(life) {} }
                    release.await()
                }
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            assertTrue(connecting.await(2, TimeUnit.SECONDS))
            settings.value = CallSettings(enabled = true, timeoutSeconds = 7)
            withTimeout(2_000) { status.first { it == CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED) } }
            assertNull(withTimeoutOrNull(60) { opened.receive() }, "A second channel to the module")
            assertEquals(1, reports)
            returns.countDown()
            withTimeout(2_000) { opened.receive() }
            assertEquals(CallStatus(), status.value)
        } finally {
            returns.countDown()
            runtime.stop()
        }
    }

    @Test
    fun `a channel that does not close asks for a restart of the app and is logged once`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<(CallStatus) -> Unit>(Channel.UNLIMITED)
        val free = MutableStateFlow(false)
        var reports = 0
        val runtime = CallRuntime(this, settings, status, onStuck = { reports++ }) { _, publish ->
            opened.trySend(publish)
            object : RunningBridge by connection { override val released = free }
        }
        val stuck = CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED)
        try {
            runtime.start()
            val publish = withTimeout(2_000) { opened.receive() }
            assertEquals(0, reports)
            publish(stuck) // The bridge itself has found out.
            assertEquals(1, reports)
            for (seconds in 7..8) {
                settings.value = CallSettings(enabled = true, timeoutSeconds = seconds)
                withTimeout(2_000) { status.first { it == stuck } }
                assertNull(withTimeoutOrNull(60) { opened.receive() }, "A second channel to the module")
            }
            assertEquals(1, reports)
            assertTrue("перезапуск приложения" in ModuleClosure.NOT_RELEASED.text)
            assertFalse("Bluetooth" in ModuleClosure.NOT_RELEASED.text)
            assertTrue(ModuleClosure.NOT_RELEASED.text in stuckWarning(Instant.EPOCH).message.orEmpty())

            free.value = true
            val next = withTimeout(2_000) { opened.receive() }
            assertEquals(CallStatus(), status.value)
            // After a recovery it is a new trouble.
            next(CallStatus(moduleReady = true))
            free.value = false
            settings.value = CallSettings(enabled = true, timeoutSeconds = 9)
            withTimeout(2_000) { status.first { it == stuck } }
            assertEquals(2, reports)
        } finally {
            free.value = true
            runtime.stop()
        }
    }

    @Test
    fun `a held bridge tells who holds it until resume, whatever the service and the settings do`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val runtime = CallRuntime(this, settings, status) { _, _ -> opened.trySend(Unit); connection }
        val held = CallStatus(paused = STAND)
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            assertTrue(withTimeout(2_000) { runtime.hold(STAND) })
            assertEquals(held, status.value)
            runtime.stop()
            assertEquals(held, status.value)
            runtime.start()
            settings.value = CallSettings(enabled = true, timeoutSeconds = 7)
            assertNull(withTimeoutOrNull(60) { opened.receive() })
            assertEquals(held, status.value)

            runtime.resume()
            assertEquals(CallStatus(), status.value)
            withTimeout(2_000) { opened.receive() }
            // Without the service there is nobody to start it, and nothing to explain either.
            assertTrue(withTimeout(2_000) { runtime.hold(STAND) })
            runtime.stop()
            runtime.resume()
            assertEquals(CallStatus(), status.value)
            assertNull(withTimeoutOrNull(60) { opened.receive() })
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `resume after a refused hold opens nothing until the old channel is free`() = withStuckChannel { runtime, opened, free ->
        assertFalse(withTimeout(2_000) { runtime.hold(STAND) })
        assertEquals(CallStatus(paused = STAND), status.value)
        runtime.resume()
        expectWaiting(opened)
        // The wait must not get in the way of the stand or of the service.
        assertFalse(withTimeout(2_000) { runtime.hold(STAND) })
        withTimeout(2_000) { runtime.resume() }
        expectWaiting(opened)
        free.value = true
        withTimeout(2_000) { opened.receive() }
        assertEquals(CallStatus(), status.value)
    }

    @Test
    fun `resume during a hold that is refused waits for the old channel as well`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val draining = CompletableDeferred<Unit>()
        val gaveUp = CompletableDeferred<Unit>()
        val free = MutableStateFlow(false)
        val opened = Channel<CallSettings>(Channel.UNLIMITED)
        val runtime = CallRuntime(this, settings, status) { config, _ ->
            opened.trySend(config)
            if (free.value) connection else object : RunningBridge by connection {
                override val released = free
                override suspend fun close() {
                    draining.complete(Unit)
                    gaveUp.await()
                }
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            val held = async { runtime.hold(STAND) }
            withTimeout(2_000) { draining.await() }
            val resumed = launch { runtime.resume() }
            assertNull(withTimeoutOrNull(100) { opened.receive() })
            gaveUp.complete(Unit)
            assertFalse(withTimeout(2_000) { held.await() })
            withTimeout(2_000) { resumed.join() }
            expectWaiting(opened)
            free.value = true
            withTimeout(2_000) { opened.receive() }
        } finally {
            gaveUp.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `new settings wait for the old channel and only the last of them open the next one`() = withStuckChannel { _, opened, free ->
        for (seconds in 7..8) {
            settings.value = CallSettings(enabled = true, timeoutSeconds = seconds)
            expectWaiting(opened)
        }
        free.value = true
        assertEquals(8, withTimeout(2_000) { opened.receive() }.timeoutSeconds)
        assertNull(withTimeoutOrNull(50) { opened.receive() })
    }

    @Test
    fun `a bridge switched off while it waits has nothing to explain and does not open`() = withStuckChannel { _, opened, free ->
        settings.value = CallSettings(enabled = true, timeoutSeconds = 7)
        expectWaiting(opened)
        settings.value = CallSettings(enabled = false)
        withTimeout(2_000) { status.first { it == CallStatus() } }
        free.value = true
        assertNull(withTimeoutOrNull(100) { opened.receive() })
    }

    @Test
    fun `a restarted service waits for the old channel as well`() = withStuckChannel { runtime, opened, free ->
        runtime.stop()
        runtime.start()
        expectWaiting(opened)
        free.value = true
        withTimeout(2_000) { opened.receive() }
    }

    @Test
    fun `resume during hold waits for its end and then brings the bridge back`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val draining = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        val opened = Channel<Unit>(Channel.UNLIMITED)
        lateinit var runtime: CallRuntime
        var interfere = true
        runtime = CallRuntime(this, settings, status) { _, _ ->
            opened.trySend(Unit)
            object : RunningBridge by connection {
                override fun cancel(scenarioId: String?) {
                    // In the middle of hold(): the bridge has been told to go and its worker has not been stopped yet.
                    if (interfere) launch(Dispatchers.Unconfined) { runtime.resume() }
                    interfere = false
                }
                override suspend fun close() {
                    draining.complete(Unit)
                    retired.await()
                }
            }
        }
        try {
            runtime.start()
            withTimeout(2_000) { opened.receive() }
            val held = async { runtime.hold(STAND) }
            withTimeout(2_000) { draining.await() }
            assertNull(withTimeoutOrNull(100) { opened.receive() }, "Two bridges at once")
            retired.complete(Unit)
            assertTrue(withTimeout(2_000) { held.await() })
            withTimeout(2_000) { opened.receive() }
        } finally {
            retired.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `a bridge that Android may put to sleep runs and says so at every start`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<(CallStatus) -> Unit>(Channel.UNLIMITED)
        var awake = false
        var reports = 0
        val runtime = CallRuntime(this, settings, status, { awake }, { reports++ }) { _, publish ->
            opened.trySend(publish)
            connection
        }
        try {
            runtime.start()
            val publish = withTimeout(2_000) { opened.receive() }
            assertEquals(CallStatus(batteryRestricted = true), status.value, "Before the bridge has anything to tell")
            assertEquals(1, reports)
            publish(CallStatus(sipReady = true, moduleReady = true))
            assertEquals(CallStatus(sipReady = true, moduleReady = true, batteryRestricted = true), status.value)
            awake = true
            publish(CallStatus(sipReady = true))
            assertEquals(CallStatus(sipReady = true), status.value)

            for (allowed in listOf(false, true)) {
                runtime.stop()
                assertEquals(CallStatus(), status.value)
                awake = allowed
                runtime.start()
                withTimeout(2_000) { opened.receive() }
                assertEquals(!allowed, status.value.batteryRestricted)
                assertEquals(2, reports)
            }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `resume starts nothing without a running service`() = runBlocking<Unit> {
        settings.value = CallSettings(enabled = true)
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val runtime = CallRuntime(this, settings, status) { _, _ ->
            opened.trySend(Unit)
            connection
        }
        try {
            runtime.hold(STAND)
            runtime.resume()
            assertNull(withTimeoutOrNull(100) { opened.receive() })
            // A service that was stopped while held must stay stopped.
            runtime.hold(STAND)
            runtime.start()
            runtime.stop()
            runtime.resume()
            assertNull(withTimeoutOrNull(100) { opened.receive() })
            runtime.start()
            withTimeout(2_000) { opened.receive() }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `only a running service with the same enabled settings can offer new calls`() = runBlocking<Unit> {
        val runtime = CallRuntime(this, settings, status) { _, _ ->
            changes.trySend("started")
            connection
        }
        val event = watch.receive(CallState.RINGING, null, Instant.EPOCH, false) { 1L }().single()
        assertIs<LiveStart.Rejected>(runtime.tryStart(event, run))
        runtime.start()
        runtime.start()
        settings.value = CallSettings(enabled = true)
        withTimeout(3_000) { assertEquals("started", changes.receive()) }
        assertEquals(LiveStart.Accepted, runtime.tryStart(event, run))
        assertEquals("offered", changes.receive())
        runtime.cancel("s")
        assertEquals("cancel:s", changes.receive())
        settings.value = null
        assertIs<LiveStart.Rejected>(runtime.tryStart(event, run))
        withTimeout(3_000) { stopped.await() }
        assertEquals("closed", changes.receive())
        runtime.stop()
        assertIs<LiveStart.Rejected>(runtime.tryStart(event, run))
    }
}
