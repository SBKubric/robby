package com.sbkubric.robby.applets.module

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** One direction of the channel. A read waits for bytes; a write may be made to hang or fail like a Bluetooth socket. */
internal class BytePipe {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val bytes = ArrayDeque<Byte>()
    private var closed = false

    /** Writes wait here, as when the stack takes no more. */
    var held = false
        set(value) = lock.withLock {
            field = value
            changed.signalAll()
        }
    var broken = false
    /** For [input]; zero waits for ever. */
    @Volatile var timeoutMillis = 0L
    val empty: Boolean get() = lock.withLock { bytes.isEmpty() }
    /** Writes that have begun and not returned / the size of each one that has begun. */
    var inWork = 0
        private set
    val sizes = mutableListOf<Int>()

    val output = object : OutputStream() {
        override fun write(octet: Int) = write(byteArrayOf(octet.toByte()), 0, 1)
        override fun write(source: ByteArray, offset: Int, length: Int) = lock.withLock {
            if (broken) throw IOException("synthetic write error")
            sizes += length
            inWork++
            changed.signalAll()
            try {
                while (held && !closed) changed.await()
                if (closed) throw IOException("closed")
                for (i in offset until offset + length) bytes += source[i]
                changed.signalAll()
            } finally {
                inWork--
            }
        }
    }

    val input = object : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
        override fun read(target: ByteArray, offset: Int, length: Int): Int = lock.withLock {
            var left = if (timeoutMillis == 0L) Long.MAX_VALUE else timeoutMillis * 1_000_000
            while (bytes.isEmpty() && !closed) {
                left = changed.awaitNanos(left)
                if (left <= 0 && bytes.isEmpty() && !closed) throw SocketTimeoutException()
            }
            if (bytes.isEmpty()) return -1
            val count = minOf(length, bytes.size)
            repeat(count) { target[offset + it] = bytes.removeFirst() }
            count
        }
    }

    fun awaitWork(): Unit = lock.withLock {
        while (inWork == 0) check(changed.awaitNanos(2_000_000_000) > 0) { "Nothing is being written" }
    }

    fun close() = lock.withLock {
        closed = true
        changed.signalAll()
    }
}

/**
 * The module's end of audio-over-rfcomm.md, section 3, and module-protocol.md, written from the documents alone: it
 * shares no code with the app or `:core`. It is passive: the test decides what to send and when.
 */
internal class ContractModule(private val input: InputStream, private val output: OutputStream) {
    class Record(val type: Int, val body: ByteArray)
    class Control(val type: String, val sid: Long, val body: ByteArray)
    class Sound(val sid: Long, val seq: Long, val slot: Long, val ack: Long, val ulaw: ByteArray)

    lateinit var key: ByteArray
        private set
    private lateinit var controlOut: ByteArray
    private lateinit var controlIn: ByteArray
    private lateinit var audioOut: ByteArray
    private lateinit var audioIn: ByteArray
    private var controlSent = 0
    private var controlHeard = 0
    var audioSent = 0L
        private set
    var audioHeard = 0L
        private set

    /** Records that a wait for another kind has passed over, in order. */
    val sounds = ArrayDeque<Sound>()
    val acks = ArrayDeque<Long>()
    private val controls = ArrayDeque<Control>()

    // --- Records -----------------------------------------------------------------------------------------------------

    fun raw(hex: String) = output.write(hex.hexToByteArray())

    fun record(type: Int, body: ByteArray) =
        output.write(ByteBuffer.allocate(4 + body.size).put(0xa5.toByte()).put(type.toByte()).putShort(body.size.toShort()).put(body).array())

    /** Null when the phone has closed the channel. */
    fun next(): Record? {
        val marker = input.read()
        if (marker < 0) return null
        assertEquals(0xa5, marker)
        val header = exactly(3)
        val length = ByteBuffer.wrap(header, 1, 2).short.toInt() and 0xffff
        val type = header[0].toInt() and 0xff
        val allowed = when (type) {
            0x01 -> length == 38
            0x02 -> length in 1..4096
            0x80 -> length == 40 + 160 || length == 40 + 320
            0x81 -> length == 4
            else -> false
        }
        assertTrue(allowed, "record $type of $length bytes")
        return Record(type, exactly(length))
    }

