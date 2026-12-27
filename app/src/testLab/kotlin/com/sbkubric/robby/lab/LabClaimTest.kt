package com.sbkubric.robby.lab

import com.sbkubric.robby.applets.bridge.CallRuntime
import com.sbkubric.robby.applets.bridge.CallSettings
import com.sbkubric.robby.applets.bridge.CallStatus
import com.sbkubric.robby.applets.bridge.RunningBridge
import com.sbkubric.robby.core.engine.Event
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LabClaimTest {
    private val changes = Channel<String>(Channel.UNLIMITED)
    private val free = MutableStateFlow(true)
    private val notes = AtomicInteger()

    private fun withBridge(test: suspend CoroutineScope.(CallRuntime, LabClaim) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val runtime = CallRuntime(scope, MutableStateFlow(CallSettings(enabled = true)), MutableStateFlow(CallStatus())) { _, _ ->
            changes.trySend("opened")
            object : RunningBridge {
                override fun tryStart(event: Event, run: Run): LiveStart = LiveStart.Accepted
                override fun cancel(scenarioId: String?) = Unit
                override suspend fun close() { changes.trySend("closed") }
                override val released = free
            }
        }
        try {
            runtime.start()
            assertEquals("opened", next())
            test(runtime, LabClaim(scope, { runtime.hold("стенд") }, runtime::resume, onHeld = { notes.incrementAndGet() }))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the bridge stays away from the module while the screen or a series needs it`() = withBridge { runtime, claim ->
        assertNull(withTimeoutOrNull(50) { claim.await() })
        claim.take("screen")
        assertTrue(withTimeout(2_000) { claim.await() })
        assertEquals("closed", next(), "The stand must not start before the bridge has let the module go")

        claim.take("series")
        claim.release("screen") // The owner swiped the screen away in the middle of a run.
        runtime.start() // And the service was started again, as the launcher icon does.
        assertNull(withTimeoutOrNull(100) { changes.receive() })
        withTimeout(2_000) { claim.await() }
        assertEquals(1, notes.get(), "One entry in the log for the whole time")

        claim.release("series")
        assertEquals("opened", next())
        assertNull(withTimeoutOrNull(50) { claim.await() })
    }

    @Test
    fun `the stand can be opened again`() = withBridge { _, claim ->
        repeat(2) {
            val granted = async { claim.await() }
            claim.take("screen")
            withTimeout(2_000) { granted.await() }
            assertEquals("closed", next())
            claim.release("screen")
            assertEquals("opened", next())
        }
        assertEquals(2, notes.get())
    }

    @Test
    fun `the bridge comes back when the screen is left, even if it is only covered`() = withBridge { _, claim ->
        for (covered in listOf(false, true)) {
            val presence = LabPresence(claim, { covered }, stopSeries = {})
            presence.enter("screen")
            assertEquals("closed", next())
            presence.leave("screen")
            assertEquals("opened", next(), "covered $covered")
        }
    }

    @Test
    fun `leaving the screen stops the series, a dark screen or the call itself does not`() = withBridge { _, claim ->
        val port = LabStreams({ System.nanoTime() / 1_000_000 }, { throw IOException("Synthetic") })
        val lab = RfcommLab(port, LabSeries.FULL, holdActive = false) {}
        var covered = true
        val presence = LabPresence(claim, { covered }, lab::stop)
        presence.enter("screen")
        assertTrue(withTimeout(2_000) { claim.await() })
        assertEquals("closed", next())
        claim.take(lab)
        val series = thread(isDaemon = true) {
            lab.run()
            claim.release(lab)
        }
        presence.leave("screen")
        assertNull(withTimeoutOrNull(150) { changes.receive() }, "The series still needs the module")
        assertTrue(series.isAlive)
        presence.enter("screen")
        covered = false
        presence.leave("screen")
        assertEquals("opened", next())
        series.join(2_000)
        assertFalse(series.isAlive)
    }

    @Test
    fun `the stand is refused a channel that the bridge could not free and may ask again`() = withBridge { _, claim ->
        free.value = false
        claim.take("screen")
        assertFalse(withTimeout(2_000) { claim.await() })
        assertEquals(false, claim.granted.value)
        assertEquals("closed", next())
        claim.release("screen")
        assertNull(withTimeoutOrNull(100) { changes.receive() }, "The bridge needs the same channel")
        assertNull(claim.granted.value)
        free.value = true
        assertEquals("opened", next())
        claim.take("screen")
        assertTrue(withTimeout(2_000) { claim.await() })
    }

    private suspend fun next() = withTimeout(2_000) { changes.receive() }
}
