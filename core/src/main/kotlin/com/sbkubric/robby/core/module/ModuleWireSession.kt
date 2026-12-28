package com.sbkubric.robby.core.module

import com.sbkubric.robby.core.module.ModuleWireException.Reason
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class ModuleControlType(internal val code: Byte, internal val wireName: String, private val serverSends: Boolean?) {
    HFP(1, "hfp", false),
    CALL(2, "call", false),
    ACK(3, "ack", false),
    ERROR(4, "error", false),
    ANSWER(5, "answer", true),
    HANGUP(6, "hangup", true),
    AUDIO_START(7, "audio_start", true),
    AUDIO_STOP(8, "audio_stop", true),
    PING(9, "ping", null),
    CHECK(10, "check", true),
    // Only on a channel whose SETUP has offered firmware updates: see [ModuleWireSession.firmware].
    FW_QUERY(11, "fw_query", true),
    FW_INFO(12, "fw_info", false),
    FW_BEGIN(13, "fw_begin", true),
    FW_DATA(14, "fw_data", true),
    FW_END(15, "fw_end", true),
    FW_STATUS(16, "fw_status", false),
    // Only on such a channel as well, and only after `fw_info`: see [DialWire].
    DIAL(17, "dial", true),
    DIAL_CANCEL(18, "dial_cancel", true),
    DIAL_STATE(19, "dial_state", false);

    internal fun allowedFrom(server: Boolean): Boolean = serverSends == null || serverSends == server

    internal val firmware: Boolean get() = this in FW_QUERY..FW_STATUS
    internal val dialling: Boolean get() = this in DIAL..DIAL_STATE

    internal fun validPayload(sessionId: Long, payload: ByteArray): Boolean = when (this) {
        ANSWER, HANGUP -> sessionId > 0
        AUDIO_STOP -> sessionId > 0 && payload.isEmpty()
        CHECK -> sessionId > 0 && payload.size == 4
        AUDIO_START -> sessionId > 0 && payload.size == 2 && (payload[0] != 0.toByte() || payload[1] != 0.toByte())
        PING, FW_QUERY -> sessionId == 0L && payload.isEmpty()
        // The lengths only. What the fields say to each other is checked by FirmwareWire and the update itself.
        FW_INFO -> sessionId == 0L && payload.size in 39..69
        FW_BEGIN -> sessionId == 0L && payload.size in 42..72
        FW_DATA -> sessionId == 0L && payload.size in 9..8 + FirmwareWire.BLOCK_BYTES
        FW_END -> sessionId == 0L && payload.size == 4
        FW_STATUS -> sessionId == 0L && payload.size == 10
        DIAL -> DialWire.outgoing(sessionId) && DialWire.canonical(payload.toString(Charsets.ISO_8859_1))
        DIAL_CANCEL -> DialWire.outgoing(sessionId) && payload.isEmpty()
        DIAL_STATE -> DialWire.outgoing(sessionId) && DialWire.state(payload) != null
        else -> true
    }
}

class ModuleControlFrame internal constructor(
    val type: ModuleControlType,
    val sessionId: Long,
    val sequence: Long,
    val payload: ByteArray,
)

class ModuleAudioFrame internal constructor(
    val sessionId: Long,
    val sequence: Long,
    /** Number of the first 20 ms frame since the start of this call's audio. */
    val slot: Long,
    /** The next `seq` the peer expects from us. */
    val ack: Long,
    /** One or two frames of G.711 µ-law. */
    val ulaw: ByteArray,
)

internal class WireKeys(val controlOut: ByteArray, val controlIn: ByteArray, val audioOut: ByteArray, val audioIn: ByteArray) {
    fun clear() {
        controlOut.fill(0)
        controlIn.fill(0)
        audioOut.fill(0)
        audioIn.fill(0)
    }
}

internal class WireSequence(private var next: Long = 0) {
    fun peek(): Long = next.takeIf { it <= MAX_SEQUENCE } ?: throw ModuleWireException(Reason.EXHAUSTED)

    fun take(): Long = peek().also { next++ }

    companion object {
        const val MAX_SEQUENCE = 0xffff_ffffL
    }
}

/**
 * One authenticated channel. Keep a single reader, and write records in the order they were encoded.
 * Close the channel on disconnect or any error; never retry a partial write.
 */
