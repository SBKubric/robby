import com.sbkubric.robby.core.module.G711
import com.sbkubric.robby.core.module.ModuleAudioFrame
import com.sbkubric.robby.core.module.ModuleChannel as Ch
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType as Type
import com.sbkubric.robby.core.module.ModuleHandshake
import com.sbkubric.robby.core.module.ModuleRecord
import com.sbkubric.robby.core.module.ModuleWireException
import com.sbkubric.robby.core.module.ModuleWireSession
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.concurrent.thread
import kotlin.math.abs

private const val SID1 = 77L
private const val SID2 = 78L
private const val GAP = 320L
private const val PCM = 320
private fun now() = System.nanoTime() / 1_000_000
private fun key() = ByteArray(32) { it.toByte() }

private sealed interface Read {
    class Record(val value: ModuleRecord) : Read
    class Failure(val error: Throwable) : Read
    data object Eof : Read
}

private class Pipe(client: String, private val test: String) : AutoCloseable {
    private val child = ProcessBuilder(client, test).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val output = child.outputStream
    private val queue = LinkedBlockingQueue<Read>(128)
    private val reader = thread(isDaemon = true, name = "loopback-reader-$test") {
        try {
            child.inputStream.buffered().use { input ->
                while (true) queue.put(Read.Record(Ch.FROM_MODULE.read(input) ?: break))
            }
            queue.put(Read.Eof)
        } catch (e: Exception) {
            queue.put(Read.Failure(e))
        }
    }

    fun write(record: ModuleRecord) = Ch.TO_MODULE.write(output, record)
    private fun next(timeout: Long): Read = checkNotNull(queue.poll(timeout, MILLISECONDS)) { "$test: no record/EOF within ${timeout}ms" }
    fun record(timeout: Long = 1500): ModuleRecord = when (val message = next(timeout)) {
        is Read.Record -> message.value
        is Read.Failure -> throw message.error
        Read.Eof -> error("$test: premature EOF")
    }

    fun handshake(k: ByteArray, flags: Int = 0): ModuleWireSession {
        val by = now() + 5000
        // A window the app can ask for goes through the app's own encoder; any other
        // SETUP byte under test is pinned by hand.
        val setup = Ch.setup(k, if (flags in Ch.WINDOWS) flags else Ch.FIRST_WINDOW)
        if (flags in Ch.WINDOWS) check(setup.body[5].toInt() == if (flags == Ch.FIRST_WINDOW) 0 else flags)
        else setup.body[5] = flags.toByte()
        write(setup)
        val lineInput = object : InputStream() {
            private var line = byteArrayOf()
            private var i = 0
            override fun read(): Int {
                if (i == line.size) {
                    val record = record((by - now()).coerceAtLeast(1))
                    check(record.type == Ch.LINE) { "Expected LINE in HANDSHAKE, got ${record.type}" }
                    line = Ch.checkLine(record.body)
                    i = 0
                }
                return line[i++].toInt() and 0xff
            }
        }
        val lineOutput = object : OutputStream() {
            override fun write(b: Int) = error("Wire must send one complete LINE")
            override fun write(b: ByteArray, off: Int, len: Int) = write(Ch.line(b.copyOfRange(off, off + len)))
        }
        return ModuleHandshake.accept(k, lineInput, lineOutput).also { check(now() < by) }
    }

    fun eof(timeout: Long = 1_500) {
        check(next(timeout) === Read.Eof) { "$test: expected EOF, not another record" }
        check(child.waitFor(1500, MILLISECONDS) && child.exitValue() == 0) { "$test: C exited incorrectly" }
    }
    fun finish() { output.close(); eof() }

    fun finishAfterBadAudio() {
        output.close()
        // The sender can still have AUDIO in the pipe when the receiver
        // rejects a record. There were no ACKs: at most one window can follow.
        val by = now() + 1500
        repeat(7) {
            when (val message = next((by - now()).coerceAtLeast(1))) {
                is Read.Record -> check(message.value.type == Ch.AUDIO) { "$test: unexpected tail record" }
                is Read.Failure -> throw message.error
                Read.Eof -> {
                    check(child.waitFor(1500, MILLISECONDS) && child.exitValue() == 0) { "$test: C exited incorrectly" }
                    return
                }
            }
        }
        error("$test: no EOF within one AUDIO window")
    }
    override fun close() {
        if (child.isAlive) child.destroyForcibly()
        child.waitFor(1500, MILLISECONDS)
        reader.interrupt()
        reader.join(1500)
        runCatching { output.close() }
    }
}

