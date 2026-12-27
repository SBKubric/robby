package com.sbkubric.robby.lab

import com.sbkubric.robby.core.module.ModuleRecord
import com.sbkubric.robby.core.module.ModuleRecords
import java.nio.ByteBuffer

/** One row of the mode table. [size] is the whole DATA record in either direction, the 4 header bytes included. */
internal data class LabRunSpec(val mode: Int, val seconds: Int, val size: Int, val periodMs: Int, val window: Int)

/** [sco]: whether the voice link must stay up, or stay down, for the whole series. */
internal class LabSeries(val sco: Boolean, val waitMs: Long, val runs: List<LabRunSpec>) {
    companion object {
        private val G711 = LabRunSpec(mode = 1, seconds = 60, size = 204, periodMs = 20, window = 8)
        private val PCM16 = LabRunSpec(mode = 2, seconds = 60, size = 364, periodMs = 20, window = 8)

        val BASE = LabSeries(sco = false, waitMs = 30_000, runs = listOf(G711, PCM16))

        /** The verdict needs modes 1, 2, 1 (long) and 5: they go first in case the caller hangs up early. */
        val FULL = LabSeries(
            sco = true,
            waitMs = 600_000,
            runs = listOf(
                G711,
                PCM16,
                G711.copy(seconds = 600),
                LabRunSpec(mode = 5, seconds = 30, size = 980, periodMs = 20, window = 8),
                LabRunSpec(mode = 3, seconds = 60, size = 364, periodMs = 40, window = 4),
                LabRunSpec(mode = 4, seconds = 60, size = 684, periodMs = 40, window = 4),
                LabRunSpec(mode = 6, seconds = 30, size = 40, periodMs = 1000, window = 8),
            ),
        )
    }
}

internal sealed interface LabMessage {
    data class Ack(val run: Int, val status: Int, val sco: Boolean, val scoPacket: Int, val aclMode: Int, val version: Int) : LabMessage

    class Data(
        val run: Int, val seq: Long, val sentAt: Long, val echoSeq: Long?, val echoAt: Long, val holdMs: Int,
        val size: Int, val fillValid: Boolean,
    ) : LabMessage

    data class State(val sco: Boolean, val aclMode: Int, val aclInterval: Int, val scoPacket: Int, val heapMin: Long) : LabMessage

    data class Stats(
        val run: Int, val elapsedMs: Long, val sent: Long, val skipWin: Long, val skipBusy: Long, val records: Long, val bytes: Long,
        val gapMax: Long, val qdP95: Int, val qdP99: Int, val rttP50: Int, val rttP95: Int, val rttP99: Int, val rttMax: Int,
        val scoReceived: Long, val scoSent: Long,
    ) : LabMessage

    data class Echo(val run: Int, val seq: Long) : LabMessage
}

/** Record types 71–77 of the RFCOMM experiment. Production channels must reject them, so they stay out of `:core`. */
internal object LabWire {
    const val VERSION = 1
    private const val RUN = 0x71
    private const val ACK = 0x72
    private const val DATA = 0x73
    private const val STOP = 0x74
    private const val STATE = 0x75
    private const val STATS = 0x76
    private const val ECHO = 0x77
    private const val DATA_HEADER = 24
    private const val NOTHING = 0xffff_ffffL

    val INCOMING = ModuleRecords(mapOf(ACK to 8..8, DATA to 36..976, STATE to 10..10, STATS to 52..52, ECHO to 6..6))
    val OUTGOING = ModuleRecords(mapOf(RUN to 16..16, DATA to 36..976, STOP to 2..2, ECHO to 6..6))

    fun run(spec: LabRunSpec, run: Int, holdActive: Boolean) = record(RUN, 16) {
        put("RBYL".toByteArray(Charsets.US_ASCII)).put(VERSION.toByte()).put(spec.mode.toByte())
        putShort(run.toShort()).putShort(spec.periodMs.toShort())
        putShort(spec.size.toShort()).putShort(spec.size.toShort())
        put(spec.window.toByte()).put(if (holdActive) 1 else 0)
    }

    /** Times are milliseconds of the respective sender's clock; only their low 32 bits travel. */
    fun data(size: Int, run: Int, seq: Long, sentAt: Long, echoSeq: Long?, echoAt: Long, holdMs: Long) =
        record(DATA, size - ModuleRecords.HEADER_BYTES) {
            putShort(run.toShort()).putShort(0)
            putInt(seq.toInt()).putInt(sentAt.toInt())
            putInt((echoSeq ?: NOTHING).toInt()).putInt(echoAt.toInt())
            putShort(holdMs.coerceAtMost(0xffff).toShort()).putShort(0)
            for (i in 0 until remaining()) put((seq + i).toByte())
        }

    fun stop(run: Int) = record(STOP, 2) { putShort(run.toShort()) }

    fun echo(run: Int, seq: Long) = record(ECHO, 6) { putShort(run.toShort()).putInt(seq.toInt()) }

    /** [record] has passed [INCOMING], so its type is known and its length exact. */
    fun parse(record: ModuleRecord): LabMessage = with(ByteBuffer.wrap(record.body)) {
        when (record.type) {
            ACK -> LabMessage.Ack(u16(), u8(), u8() != 0, u16(), u8(), u8())
            DATA -> {
                val run = u16()
                u16() // flags
                val seq = u32()
                val sentAt = u32()
                val echoSeq = u32().takeIf { it != NOTHING }
                val echoAt = u32()
                val hold = u16()
                var valid = true
                for (i in DATA_HEADER until record.body.size) if (record.body[i] != (seq + i - DATA_HEADER).toByte()) valid = false
                LabMessage.Data(run, seq, sentAt, echoSeq, echoAt, hold, ModuleRecords.HEADER_BYTES + record.body.size, valid)
            }
            STATE -> LabMessage.State(u8() != 0, u8(), u16(), u16(), u32())
            STATS -> {
                val run = u16()
                u16() // final = 1 and a zero octet
                LabMessage.Stats(
                    run, u32(), u32(), u32(), u32(), u32(), u32(), u32(), u16(), u16(), u16(), u16(), u16(), u16(), u32(), u32(),
                )
            }
            ECHO -> LabMessage.Echo(u16(), u32())
            else -> error("Not an incoming lab record")
        }
    }

    private fun record(type: Int, size: Int, fill: ByteBuffer.() -> Unit): ModuleRecord =
        ModuleRecord(type, ByteBuffer.allocate(size).apply(fill).array())

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xff
    private fun ByteBuffer.u16(): Int = getShort().toInt() and 0xffff
    private fun ByteBuffer.u32(): Long = getInt().toLong() and 0xffff_ffffL
}