class ModuleWireSession internal constructor(private val keys: WireKeys, private val server: Boolean) : AutoCloseable {
    private val controlSend = WireSequence()
    private val controlReceive = WireSequence()
    private val audioSend = WireSequence()
    private val audioReceive = WireSequence()
    private var closed = false

    /** Whether this channel knows the `fw_*` and `dial*` records. Set it before the first of them; otherwise they are unknown types. */
    @Volatile var firmware = false

    /** Returns one complete line, including LF. Session ID 0 is reserved for link-level use. */
    @Synchronized
    fun encodeControl(type: ModuleControlType, sessionId: Long, payload: ByteArray): ByteArray {
        requireOpen()
        require(knows(type) && type.allowedFrom(server) && sessionId >= 0 && payload.size <= MAX_CONTROL_PAYLOAD_BYTES)
        require(type.validPayload(sessionId, payload))
        val sequence = reserve(controlSend)
        val data = cryptoOrClose {
            cipher(Cipher.ENCRYPT_MODE, keys.controlOut, sequence, header(type.code, sessionId, sequence)).doFinal(payload)
        }
        val sidHex = sessionId.toString(16).padStart(16, '0')
        val seqHex = sequence.toString(16).padStart(8, '0')
        return WireText.encodeLine(
            """{"v":${ModuleHandshake.VERSION},"type":"${type.wireName}","sid":"$sidHex","seq":"$seqHex","data":"${WireText.base64(data)}"}""",
        )
    }