private fun sample(direction: Int, sid: Long, slot: Long, i: Int) =
    ((137 * slot + 173 * i + 997 * direction + 113 * (sid % 97)) % 15001).toInt() - 7500

private fun pcm(sid: Long, slot: Long, frames: Int) = ByteArray(frames * PCM).also { out ->
    repeat(frames) { f ->
        repeat(PCM / 2) { i ->
            val value = sample(1, sid, slot + f, i)
            out[f * PCM + i * 2] = value.toByte()
            out[f * PCM + i * 2 + 1] = (value shr 8).toByte()
        }
    }
}

private fun verifyAudio(f: ModuleAudioFrame, sid: Long, frames: Int) {
    check(f.sessionId == sid && f.ulaw.size == frames * 160)
    val got = G711.decode(f.ulaw)
    repeat(frames) { n ->
        repeat(PCM / 2) { i ->
            val at = n * PCM + 2 * i
            val value = (got[at].toInt() and 0xff) or (got[at + 1].toInt() shl 8)
            check(abs(value - sample(0, sid, f.slot + n, i)) <= 132) {
                "Kotlin PCM: sid=$sid slot=${f.slot + n} sample=$i got=$value"
            }
        }
    }
}

// :core has framing and the Wire codec, not the Android media scheduler.
// This driver controls timing/window/ACKs explicitly to expose boundary cases.
private class Phone(private val pipe: Pipe, val wire: ModuleWireSession, private val window: Int = 6) {
    var tx = 0L; private set
    var rx = 0L; private set
    var confirmed = 0L; private set
    private var controlRx = 0L
    private val flight = ArrayDeque<Int>()
    val outstanding get() = flight.sum()

    fun command(type: Type, sid: Long = 0, body: ByteArray = byteArrayOf()) =
        pipe.write(Ch.line(wire.encodeControl(type, sid, body)))

    fun control(r: ModuleRecord): ModuleControlFrame {
        check(r.type == Ch.LINE)
        val f = checkNotNull(wire.readControl(Ch.checkLine(r.body).inputStream()))
        check(f.sequence == controlRx++)
        return f
    }

    private fun acknowledge(n: Long) {
        check(n in confirmed..tx) { "C AUDIO ack=$n outside [$confirmed,$tx]" }
        repeat((n - confirmed).toInt()) { flight.removeFirst() }
        confirmed = n
    }

    fun receiveAck(r: ModuleRecord) {
        check(r.type == Ch.AUDIO_ACK) { "Expected standalone AUDIO_ACK, got ${r.type}" }
        acknowledge(Ch.audioAck(r))
    }

    fun sendAck() = pipe.write(Ch.audioAck(rx))

    fun readAudio(r: ModuleRecord, sid: Long, frames: Int): ModuleAudioFrame {
        check(r.type == Ch.AUDIO)
        val f = wire.decodeAudio(r.body)
        check(f.sequence == rx++)
        acknowledge(f.ack)
        verifyAudio(f, sid, frames)
        return f
    }

    fun audioRecord(): ModuleRecord {
        while (true) {
            val r = pipe.record()
            if (r.type == Ch.AUDIO_ACK) receiveAck(r) else return r.also { check(it.type == Ch.AUDIO) }
        }
    }

    fun sendAudio(sid: Long, slot: Long, frames: Int, ack: Long = rx): Boolean {
        if (outstanding + frames > window) return false
        val body = wire.encodeAudio(sid, slot, ack, G711.encode(pcm(sid, slot, frames)))
        pipe.write(ModuleRecord(Ch.AUDIO, body))
        ++tx
        flight.addLast(frames)
        return true
    }

    fun initial() {
        val state = List(2) { control(pipe.record()) }.associateBy { it.type }
        check(state.keys == setOf(Type.HFP, Type.CALL))
        check(state.getValue(Type.HFP).let { it.sessionId == 0L && it.payload.contentEquals(byteArrayOf(1)) })
        check(state.getValue(Type.CALL).let { it.sessionId == 0L && it.payload.contentEquals(ByteArray(6)) })
    }

    private fun verifyReply(f: ModuleControlFrame, expect: Type, command: Int, sid: Long) {
        check(f.type == expect && f.sessionId == sid && f.payload.contentEquals(byteArrayOf(command.toByte(), 0, 0, 0, 5)))
    }

    fun start(sid: Long, codec: Int, frames: Int, expect: Type = Type.ACK) {
        command(Type.AUDIO_START, sid, byteArrayOf(codec.toByte(), frames.toByte()))
        // No AUDIO before the module's ACK in this clean run.
        verifyReply(control(pipe.record()), expect, 7, sid)
    }

