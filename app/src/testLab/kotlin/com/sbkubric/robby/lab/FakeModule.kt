package com.sbkubric.robby.lab

import java.nio.ByteBuffer
import kotlin.math.ceil

/**
 * The firmware's side of audio-over-rfcomm.md, 2.3–2.6, written from the document alone: it shares no code with the
 * app's engine or codec. The host supplies time, timers and the byte stream.
 */
internal class FakeModule(private val host: Host) {
    interface Host {
        fun now(): Long
        fun after(millis: Long, action: () -> Unit)
        /** Bytes for the phone; [done] is the firmware's WRITE_EVT. */
        fun write(bytes: ByteArray, done: () -> Unit)
        fun closeChannel()
    }

    class Run(
        val mode: Int, val id: Int, val period: Int, val appSize: Int, val moduleSize: Int, val window: Int, val flags: Int, val start: Long,
    ) {
        val received = mutableListOf<Long>() // Every seq of this run, in order.
        val sentTimes = mutableListOf<Long>() // t_ms of the phone's DATA.
        val echoes = mutableListOf<Long>()
        var stoppedAt: Long? = null
        var sent = 0L
        var skipWin = 0L
        var skipBusy = 0L
        var acked = -1L
        var lastAppTime = 0L
        var receivedAt = 0L
        var reported = -1L
        var lastDataAt = start
        var gapMax = 0L
        var bad = 0
        var bytes = 0L
        val rtt = mutableListOf<Long>()
    }

    // Behaviour under test.
    var sco = false
        private set
    var aclMode = 0
    var ackStatus: (Int) -> Int = { 0 }
    var silentAck = false
    var silentStats: (Int) -> Boolean = { false }
    var sendsEcho = true
    var scoRate = 133
    var mangle: (Run, Long, ByteArray) -> ByteArray = { _, _, bytes -> bytes }
    var extraOnData: (Run, Long) -> ByteArray? = { _, _ -> null }

    val runs = mutableListOf<Run>()
    var rejectedBytes = false
        private set
    private var current: Run? = null
    private var pending = ByteArray(0)
    private var connection = 0
    private var writing = false
    private val control = ArrayDeque<ByteArray>()

    fun connected() {
        val mine = ++connection
        pending = ByteArray(0)
        control.clear()
        writing = false
        current = null
        fun everySecond() {
            if (mine != connection) return
            state()
            host.after(1_000) { everySecond() }
        }
        everySecond()
    }

    fun disconnected() {
        connection++
        current = null
    }

    fun changeSco(active: Boolean) {
        sco = active
        if (connection > 0) state()
    }

    fun changeAcl(mode: Int) {
        aclMode = mode
        state()
    }

    fun onBytes(bytes: ByteArray) {
        pending += bytes
        while (pending.isNotEmpty()) {
            if (pending[0] != 0xa5.toByte()) return reject()
            if (pending.size < 4) return
            val type = pending[1].toInt() and 0xff
            val length = ByteBuffer.wrap(pending, 2, 2).short.toInt() and 0xffff
            val known = when (type) {
                0x71 -> length == 16
                0x73 -> length in 36..976
                0x74 -> length == 2
                0x77 -> length == 6
                else -> false
            }
            if (!known) return reject()
            if (pending.size < 4 + length) return
            val body = pending.copyOfRange(4, 4 + length)
            pending = pending.copyOfRange(4 + length, pending.size)
            when (type) {
                0x71 -> onRun(ByteBuffer.wrap(body))
                0x73 -> onData(body)
                0x74 -> onStop(ByteBuffer.wrap(body).short.toInt() and 0xffff)
                0x77 -> ByteBuffer.wrap(body).let { echo ->
                    val run = current?.takeIf { it.id == (echo.short.toInt() and 0xffff) } ?: return@let
                    val seq = echo.int.toLong() and 0xffffffffL
                    run.echoes += seq
                    run.acked = maxOf(run.acked, seq)
                }
            }
        }
    }

    private fun reject() {
        rejectedBytes = true
        host.closeChannel()
    }

    private fun onRun(body: ByteBuffer) {
        val magic = ByteArray(4).also(body::get)
        val version = body.get().toInt()
        val mode = body.get().toInt()
        val id = body.short.toInt() and 0xffff
        val run = Run(
            mode, id, period = body.short.toInt(), appSize = body.short.toInt(), moduleSize = body.short.toInt(),
            window = body.get().toInt(), flags = body.get().toInt(), start = host.now() + 3,
        )
        val status = when {
            !magic.contentEquals("RBYL".toByteArray()) || version != 1 || run.appSize !in 40..980 || run.moduleSize !in 40..980 -> 1
            current != null -> 2
            else -> ackStatus(id)
        }
        runs += run
        if (silentAck) return
        send(record(0x72, 8) {
            putShort(id.toShort()).put(status.toByte()).put(if (sco) 1 else 0).putShort(if (sco) 60 else 0).put(aclMode.toByte()).put(1)
        })
        if (status != 0) return
        current = run
        host.after(3) { slot(run, 0) }
        if (sendsEcho) watchEcho(run)
    }

