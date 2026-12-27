package com.sbkubric.robby.core.module

import java.io.InputStream
import java.io.OutputStream

/** One record of the module's RFCOMM channel. [type] is an unsigned octet. */
class ModuleRecord(val type: Int, val body: ByteArray)

/**
 * Framing of the module's RFCOMM channel: `A5 | type | body length, big-endian u16 | body`.
 * [bodyLengths] lists every acceptable type with its body lengths. There is no resynchronisation: after any exception
 * close the channel. Keep one reader and one writer per channel.
 */
class ModuleRecords(private val bodyLengths: Map<Int, IntProgression>) {

    /** Blocks for one whole record, however it is split; null only at a clean end between records. */
    fun read(input: InputStream): ModuleRecord? {
        val marker = input.read()
        if (marker < 0) return null
        if (marker != MARKER) WireText.badFormat()
        val type = octet(input)
        if (type !in bodyLengths) WireText.badFormat()
        val length = (octet(input) shl 8) or octet(input)
        if (!accepts(type, length)) WireText.badFormat()
        val body = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val count = input.read(body, filled, length - filled)
            if (count < 0) WireText.badFormat()
            filled += count
        }
        return ModuleRecord(type, body)
    }

    /** Hands the whole record over in a single write, so it cannot be split around another one. */
    fun write(output: OutputStream, record: ModuleRecord) {
        val length = record.body.size
        require(accepts(record.type, length)) { "Invalid module record" }
        val bytes = ByteArray(HEADER_BYTES + length)
        bytes[0] = MARKER.toByte()
        bytes[1] = record.type.toByte()
        bytes[2] = (length shr 8).toByte()
        bytes[3] = length.toByte()
        record.body.copyInto(bytes, HEADER_BYTES)
        output.write(bytes, 0, bytes.size)
        output.flush()
    }

    private fun accepts(type: Int, length: Int): Boolean {
        val allowed = bodyLengths[type] ?: return false
        return length in allowed.first..allowed.last && (length - allowed.first) % allowed.step == 0
    }

    private fun octet(input: InputStream): Int = input.read().also { if (it < 0) WireText.badFormat() }

    companion object {
        const val HEADER_BYTES = 4
        private const val MARKER = 0xa5
    }
}