    fun probeZeroStart(sid: Long) {
        val result = runCatching { wire.encodeControl(Type.AUDIO_START, sid, byteArrayOf(0, 0)) }
        if (result.exceptionOrNull() is IllegalArgumentException) {
            println("interop note: Kotlin codec rejects AUDIO_START 00 00 before the module can reply ERROR")
        } else {
            pipe.write(Ch.line(result.getOrThrow()))
            verifyReply(control(pipe.record()), Type.ERROR, 7, sid)
        }
    }

    fun stopWithTail(sid: Long, frames: Int, oldSlot: Long) {
        val tail = audioRecord() // Already emitted by C, still unconsumed by the codec (in flight).
        command(Type.AUDIO_STOP, sid)
        // Fault injection, not normal send policy: the other direction can also have bytes in flight.
        check(sendAudio(sid, oldSlot, frames))
        readAudio(tail, sid, frames) // Authenticate/count, don't play a stopped call.
        while (true) {
            val record = pipe.record()
            when (record.type) {
                Ch.AUDIO -> readAudio(record, sid, frames)
                Ch.AUDIO_ACK -> receiveAck(record)
                else -> {
                    val f = control(record)
                    if (f.type == Type.PING) continue
                    verifyReply(f, Type.ACK, 8, sid)
                    break
                }
            }
        }
        sendAck()
        // C can also send its now-due idle PING after STOP.
        while (confirmed < tx) {
            val r = pipe.record()
            if (r.type == Ch.LINE) check(control(r).type == Type.PING) else receiveAck(r)
        }
        check(outstanding == 0)
    }
}

private fun duplex(client: String, flags: Int = 0) = Pipe(client, if (flags == 0) "duplex" else "duplex-w9").use { pipe ->
    val started = now()
    val window = if (flags == 0) 6 else flags
    pipe.handshake(key(), flags).use { wire ->
        val phone = Phone(pipe, wire, window)
        phone.initial()
        check(now() - started < 5000 && phone.tx == 0L && phone.rx == 0L)
        val idle = now()
        check(phone.control(pipe.record(5600)).type == Type.PING)
        val pingMillis = now() - idle
        check(pingMillis in 4600..5350) { "Idle PING after ${pingMillis}ms" }
        phone.command(Type.PING)
        phone.start(SID1, 2, 1, Type.ERROR) // Invalid codec, not a closed channel.
        phone.probeZeroStart(SID1)
        phone.start(SID1, 1, 1)

        var slot = 0L
        repeat(330) {
            val f = phone.readAudio(phone.audioRecord(), SID1, 1)
            check(f.slot == slot) { "C steady audio slot=${f.slot}, expected $slot" }
            check(phone.tx == if (slot > GAP) slot - 1 else slot)
            if (slot != GAP) check(phone.sendAudio(SID1, slot, 1))
            ++slot
        }
        check(phone.rx == 330L && phone.tx == 329L)

        // Freeze the advertised ack in both directions. Let C fill its window
        // before sending more from Kotlin, so C cannot piggyback the new ACKs.
        phone.sendAck()
        val frozen = phone.rx
        repeat(window) { check(phone.readAudio(phone.audioRecord(), SID1, 1).slot == slot + it) }
        check(phone.outstanding == 0)
        repeat(window) {
            check(phone.sendAudio(SID1, slot++, 1, ack = frozen))
            if (it != window - 1) Thread.sleep(20)
        }
        check(phone.outstanding == window)
        val blockedSeq = phone.tx
        check(!phone.sendAudio(SID1, slot++, 1, ack = frozen) && phone.tx == blockedSeq)
        // If C sends anything other than explicit ACK now, the C window did not close.
        while (phone.confirmed < blockedSeq) phone.receiveAck(pipe.record())
        check(phone.outstanding == 0)
        phone.sendAck() // Release C, which must skip the elapsed slots, not send a burst.
        val resumed = phone.readAudio(phone.audioRecord(), SID1, 1)
        check(resumed.slot > frozen + window - 1)
        check(phone.sendAudio(SID1, slot++, 1))
        phone.stopWithTail(SID1, 1, slot)

        val firstRx = phone.rx
        val firstTx = phone.tx
        phone.start(SID2, 1, 2)
        repeat(12) { n ->
            val f = phone.readAudio(phone.audioRecord(), SID2, 2)
            check(f.sequence == firstRx + n && f.slot == 2L * n)
            check(phone.tx == firstTx + n && phone.sendAudio(SID2, f.slot, 2))
        }
        phone.stopWithTail(SID2, 2, 24)
        println("duplex W=$window: 330/329 steady records; skipped slot $GAP, both windows reopened, STOP tails, persistent seq and frames=2")
        pipe.finish()
    }
}