    /** Consumes one record from a buffered stream; returns null only at clean EOF and closes this codec. */
    fun readControl(input: InputStream): ModuleControlFrame? {
        synchronized(this) { requireOpen() }
        return try {
            val line = WireText.readLine(input)
            if (line == null) {
                close()
                null
            } else {
                parseControl(line)
            }
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    @Synchronized
    private fun parseControl(line: String): ModuleControlFrame {
        // Close before releasing the monitor on a rejected record, so concurrent audio cannot use
        // a rejected session between parser failure and the caller's socket teardown.
        return try {
            decodeControl(line)
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    private fun decodeControl(line: String): ModuleControlFrame {
        requireOpen()
        WireText.requireVersion(line)
        val (_, name, sidHex, seqHex, data) = (CONTROL.matchEntire(line) ?: WireText.badFormat()).groupValues
        val type = ModuleControlType.entries.firstOrNull { it.wireName == name && knows(it) && it.allowedFrom(!server) }
            ?: WireText.badFormat()
        val sessionId = sidHex.toLongOrNull(16) ?: WireText.badFormat()
        val sequence = seqHex.toLong(16)
        if (sequence != controlReceive.peek()) throw ModuleWireException(Reason.SEQUENCE)
        val ciphertext = WireText.unbase64(data)
        if (ciphertext.size !in TAG_BYTES..(TAG_BYTES + MAX_CONTROL_PAYLOAD_BYTES)) WireText.badFormat()
        val payload = open(keys.controlIn, sequence, header(type.code, sessionId, sequence), ciphertext)
            ?: throw ModuleWireException(Reason.AUTHENTICATION)
        if (!type.validPayload(sessionId, payload)) WireText.badFormat()
        controlReceive.take()
        return ModuleControlFrame(type, sessionId, sequence, payload)
    }

    /**
     * The body of one AUDIO record; takes the next `seq` of this channel, so the record must be sent.
     * [slot] and [ack] are described in [ModuleAudioFrame].
     */
    @Synchronized
    fun encodeAudio(sessionId: Long, slot: Long, ack: Long, ulaw: ByteArray): ByteArray {
        requireOpen()
        require(sessionId > 0 && slot in 0..WireSequence.MAX_SEQUENCE && ack in 0..WireSequence.MAX_SEQUENCE)
        require(ulaw.size == FRAME_BYTES || ulaw.size == 2 * FRAME_BYTES)
        val sequence = reserve(audioSend)
        val aad = ByteBuffer.allocate(AUDIO_HEADER_BYTES)
            .putShort(MAGIC).put(AUDIO_VERSION).put(ModuleChannel.AUDIO.toByte())
            .putLong(sessionId).putInt(sequence.toInt()).putInt(slot.toInt()).putInt(ack.toInt()).array()
        return aad + cryptoOrClose { cipher(Cipher.ENCRYPT_MODE, keys.audioOut, sequence, aad).doFinal(ulaw) }
    }

    /**
     * The channel is ordered, so a gap, a repeat or a wrong tag closes this codec. The frame may belong to another
     * call, such as one that has just ended: it is counted here, and the caller drops it.
     */
    @Synchronized
    fun decodeAudio(body: ByteArray): ModuleAudioFrame {
        requireOpen()
        return try {
            openAudio(body)
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    private fun openAudio(body: ByteArray): ModuleAudioFrame {
        if (body.size != audioBytes(1) && body.size != audioBytes(2)) WireText.badFormat()
        val header = ByteBuffer.wrap(body)
        if (header.short != MAGIC || header.get() != AUDIO_VERSION || header.get() != ModuleChannel.AUDIO.toByte()) WireText.badFormat()
        val sessionId = header.long
        if (sessionId <= 0) WireText.badFormat()
        val sequence = header.u32()
        if (sequence != audioReceive.peek()) throw ModuleWireException(Reason.SEQUENCE)
        val slot = header.u32()
        val ack = header.u32()
        val ulaw = open(keys.audioIn, sequence, body.copyOf(AUDIO_HEADER_BYTES), body, AUDIO_HEADER_BYTES)
            ?: throw ModuleWireException(Reason.AUTHENTICATION)
        audioReceive.take()
        return ModuleAudioFrame(sessionId, sequence, slot, ack, ulaw)
    }

    @Synchronized
    override fun close() {
        closed = true
        keys.clear()
    }

    private fun knows(type: ModuleControlType) = firmware || !type.firmware && !type.dialling

    private fun requireOpen() {
        if (closed) throw ModuleWireException(Reason.CLOSED)
    }

    private fun reserve(counter: WireSequence): Long = try {
        counter.take()
    } catch (e: ModuleWireException) {
        close()
        throw e
    }

    private inline fun <T> cryptoOrClose(operation: () -> T): T = try {
        operation()
    } catch (e: GeneralSecurityException) {
        close()
        throw IOException("Module crypto provider error", e)
    }

    private fun open(
        key: ByteArray, sequence: Long, aad: ByteArray, ciphertext: ByteArray, offset: Int = 0,
    ): ByteArray? = cryptoOrClose {
        try {
            cipher(Cipher.DECRYPT_MODE, key, sequence, aad).doFinal(ciphertext, offset, ciphertext.size - offset)
        } catch (_: BadPaddingException) {
            null // Includes AEADBadTagException.
        }
    }

    companion object {
        const val MAX_CONTROL_PAYLOAD_BYTES = 2048
        /** 20 ms of G.711 at 8 kHz. */
        const val FRAME_BYTES = 160
        private const val MAGIC: Short = 0x5242
        private const val AUDIO_VERSION: Byte = 2
        private const val TAG_BYTES = 16
        private const val HEADER_BYTES = 16
        private const val AUDIO_HEADER_BYTES = 24
        private val CONTROL = Regex(
            """\{"v":${ModuleHandshake.VERSION},"type":"([a-z_]{1,16})","sid":"([0-9a-f]{16})","seq":"([0-9a-f]{8})","data":"([A-Za-z0-9+/]+={0,2})"\}""",
        )

        /** Body of an AUDIO record: header, codes, tag. */
        fun audioBytes(frames: Int): Int = AUDIO_HEADER_BYTES + frames * FRAME_BYTES + TAG_BYTES

        private fun ByteBuffer.u32(): Long = int.toLong() and WireSequence.MAX_SEQUENCE

        private fun header(type: Byte, sessionId: Long, sequence: Long): ByteArray = ByteBuffer.allocate(HEADER_BYTES)
            .putShort(MAGIC).put(ModuleHandshake.VERSION.toByte()).put(type).putLong(sessionId).putInt(sequence.toInt()).array()

        private fun cipher(mode: Int, key: ByteArray, sequence: Long, aad: ByteArray): Cipher {
            val iv = ByteBuffer.allocate(12).putLong(0).putInt(sequence.toInt()).array()
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, iv))
                updateAAD(aad)
            }
        }
    }
}
