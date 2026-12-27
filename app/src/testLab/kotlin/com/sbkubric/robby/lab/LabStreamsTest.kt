package com.sbkubric.robby.lab

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real reader and writer threads over a pair of pipes. The clock runs [SPEED] times faster than the wall. */
class LabStreamsTest {
    private val origin = System.nanoTime()
    private val clock = { (System.nanoTime() - origin) * SPEED / 1_000_000 }
    private val moduleThread: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it).apply { isDaemon = true } }
    private val sockets = mutableListOf<PipeSocket>()

    @AfterTest
    fun shutDown() {
        moduleThread.shutdownNow()
        sockets.forEach { it.close() }
    }

    @Test
    fun `a whole run passes through the reader and writer threads`() {
        val socket = PipeSocket()
        val module = attach(socket)
        val report = RfcommLab(streams { socket }, LabSeries(sco = false, waitMs = 30_000, runs = listOf(SPEC)), false) {}.run()
        assertEquals(LabSeriesEnd.DONE, report.end)
        val result = report.runs.single()
        val seen = module.runs.single()
        assertEquals(LabRunEnd.DONE, result.end)
        assertEquals(0, result.app.bad + seen.bad)
        assertEquals((0L until result.app.sent).toList(), seen.received)
        assertEquals(assertNotNull(result.stats).sent, result.app.records + result.tailRecords)
        assertEquals(250, result.app.sent + result.app.skipWin + result.app.skipBusy + result.app.skipLate)
        assertTrue(result.app.sent > 20, "Hardly anything was sent: ${result.app.sent}")
        assertTrue(socket.closed.await(1, TimeUnit.SECONDS), "The series must release the channel")
    }

    @Test
    fun `a foreign byte closes the channel and is told apart from a disconnect`() {
        for ((octets, bad) in listOf("3f" to true, "a50100260000" to true, "" to false)) {
            val socket = PipeSocket()
            val port = streams { socket }
            port.open(1)
            assertIs<LabEvent.Opened>(port.poll(clock() + WAIT))
            socket.toPhone.write(octets.hexToByteArray())
            if (bad) socket.toPhone.flush() else socket.toPhone.close()
            val lost = assertIs<LabEvent.Lost>(port.poll(clock() + WAIT))
            assertEquals(bad, lost.badRecord, "'$octets'")
            assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
            assertNull(port.poll(clock() + 200), "The loss is reported once")
        }
    }

    @Test
    fun `a failed write is a lost channel`() {
        val socket = PipeSocket(output = object : OutputStream() {
            override fun write(octet: Int) = throw IOException("gone")
        })
        val port = streams { socket }
        port.open(7)
        assertIs<LabEvent.Opened>(port.poll(clock() + WAIT))
        port.send(LabWire.stop(1))
        assertEquals(7, assertIs<LabEvent.Lost>(port.poll(clock() + WAIT)).channel)
    }

    /**
     * Like `BluetoothSocket` of Android 12: connect() first asks the Bluetooth service for a descriptor. close() that comes
     * before the answer finds nothing to close, and the descriptor stays open for good.
     */
    private class StagedSocket : LabSocket {
        val asked = CountDownLatch(1)
        val serviceReturns = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var descriptorOpen = false
        @Volatile private var stream: InputStream? = null

        override val input: InputStream get() = stream ?: throw IOException("not connected")
        override val output: OutputStream get() = throw IOException("not connected")
        override fun connect() {
            asked.countDown()
            serviceReturns.await()
            descriptorOpen = true
            if (closed.count == 0L) throw IOException("closed")
            stream = InputStream.nullInputStream()
            closed.await() // The module does not answer.
            throw IOException("closed")
        }
        override fun close() {
            if (stream != null) descriptorOpen = false
            closed.countDown()
        }
    }

    @Test
    fun `closing abandons a connect that does not return`() {
        val socket = StagedSocket().apply { serviceReturns.countDown() }
        val port = streams { socket }
        port.open(1)
        while (!socket.descriptorOpen) Thread.sleep(1)
        port.close()
        assertTrue(socket.closed.await(2, TimeUnit.SECONDS))
        port.awaitClosed()
        assertFalse(socket.descriptorOpen)
        assertNull(port.poll(clock() + 200), "A channel closed by the stand reports nothing more")
    }

    @Test
    fun `a socket that has nothing to close yet is closed later, and only then the channel is free`() {
        val sockets = List(2) { StagedSocket() }
        val opened = AtomicInteger()
        val port = streams { sockets[opened.getAndIncrement()] }
        port.open(1)
        assertTrue(sockets[0].asked.await(2, TimeUnit.SECONDS))
        port.close()
        assertFalse(sockets[0].closed.await(150, TimeUnit.MILLISECONDS), "Closed while connect() was waiting for the service")
        port.open(2)
        assertFalse(sockets[1].asked.await(150, TimeUnit.MILLISECONDS), "A second channel to the module")
        assertEquals(1, opened.get())
        sockets[0].serviceReturns.countDown()
        assertTrue(sockets[1].asked.await(2, TimeUnit.SECONDS))
        assertFalse(sockets[0].descriptorOpen)

        port.close()
        val free = CountDownLatch(1)
        thread(isDaemon = true) { port.awaitClosed(); free.countDown() }
        assertFalse(free.await(150, TimeUnit.MILLISECONDS), "The bridge would open a channel of its own")
        sockets[1].serviceReturns.countDown()
        assertTrue(free.await(2, TimeUnit.SECONDS))
        assertFalse(sockets[1].descriptorOpen)
    }

    @Test
    fun `a refused permission is a lost channel, not a crash`() {
        val port = streams { throw SecurityException("BLUETOOTH_CONNECT") }
        port.open(1)
        assertIs<LabEvent.Lost>(port.poll(clock() + WAIT))
    }

    @Test
    fun `waking ends a long wait and every worker thread is prepared`() {
        val prepared = AtomicInteger()
        val socket = PipeSocket()
        val port = LabStreams(clock, { socket }, { prepared.incrementAndGet() })
        port.open(1)
        assertIs<LabEvent.Opened>(port.poll(clock() + WAIT))
        thread(isDaemon = true) { port.wake() }
        assertEquals(LabEvent.Wake, port.poll(clock() + WAIT))
        port.send(LabWire.stop(1))
        assertIs<LabEvent.Written>(port.poll(clock() + WAIT))
        assertEquals(2, prepared.get())
        port.close()
    }

    private fun streams(socket: () -> LabSocket) = LabStreams(clock, socket)

    private fun attach(socket: PipeSocket): FakeModule {
        lateinit var module: FakeModule
        module = FakeModule(object : FakeModule.Host {
            override fun now() = clock()
            override fun after(millis: Long, action: () -> Unit) {
                moduleThread.schedule(action, millis.coerceAtLeast(0) * 1_000 / SPEED, TimeUnit.MICROSECONDS)
            }
            override fun write(bytes: ByteArray, done: () -> Unit) {
                try {
                    socket.toPhone.write(bytes)
                    socket.toPhone.flush()
                    moduleThread.execute(done)
                } catch (_: IOException) {
                    module.disconnected()
                }
            }
            override fun closeChannel() = socket.close()
        })
        socket.onConnect = {
            moduleThread.execute(module::connected)
            thread(isDaemon = true) {
                val chunk = ByteArray(97) // Never a record boundary.
                try {
                    while (true) {
                        val count = socket.fromPhone.read(chunk)
                        if (count < 0) break
                        val bytes = chunk.copyOf(count)
                        moduleThread.execute { module.onBytes(bytes) }
                    }
                } catch (_: Exception) {
                    // The phone closed the channel, or the test is over.
                }
            }
        }
        return module
    }

    private inner class PipeSocket(output: OutputStream? = null) : LabSocket {
        override val input = PipedInputStream(65_536)
        val toPhone = PipedOutputStream(input)
        val fromPhone = PipedInputStream(65_536)
        private val pipe = PipedOutputStream(fromPhone)
        override val output: OutputStream = output ?: pipe
        val closed = CountDownLatch(1)
        var onConnect: () -> Unit = {}

        init { sockets += this }

        override fun connect() = onConnect()
        override fun close() {
            closed.countDown()
            runCatching { toPhone.close() }
            runCatching { pipe.close() }
            runCatching { fromPhone.close() }
        }
    }

    private companion object {
        const val SPEED = 10L
        const val WAIT = 20_000L // Two real seconds; reached only by a failing test.
        val SPEC = LabRunSpec(mode = 1, seconds = 5, size = 204, periodMs = 20, window = 8)
    }
}
