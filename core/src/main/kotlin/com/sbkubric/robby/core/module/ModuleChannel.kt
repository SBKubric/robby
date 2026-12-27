package com.sbkubric.robby.core.module

import java.nio.ByteBuffer

/** The records of the module's channel. The channel carries one SETUP, one handshake and one set of keys. */
object ModuleChannel {
    const val SETUP = 0x01
    /** One Wire v1 line together with its LF. */
    const val LINE = 0x02
    const val AUDIO = 0x80
    const val AUDIO_ACK = 0x81

    private val line = 1..WireText.MAX_LINE_BYTES
    private val audio = ModuleWireSession.audioBytes(1)..ModuleWireSession.audioBytes(2) step ModuleWireSession.FRAME_BYTES

    val FROM_MODULE = ModuleRecords(mapOf(LINE to line, AUDIO to audio, AUDIO_ACK to 4..4))
    val TO_MODULE = ModuleRecords(mapOf(SETUP to 38..38, LINE to line, AUDIO to audio, AUDIO_ACK to 4..4))

    /** Unconfirmed frames of sound that a module allows if SETUP does not say otherwise; the first firmware knows no other. */
    const val FIRST_WINDOW = 6
    /** The module's queue of Bluetooth events has no room for more. */
    val WINDOWS = FIRST_WINDOW..12

    /** [firmware]: offers the `fw_*` records for this channel. A module that does not know them closes it before `hello`. */
    fun setup(key: ByteArray, window: Int, firmware: Boolean = false): ModuleRecord {
        require(key.size == ModuleHandshake.MODULE_KEY_BYTES) { "Expected a 32-byte module key" }
        require(window in WINDOWS) { "Expected a window of $WINDOWS frames" }
        val flags = (if (window == FIRST_WINDOW) 0 else window) or (if (firmware) FIRMWARE_FLAG else 0)
        // Magic, version and flags.
        return ModuleRecord(SETUP, "RBY2".toByteArray(Charsets.US_ASCII) + byteArrayOf(2, flags.toByte()) + key)
    }

    fun line(bytes: ByteArray): ModuleRecord = ModuleRecord(LINE, checkLine(bytes))

    /** Exactly one LF, the last byte: two lines in a record, or one in two, are not a line. */
    fun checkLine(body: ByteArray): ByteArray {
        if (body.isEmpty() || body.indexOf(LF) != body.lastIndex) WireText.badFormat()
        return body
    }

    /** [ack]: the next audio `seq` expected from the peer. */
    fun audioAck(ack: Long): ModuleRecord = ModuleRecord(AUDIO_ACK, ByteBuffer.allocate(4).putInt(ack.toInt()).array())

    fun audioAck(record: ModuleRecord): Long = ByteBuffer.wrap(record.body).int.toLong() and 0xffff_ffffL

    private const val FIRMWARE_FLAG = 0x80
    private const val LF: Byte = 10
}