private fun bad(client: String, test: String) = Pipe(client, test).use peer@ { pipe ->
    when (test) {
        "rby1" -> pipe.write(Ch.setup(key(), Ch.FIRST_WINDOW).also { it.body[3] = '1'.code.toByte() })
        "wrong-handshake-record" -> {
            pipe.write(Ch.setup(key(), Ch.FIRST_WINDOW))
            check(Ch.checkLine(pipe.record().also { check(it.type == Ch.LINE) }.body).decodeToString().contains("\"hello\""))
            pipe.write(Ch.audioAck(0))
        }
        else -> pipe.handshake(key()).use { wire ->
            val phone = Phone(pipe, wire)
            phone.initial()
            when (test) {
                "bad-tag", "seq-gap" -> {
                    val ulaw = G711.encode(pcm(SID1, 0, 1))
                    if (test == "seq-gap") wire.encodeAudio(SID1, 0, 0, ulaw) // Commit seq=0, drop it on the carrier.
                    val body = wire.encodeAudio(SID1, 1, 0, ulaw)
                    if (test == "bad-tag") body[body.lastIndex] = (body.last().toInt() xor 1).toByte()
                    pipe.write(ModuleRecord(Ch.AUDIO, body))
                }
                "ack-too-high" -> pipe.write(Ch.audioAck(1))
                "stop-body" -> {
                    // The updated Kotlin encoder should reject this locally. The
                    // older checked-out core still sends it and C must reject it.
                    val invalid = runCatching { wire.encodeControl(Type.AUDIO_STOP, SID1, byteArrayOf(1)) }
                    if (invalid.exceptionOrNull() is IllegalArgumentException) {
                        pipe.finish()
                        println("stop-body: rejected by Kotlin before transmission")
                        return@peer
                    }
                    pipe.write(Ch.line(invalid.getOrThrow()))
                }
                else -> error("Unknown case: $test")
            }
        }
    }
    pipe.eof()
    println("$test: peer closed (EOF)")
}

private fun timeout(client: String, test: String) = Pipe(client, test).use { pipe ->
    pipe.handshake(key()).use { wire ->
        val phone = Phone(pipe, wire)
        phone.initial()
        phone.start(SID1, 1, 1)
        val active = now()
        if (test == "window-timeout") repeat(6) { check(phone.readAudio(phone.audioRecord(), SID1, 1).slot == it.toLong()) }
        pipe.eof(4200)
        println("$test: EOF after ${now() - active}ms with no more phone records")
    }
}

private fun reverse(client: String, test: String) = Pipe(client, test).use { pipe ->
    pipe.handshake(key()).use { wire ->
        val phone = Phone(pipe, wire)
        phone.initial()
        phone.start(SID1, 1, 1)
        val bad = phone.audioRecord()
        val expected = if (test == "reverse-tag") ModuleWireException.Reason.AUTHENTICATION else ModuleWireException.Reason.SEQUENCE
        check((runCatching { wire.decodeAudio(bad.body) }.exceptionOrNull() as? ModuleWireException)?.reason == expected)
        val closed = runCatching { wire.encodeControl(Type.PING, 0, byteArrayOf()) }.exceptionOrNull()
        check((closed as? ModuleWireException)?.reason == ModuleWireException.Reason.CLOSED)
        pipe.finishAfterBadAudio() // Production ModuleLink closes the carrier after the codec error too.
        println("$test: Kotlin rejected $expected and closed its codec and pipe")
    }
}

fun main(args: Array<String>) {
    val client = args.first()
    val cases = args.drop(1).ifEmpty {
        listOf("duplex", "bad-tag", "seq-gap", "ack-too-high", "wrong-handshake-record", "rby1", "stop-body",
            "reverse-tag", "reverse-seq", "window-timeout", "audio-timeout")
    }
    for (test in cases) when (test) {
        "duplex" -> duplex(client)
        "duplex-w9" -> duplex(client, flags = 9)
        "reverse-tag", "reverse-seq" -> reverse(client, test)
        "window-timeout", "audio-timeout" -> timeout(client, test)
        else -> bad(client, test)
    }
    println("C ↔ Kotlin local stream: ${cases.size} cases completed")
}
