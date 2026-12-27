package com.sbkubric.robby.lab

import com.sbkubric.robby.core.module.ModuleRecord

/** The phone's own counters of one run, cumulative since its start. */
internal data class LabSample(
    val elapsedMs: Long, val sent: Long, val skipWin: Long, val skipBusy: Long, val skipLate: Long,
    val records: Long, val bytes: Long, val bad: Int, val gapMax: Int, val qdP95: Int, val qdP99: Int,
    val rttCount: Int, val rttP50: Int, val rttP95: Int, val rttP99: Int, val rttMax: Int,
    val depth: Long, val depthMax: Long, val writeP95: Int, val writeMax: Int,
) {
    fun skipShare(periodMs: Int): Double =
        if (elapsedMs <= 0) 0.0 else (skipWin + skipBusy + skipLate) * periodMs.toDouble() / elapsedMs
}

/**
 * The phone's side of one accepted run: slots, the window, ECHO and the measurements. It neither waits nor writes;
 * the owner calls [tick] at [wakeAt] and after every event, and hands the returned record to the writer.
 */
internal class LabExchange(private val spec: LabRunSpec, private val run: Int, private val startedAt: Long) {
    private var nextSlot = 0L
    private var finishedAt: Long? = null

    private var nextSeq = 0L
    private var acked = 0L // The peer's echo_seq + 1.
    private var skipWin = 0L
    private var skipBusy = 0L
    private var skipLate = 0L
    private var depthMax = 0L
    private val writes = LabHistogram()

    private var heard: LabMessage.Data? = null
    private var heardAt = 0L
    private var reportedSeq: Long? = null // The last seq of the peer it was told about, in DATA or ECHO.
    private var lastDataAt = startedAt
    private var records = 0L
    private var bytes = 0L
    private var bad = 0
    private var gapMax = 0L
    private val queueDelay = LabQueueDelay()
    private val queueDelays = LabHistogram()
    private var measuredEcho = -1L
    private val rtt = LabHistogram()

    /** DATA that arrived after [finish]: on its way when STOP was sent. */
    var tailRecords = 0L
        private set

    fun receive(data: LabMessage.Data, at: Long) {
        if (data.run != run) return
        val previous = heard
        if (data.seq != (previous?.seq ?: -1) + 1 || !data.fillValid || data.size != spec.size) bad++
        heard = data
        if (finishedAt != null) {
            tailRecords++
            return
        }
        if (previous != null) gapMax = maxOf(gapMax, at - heardAt)
        heardAt = at
        records++
        bytes += data.size
        queueDelays.add(queueDelay.add(at, data.sentAt).toLong())
        val echo = data.echoSeq?.takeIf { it < nextSeq } ?: return
        if (echo > measuredEcho) {
            measuredEcho = echo
            // Only differences of the same clock's low 32 bits: the phone may be up for longer than 49 days.
            rtt.add((at.toInt() - data.echoAt.toInt() - data.holdMs).toLong())
        }
        acknowledge(echo)
    }

    fun receive(echo: LabMessage.Echo) {
        if (echo.run == run && finishedAt == null) acknowledge(echo.seq)
    }

    private fun acknowledge(seq: Long) {
        if (seq + 1 in acked..nextSeq) acked = seq + 1
    }

    fun written(tookMs: Long) = writes.add(tookMs)

    /** At most one record for an idle writer. A slot that has passed is counted, never sent later. */
    fun tick(now: Long, busy: Boolean): ModuleRecord? {
        val slot = (now - startedAt) / spec.periodMs
        if (slot >= nextSlot) {
            skipLate += slot - nextSlot
            nextSlot = slot + 1
            when {
                busy -> skipBusy++
                nextSeq - acked >= spec.window -> skipWin++
                else -> return data(now)
            }
        }
        val fresh = heard?.takeIf { it.seq != reportedSeq } ?: return null
        if (busy || now < lastDataAt + ECHO_AFTER_MS) return null
        reportedSeq = fresh.seq
        return LabWire.echo(run, fresh.seq)
    }

    private fun data(now: Long): ModuleRecord {
        val last = heard
        reportedSeq = last?.seq
        lastDataAt = now
        val record = LabWire.data(
            spec.size, run, nextSeq++, now, last?.seq, last?.sentAt ?: 0, if (last == null) 0 else now - heardAt,
        )
        depthMax = maxOf(depthMax, nextSeq - acked)
        return record
    }

    fun wakeAt(busy: Boolean): Long {
        val slot = startedAt + nextSlot * spec.periodMs
        val echoPending = !busy && heard != null && heard?.seq != reportedSeq
        return if (echoPending) minOf(slot, lastDataAt + ECHO_AFTER_MS) else slot
    }

    /** Freezes the measurements. Slots the phone slept through and a silence that never ended still count. */
    fun finish(now: Long) {
        if (finishedAt != null) return
        val end = minOf(now, startedAt + spec.seconds * 1000L)
        val slots = (end - startedAt + spec.periodMs - 1) / spec.periodMs
        skipLate += (slots - nextSlot).coerceAtLeast(0)
        if (heard != null) gapMax = maxOf(gapMax, now - heardAt)
        finishedAt = now
    }

    fun sample(now: Long) = LabSample(
        elapsedMs = (finishedAt ?: now) - startedAt, sent = nextSeq, skipWin = skipWin, skipBusy = skipBusy, skipLate = skipLate,
        records = records, bytes = bytes, bad = bad, gapMax = gapMax.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        qdP95 = queueDelays.percentile(95), qdP99 = queueDelays.percentile(99),
        rttCount = rtt.count, rttP50 = rtt.percentile(50), rttP95 = rtt.percentile(95), rttP99 = rtt.percentile(99), rttMax = rtt.max,
        depth = nextSeq - acked, depthMax = depthMax, writeP95 = writes.percentile(95), writeMax = writes.max,
    )

    private companion object {
        const val ECHO_AFTER_MS = 100
    }
}
