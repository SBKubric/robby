package com.sbkubric.robby.core.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ModuleRecordsTest {
    private val records = ModuleRecords(mapOf(0x71 to 16..16, 0x72 to 8..8, 0x73 to 36..976, 0x74 to 2..2, 0x80 to (200..360 step 160)))

    @Test
    fun sharedVectorsReadAndWriteByteForByte() {
        for ((hex, type, bodyBytes) in VECTORS) {
            val bytes = hex.hexToByteArray()
            val record = assertNotNull(records.read(ByteArrayInputStream(bytes)))
            assertEquals(type, record.type)
            assertContentEquals(bytes.copyOfRange(4, bytes.size), record.body)
            assertEquals(bodyBytes, record.body.size)
            val output = ByteArrayOutputStream()
            records.write(output, record)
            assertEquals(hex, output.toByteArray().toHexString())
        }
    }

    @Test
    fun recordsArriveOneByteAtATime() {
        val stream = object : InputStream() {
            private val source = ByteArrayInputStream(ALL)
            override fun read(): Int = source.read()
            override fun read(target: ByteArray, offset: Int, length: Int): Int = source.read(target, offset, minOf(1, length))
        }
        assertEquals(VECTORS.map { it.second }, readAll(stream))
    }

    @Test
    fun recordsArriveGluedTogetherAndEndCleanly() {
        val stream = ByteArrayInputStream(ALL)
        assertEquals(VECTORS.map { it.second }, readAll(stream))
        assertNull(records.read(stream))
    }

    @Test
    fun wrongMarkerIsRejectedWithoutSearchingForTheNextOne() {
        val stream = ByteArrayInputStream(byteArrayOf('?'.code.toByte()) + VECTORS[0].first.hexToByteArray())
        assertRejected(stream)
        assertEquals(20, stream.available(), "Nothing after the wrong marker may be consumed")
    }

    @Test
    fun unknownTypeIsRejectedBeforeItsLengthArrives() {
        assertRejected(ByteArrayInputStream("a501".hexToByteArray()))
    }

    @Test
    fun lengthOutsideTheTypeRuleIsRejectedBeforeTheBody() {
        for (header in listOf("a571000f", "a5710011", "a5730023", "a57303d1", "a573ffff", "a5740000", "a58000c9", "a5800118")) {
            assertRejected(ByteArrayInputStream(header.hexToByteArray()))
        }
        // Limits themselves are valid.
        for ((header, size) in listOf("a5730024" to 36, "a57303d0" to 976, "a58000c8" to 200, "a5800168" to 360)) {
            assertEquals(size, records.read(ByteArrayInputStream(header.hexToByteArray() + ByteArray(size)))?.body?.size)
        }
    }

    @Test
    fun truncatedRecordIsNotACleanEnd() {
        val bytes = VECTORS[3].first.hexToByteArray()
        for (size in 1 until bytes.size) assertRejected(ByteArrayInputStream(bytes, 0, size))
    }

    @Test
    fun recordGoesOutInOneWriteAndIsFlushed() {
        val calls = mutableListOf<String>()
        records.write(object : OutputStream() {
            override fun write(octet: Int) { calls += "byte" }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { calls += "write $length" }
            override fun flush() { calls += "flush" }
        }, ModuleRecord(0x74, byteArrayOf(0, 1)))
        assertEquals(listOf("write 6", "flush"), calls)
    }

    @Test
    fun invalidOutgoingRecordNeverReachesTheChannel() {
        val output = ByteArrayOutputStream()
        assertFailsWith<IllegalArgumentException> { records.write(output, ModuleRecord(0x74, ByteArray(3))) }
        assertFailsWith<IllegalArgumentException> { records.write(output, ModuleRecord(0x01, ByteArray(38))) }
        assertEquals(0, output.size())
    }

    private fun readAll(stream: InputStream) = List(VECTORS.size) { assertNotNull(records.read(stream)).type }

    private fun assertRejected(stream: InputStream) {
        assertEquals(ModuleWireException.Reason.FORMAT, assertFailsWith<ModuleWireException> { records.read(stream) }.reason)
    }

    private companion object {
        /** Shared with the firmware: audio-over-rfcomm.md, 2.9. */
        val VECTORS = listOf(
            Triple("a57100105242594c01010001001400cc00cc0800", 0x71, 16),
            Triple("a57200080001000100780001", 0x72, 8),
            Triple("a57300240001000000000005000003e800000004000003840007000005060708090a0b0c0d0e0f10", 0x73, 36),
            Triple("a57400020001", 0x74, 2),
        )
        val ALL = VECTORS.joinToString("") { it.first }.hexToByteArray()
    }
}