    private fun slot(run: Run, index: Long) {
        if (current !== run) return
        when {
            writing || control.isNotEmpty() -> run.skipBusy++
            run.sent - (run.acked + 1) >= run.window -> run.skipWin++
            else -> data(run)
        }
        host.after(run.start + (index + 1) * run.period - host.now()) { slot(run, index + 1) }
    }

    private fun data(run: Run) {
        val seq = run.sent++
        val heard = run.received.lastOrNull()
        val bytes = record(0x73, run.moduleSize - 4) {
            putShort(run.id.toShort()).putShort(0).putInt(seq.toInt()).putInt(clock().toInt())
            putInt(heard?.toInt() ?: -1).putInt(run.lastAppTime.toInt())
            putShort(if (heard == null) 0 else (host.now() - run.receivedAt).coerceAtMost(65_535).toShort()).putShort(0)
            var octet = seq.toInt()
            while (hasRemaining()) put((octet++).toByte())
        }
        run.reported = heard ?: -1
        run.lastDataAt = host.now()
        extraOnData(run, seq)?.let(::send)
        send(mangle(run, seq, bytes))
    }

    private fun watchEcho(run: Run) {
        if (current !== run) return
        val heard = run.received.lastOrNull() ?: -1
        if (heard > run.reported && host.now() - run.lastDataAt >= 100 && !writing) {
            run.reported = heard
            send(record(0x77, 6) { putShort(run.id.toShort()).putInt(heard.toInt()) })
        }
        host.after(10) { watchEcho(run) }
    }

    private fun onData(body: ByteArray) {
        val buffer = ByteBuffer.wrap(body)
        val run = current?.takeIf { it.id == (buffer.short.toInt() and 0xffff) } ?: return
        buffer.short
        val seq = buffer.int.toLong() and 0xffffffffL
        val time = buffer.int.toLong() and 0xffffffffL
        val echo = buffer.int
        val echoTime = buffer.int
        val hold = buffer.short.toInt() and 0xffff
        if (body.size + 4 != run.appSize || seq != (run.received.lastOrNull() ?: -1) + 1 ||
            (24 until body.size).any { body[it] != ((seq + it - 24) and 0xff).toByte() }
        ) run.bad++
        if (run.received.isNotEmpty()) run.gapMax = maxOf(run.gapMax, host.now() - run.receivedAt)
        run.received += seq
        run.sentTimes += time
        run.lastAppTime = time
        run.receivedAt = host.now()
        run.bytes += body.size + 4
        if (echo != -1 && echo > run.acked) {
            run.rtt += ((clock().toInt() - echoTime) - hold).toLong()
            run.acked = echo.toLong()
        }
    }

    private fun onStop(id: Int) {
        val run = current?.takeIf { it.id == id } ?: return
        run.stoppedAt = host.now()
        current = null
        if (silentStats(id)) return
        val elapsed = host.now() - run.start
        val rtt = run.rtt.sorted()
        fun rank(p: Double) = if (rtt.isEmpty()) 0 else rtt[ceil(rtt.size * p).toInt() - 1].toInt()
        send(record(0x76, 52) {
            putShort(id.toShort()).put(1).put(0).putInt(elapsed.toInt())
            putInt(run.sent.toInt()).putInt(run.skipWin.toInt()).putInt(run.skipBusy.toInt())
            putInt(run.received.size).putInt(run.bytes.toInt()).putInt(run.gapMax.toInt())
            putShort(0).putShort(0)
            putShort(rank(0.5).toShort()).putShort(rank(0.95).toShort()).putShort(rank(0.99).toShort()).putShort(rank(1.0).toShort())
            val voice = if (sco) (elapsed * scoRate / 1000).toInt() else 0
            putInt(voice).putInt(voice)
        })
    }

    private fun state() = send(record(0x75, 10) {
        put(if (sco) 1 else 0).put(aclMode.toByte()).putShort(0).putShort(if (sco) 60 else 0).putInt(100_000)
    })

    /** One write in work; DATA never waits here, because a slot is skipped while anything is queued. */
    private fun send(bytes: ByteArray) {
        control += bytes
        if (!writing) next()
    }

    private fun next() {
        val bytes = control.removeFirstOrNull() ?: return
        val mine = connection
        writing = true
        host.write(bytes) {
            if (mine != connection) return@write
            writing = false
            next()
        }
    }

    /** The module's clock has nothing in common with the phone's. */
    private fun clock(): Long = (host.now() + 3_000_000_000L) and 0xffffffffL

    private fun record(type: Int, size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(4 + size).put(0xa5.toByte()).put(type.toByte()).putShort(size.toShort()).apply(fill).array()
}
