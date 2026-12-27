package com.sbkubric.robby.lab

import com.sbkubric.robby.core.module.ModuleRecord
import com.sbkubric.robby.core.module.ModuleRecords
import com.sbkubric.robby.core.module.ModuleWireException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LabWireTest {
    private val g711 = LabRunSpec(mode = 1, seconds = 60, size = 204, periodMs = 20, window = 8)

    @Test
    fun `outgoing records match the shared vectors`() {
        assertEquals(RUN, sent(LabWire.run(g711, run = 1, holdActive = false)))
        assertEquals(DATA, sent(LabWire.data(size = 40, run = 1, seq = 5, sentAt = 1000, echoSeq = 4, echoAt = 900, holdMs = 7)))
        assertEquals(STOP, sent(LabWire.stop(1)))
        assertEquals("a577000600010000000c", sent(LabWire.echo(1, 12)))
    }

    @Test
    fun `holding the ACL active is bit 0 of the RUN flags and changes nothing else`() {
        assertEquals(RUN.dropLast(2) + "01", sent(LabWire.run(g711, run = 1, holdActive = true)))
    }

    @Test
    fun `incoming records match the shared vectors`() {
        assertEquals(LabMessage.Ack(run = 1, status = 0, sco = true, scoPacket = 120, aclMode = 0, version = 1), received(ACK))
        val data = assertIs<LabMessage.Data>(received(DATA))
        assertEquals(listOf<Any?>(1, 5L, 1000L, 4L, 900L, 7, 40), with(data) { listOf<Any?>(run, seq, sentAt, echoSeq, echoAt, holdMs, size) })
        assertTrue(data.fillValid)
        assertEquals(LabMessage.Echo(1, 12), received("a577000600010000000c"))
    }

    @Test
    fun `nothing received yet is ffffffff and zero`() {
        val record = LabWire.data(size = 40, run = 1, seq = 0, sentAt = 1, echoSeq = null, echoAt = 0, holdMs = 0)
        assertEquals("ffffffff00000000", record.body.copyOfRange(12, 20).toHexString())
        assertEquals(null, assertIs<LabMessage.Data>(LabWire.parse(record)).echoSeq)
    }

    @Test
    fun `hold time saturates and the clock keeps its low 32 bits`() {
        val body = LabWire.data(size = 40, run = 1, seq = 1, sentAt = 0x1_0000_0002, echoSeq = 0, echoAt = 0xffff_ffff, holdMs = 70_000).body
        assertEquals("00000002" + "00000000" + "ffffffff" + "ffff", body.copyOfRange(8, 22).toHexString())
    }

    @Test
    fun `a single damaged fill byte is noticed`() {
        for (index in listOf(24, 100, 199)) {
            val body = LabWire.data(size = 204, run = 1, seq = 250, sentAt = 1, echoSeq = null, echoAt = 0, holdMs = 0).body
            assertTrue(assertIs<LabMessage.Data>(LabWire.parse(ModuleRecord(0x73, body))).fillValid)
            body[index] = (body[index] + 1).toByte()
            assertFalse(assertIs<LabMessage.Data>(LabWire.parse(ModuleRecord(0x73, body))).fillValid, "byte $index")
        }
    }

    @Test
    fun `STATE and the 52 bytes of STATS keep their order and unsigned values`() {
        assertEquals(
            LabMessage.State(sco = true, aclMode = 2, aclInterval = 798, scoPacket = 60, heapMin = 0x89ab_cdefL),
            received("a575000a" + "01" + "02" + "031e" + "003c" + "89abcdef"),
        )
        val stats = assertIs<LabMessage.Stats>(received(
            "a5760034" + "0102" + "01" + "00" + "0000ea60" + "00000001" + "00000002" + "00000003" + "00000004" + "fffffff0" +
                "00000006" + "0007" + "0008" + "0009" + "000a" + "000b" + "ffff" + "0000000c" + "0000000d",
        ))
        assertEquals(
            LabMessage.Stats(
                run = 0x102, elapsedMs = 60_000, sent = 1, skipWin = 2, skipBusy = 3, records = 4, bytes = 0xffff_fff0L,
                gapMax = 6, qdP95 = 7, qdP99 = 8, rttP50 = 9, rttP95 = 10, rttP99 = 11, rttMax = 0xffff, scoReceived = 12, scoSent = 13,
            ),
            stats,
        )
    }

    @Test
    fun `the module may send only its own records of the exact length`() {
        for (hex in listOf(RUN, STOP, "a50100260000", "a5720007", "a575000b", "a5760033", "a5770005", "a5730023", "a57303d1")) {
            assertFailsWith<ModuleWireException>(hex) { LabWire.INCOMING.read(ByteArrayInputStream(hex.hexToByteArray())) }
        }
    }

    @Test
    fun `every DATA size of the plan fits the format`() {
        for (spec in LabSeries.FULL.runs) {
            val bytes = sent(LabWire.data(spec.size, run = 1, seq = 0, sentAt = 0, echoSeq = null, echoAt = 0, holdMs = 0)).hexToByteArray()
            assertEquals(spec.size, bytes.size)
            assertContentEquals(bytes.copyOfRange(4, bytes.size), assertNotNull(LabWire.INCOMING.read(ByteArrayInputStream(bytes))).body)
        }
    }

    @Test
    fun `the plans follow the contract and the owner's order`() {
        fun LabSeries.table() = runs.map { listOf(it.mode, it.seconds, it.size, it.periodMs, it.window) }
        assertEquals(
            listOf(
                listOf(1, 60, 204, 20, 8), listOf(2, 60, 364, 20, 8), listOf(1, 600, 204, 20, 8), listOf(5, 30, 980, 20, 8),
                listOf(3, 60, 364, 40, 4), listOf(4, 60, 684, 40, 4), listOf(6, 30, 40, 1000, 8),
            ),
            LabSeries.FULL.table(),
        )
        assertEquals(LabSeries.FULL.table().take(2), LabSeries.BASE.table())
        assertTrue(LabSeries.FULL.sco)
        assertFalse(LabSeries.BASE.sco)
    }

    private fun sent(record: ModuleRecord): String =
        ByteArrayOutputStream().also { LabWire.OUTGOING.write(it, record) }.toByteArray().toHexString()

    private fun received(hex: String): LabMessage =
        LabWire.parse(assertNotNull(LabWire.INCOMING.read(ByteArrayInputStream(hex.hexToByteArray()))))

    private companion object {
        // audio-over-rfcomm.md, 2.9.
        const val RUN = "a57100105242594c01010001001400cc00cc0800"
        const val ACK = "a57200080001000100780001"
        const val DATA = "a57300240001000000000005000003e800000004000003840007000005060708090a0b0c0d0e0f10"
        const val STOP = "a57400020001"
    }
}