    private fun exactly(count: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < count) bytes.write(input.read().also { if (it < 0) throw EOFException() })
        return bytes.toByteArray()
    }

    // --- Opening -----------------------------------------------------------------------------------------------------

    fun takeSetup(flags: Int = 0) = assertEquals(flags, anySetup())

    /** The flags of SETUP, whatever they are. */
    fun anySetup(): Int {
        val setup = assertNotNull(next())
        assertEquals(0x01, setup.type)
        assertEquals("5242593202", setup.body.copyOf(5).toHexString())
        key = setup.body.copyOfRange(6, 38)
        return setup.body[5].toInt() and 0xff
    }

    fun line(text: String) = record(0x02, text.toByteArray(Charsets.US_ASCII))

    private fun takeLine(): String {
        val record = assertNotNull(next())
        assertEquals(0x02, record.type)
        val text = record.body.toString(Charsets.US_ASCII)
        assertEquals(text.lastIndex, text.indexOf('\n'))
        return text
    }

    private val clientNonce = ByteArray(32) { (it * 7 + 1).toByte() }

    fun hello() = line("""{"v":1,"type":"hello","nonce":"${encode(clientNonce)}"}""" + "\n")

    /** Everything up to READY. */
    fun shake(flags: Int = 0) {
        takeSetup(flags)
        hello()
        finish()
    }

    fun finish() {
        val challenge = assertNotNull(
            Regex("""\{"v":1,"type":"challenge","nonce":"([^"]+)","proof":"([^"]+)"\}""" + "\n").matchEntire(takeLine()),
        )
        val serverNonce = Base64.getDecoder().decode(challenge.groupValues[1])
        val transcript = "robby-module/handshake".toByteArray() + byteArrayOf(1) + clientNonce + serverNonce
        assertContentEquals(hmac(key, transcript + byteArrayOf(1)), Base64.getDecoder().decode(challenge.groupValues[2]))
        val prk = hmac(clientNonce + serverNonce, key)
        fun derive(label: String) = hmac(prk, "robby-module/v1/$label".toByteArray() + byteArrayOf(1)).copyOf(16)
        controlOut = derive("tcp/c2s")
        controlIn = derive("tcp/s2c")
        audioOut = derive("udp/c2s")
        audioIn = derive("udp/s2c")
        line("""{"v":1,"type":"finish","proof":"${encode(hmac(key, transcript + byteArrayOf(2)))}"}""" + "\n")
    }

    // --- Control -----------------------------------------------------------------------------------------------------

    fun send(type: String, sid: Long, body: ByteArray, seq: Int = controlSent, key: ByteArray = controlOut) {
        controlSent = seq + 1
        val aad = ByteBuffer.allocate(16).put(byteArrayOf(0x52, 0x42, 1, CODES.getValue(type).toByte())).putLong(sid).putInt(seq).array()
        val data = gcm(Cipher.ENCRYPT_MODE, key, seq, aad, body)
        line("""{"v":1,"type":"$type","sid":"%016x","seq":"%08x","data":"${encode(data)}"}""".format(sid, seq) + "\n")
    }

    fun wrongKey() = ByteArray(16)

    /** The next command of the phone; audio met on the way is kept in [sounds] and [acks]. Null at the end. */
    fun control(): Control? {
        while (controls.isEmpty()) if (!pump()) return null
        return controls.removeFirst()
    }

    fun expect(type: String, sid: Long): ByteArray {
        val command = assertNotNull(control(), "The phone closed the channel instead of $type")
        assertEquals(type to sid, command.type to command.sid)
        return command.body
    }

    fun sound(): Sound {
        while (sounds.isEmpty()) assertTrue(pump(), "The phone closed the channel instead of AUDIO")
        return sounds.removeFirst()
    }

    fun ack(): Long {
        while (acks.isEmpty()) assertTrue(pump(), "The phone closed the channel instead of AUDIO_ACK")
        return acks.removeFirst()
    }

    private fun pump(): Boolean {
        val record = next() ?: return false
        when (record.type) {
            0x02 -> controls += parse(record.body.toString(Charsets.US_ASCII))
            0x80 -> sounds += open(record.body)
            0x81 -> acks += ByteBuffer.wrap(record.body).int.toLong() and 0xffffffffL
            else -> error("SETUP twice")
        }
        return true
    }

    private fun parse(line: String): Control {
        val fields = assertNotNull(
            Regex("""\{"v":1,"type":"([a-z_]+)","sid":"([0-9a-f]{16})","seq":"([0-9a-f]{8})","data":"([^"]+)"\}""" + "\n").matchEntire(line), line,
        ).groupValues
        val sid = fields[2].toLong(16)
        assertEquals(controlHeard, fields[3].toInt(16))
        val aad = ByteBuffer.allocate(16).put(byteArrayOf(0x52, 0x42, 1, CODES.getValue(fields[1]).toByte())).putLong(sid)
            .putInt(controlHeard).array()
        return Control(fields[1], sid, gcm(Cipher.DECRYPT_MODE, controlIn, controlHeard++, aad, Base64.getDecoder().decode(fields[4])))
    }

    // --- Audio -------------------------------------------------------------------------------------------------------

    /** [damage] changes the finished body. */
    fun sendSound(sid: Long, slot: Long, ulaw: ByteArray, ack: Long = audioHeard, seq: Long = audioSent, damage: (ByteArray) -> Unit = {}) {
        audioSent = seq + 1
        val aad = ByteBuffer.allocate(24).put(byteArrayOf(0x52, 0x42, 2, 0x80.toByte())).putLong(sid)
            .putInt(seq.toInt()).putInt(slot.toInt()).putInt(ack.toInt()).array()
        record(0x80, (aad + gcm(Cipher.ENCRYPT_MODE, audioOut, seq.toInt(), aad, ulaw)).also(damage))
    }

    fun sendAck(ack: Long = audioHeard) = record(0x81, ByteBuffer.allocate(4).putInt(ack.toInt()).array())

    private fun open(body: ByteArray): Sound {
        val header = ByteBuffer.wrap(body)
        assertEquals(0x52420280, header.int)
        val sid = header.long
        val seq = header.int.toLong() and 0xffffffffL
        assertEquals(audioHeard, seq, "seq must grow by one")
        audioHeard++
        val slot = header.int.toLong() and 0xffffffffL
        val ack = header.int.toLong() and 0xffffffffL
        assertTrue(ack <= audioSent)
        val ulaw = gcm(Cipher.DECRYPT_MODE, audioIn, seq.toInt(), body.copyOf(24), body.copyOfRange(24, body.size))
        return Sound(sid, seq, slot, ack, ulaw)
    }

    private fun gcm(mode: Int, key: ByteArray, seq: Int, aad: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(8) + ByteBuffer.allocate(4).putInt(seq).array()))
            updateAAD(aad)
            doFinal(data)
        }

    private fun hmac(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    companion object {
        private val CODES = mapOf(
            "hfp" to 1, "call" to 2, "ack" to 3, "error" to 4, "answer" to 5, "hangup" to 6,
            "audio_start" to 7, "audio_stop" to 8, "ping" to 9, "check" to 10,
            "fw_query" to 11, "fw_info" to 12, "fw_begin" to 13, "fw_data" to 14, "fw_end" to 15, "fw_status" to 16,
            "dial" to 17, "dial_cancel" to 18, "dial_state" to 19,
        )

        /** ITU-T G.711 µ-law by its table of segments: value `(2m + 33)·2^e − 33` on the 14-bit scale. */
        fun pcm(ulaw: ByteArray): ByteArray = ByteBuffer.allocate(ulaw.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            for (code in ulaw) {
                val bits = 255 - (code.toInt() and 0xff)
                val value = ((2 * (bits % 16) + 33) * (1 shl (bits / 16 % 8)) - 33) * 4
                putShort((if (bits >= 128) -value else value).toShort())
            }
        }.array()
    }
}
