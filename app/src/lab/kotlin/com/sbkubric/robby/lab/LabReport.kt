package com.sbkubric.robby.lab

import java.time.Instant
import java.util.Locale

internal enum class LabGrade { A, B, FAIL }

/** 2.8. [INSUFFICIENT]: the runs that decide were not finished. [BASE]: measured without a call, never judged. */
internal enum class LabVerdict { FIT, COMPRESSED, UNFIT, INSUFFICIENT, BASE }

/** The worse of the two sides; the phone alone while the module's STATS is missing. */
internal class LabWorst(val skipShare: Double, val rttP50: Int, val rttP95: Int, val rttP99: Int, val rttMax: Int, val gapMax: Int)

internal fun LabMessage.Stats.skipShare(periodMs: Int): Double =
    if (elapsedMs == 0L) 0.0 else (skipWin + skipBusy) * periodMs.toDouble() / elapsedMs

internal fun LabRunResult.worst(): LabWorst {
    val own = app.skipShare(spec.periodMs)
    val peer = stats ?: return LabWorst(own, app.rttP50, app.rttP95, app.rttP99, app.rttMax, app.gapMax)
    return LabWorst(
        skipShare = maxOf(own, peer.skipShare(spec.periodMs)),
        rttP50 = maxOf(app.rttP50, peer.rttP50),
        rttP95 = maxOf(app.rttP95, peer.rttP95),
        rttP99 = maxOf(app.rttP99, peer.rttP99),
        rttMax = maxOf(app.rttMax, peer.rttMax),
        gapMax = maxOf(app.gapMax.toLong(), peer.gapMax).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
    )
}

private class Limits(val rttP95: Int, val rttP99: Int, val skipShare: Double, val gapMax: Int) {
    fun accept(worst: LabWorst) = worst.rttP95 <= rttP95 && worst.rttP99 <= rttP99 && worst.gapMax <= gapMax &&
        worst.skipShare <= skipShare + 1e-9
}

private val LIMITS_A = Limits(rttP95 = 80, rttP99 = 150, skipShare = 0.005, gapMax = 200)
private val LIMITS_B = Limits(rttP95 = 120, rttP99 = 250, skipShare = 0.02, gapMax = 400)
private const val SCO_FRAMES_PER_SECOND = 130
private const val LIMIT_MODE_BYTES_PER_SECOND = 37_000

/**
 * Null when the run proves nothing: unfinished, without STATS (unless the phone's half already fails), or of a period
 * the thresholds were not made for: at one record a second even a perfect run has 1000 ms gaps.
 * STATS has no `bad` and `write_fail`; those of the module are only in its UART trace.
 */
internal fun LabRunResult.grade(sco: Boolean): LabGrade? {
    if (spec.periodMs > LIMITS_B.gapMax) return null
    when (end) {
        LabRunEnd.LINK_LOST -> return LabGrade.FAIL
        LabRunEnd.STOPPED, LabRunEnd.SCO_CHANGED, LabRunEnd.NO_ACK, LabRunEnd.REJECTED -> return null
        LabRunEnd.DONE, LabRunEnd.NO_STATS -> Unit
    }
    val worst = worst()
    val voiceSuffers = sco && stats?.let { minOf(it.scoReceived, it.scoSent) * 1000 < SCO_FRAMES_PER_SECOND * it.elapsedMs } == true
    return when {
        app.bad > 0 || voiceSuffers || !LIMITS_B.accept(worst) -> LabGrade.FAIL
        stats == null -> null
        LIMITS_A.accept(worst) -> LabGrade.A
        else -> LabGrade.B
    }
}

/** Null when unknown. The module's records are counted, since the contract does not say what its `bytes` include. */
private fun LabRunResult.carriesLimit(): Boolean? {
    if (end == LabRunEnd.LINK_LOST) return false
    val peer = stats?.takeIf { end == LabRunEnd.DONE } ?: return null
    return app.bytes * 1000 >= LIMIT_MODE_BYTES_PER_SECOND * app.elapsedMs &&
        peer.records * spec.size * 1000 >= LIMIT_MODE_BYTES_PER_SECOND * peer.elapsedMs
}

internal fun LabReport.verdict(): LabVerdict {
    if (!series.sco) return LabVerdict.BASE
    fun grade(wanted: (LabRunSpec) -> Boolean) = runs.lastOrNull { wanted(it.spec) }?.grade(sco = true)
    val long = grade { it.mode == 1 && it.seconds == 600 }
        // A minute can only rule the format out.
        ?: return if (grade { it.mode == 1 } == LabGrade.FAIL) LabVerdict.UNFIT else LabVerdict.INSUFFICIENT
    if (long == LabGrade.FAIL) return LabVerdict.UNFIT
    if (long == LabGrade.B) return LabVerdict.COMPRESSED
    val pcm = grade { it.mode == 2 }?.let { it == LabGrade.A }
    val limit = runs.lastOrNull { it.spec.mode == 5 }?.carriesLimit()
    return when {
        pcm == false || limit == false -> LabVerdict.COMPRESSED
        pcm == true && limit == true -> LabVerdict.FIT
        else -> LabVerdict.INSUFFICIENT
    }
}

private val COLUMNS = listOf(
    "kind", "started", "version", "end", "verdict", "reopened", "run", "mode", "duration_s", "size", "period_ms", "window", "hold_acl",
    "elapsed_ms", "sent", "skip_win", "skip_busy", "skip_late", "skip_share", "records", "tail_records", "bytes", "bad", "gap_max_ms",
    "qd_p95", "qd_p99", "rtt_n", "rtt_p50", "rtt_p95", "rtt_p99", "rtt_max", "depth", "depth_max", "write_p95_ms", "write_max_ms",
    "sco", "acl_mode", "acl_interval", "sco_pkt_len", "heap_min", "sco_rx", "sco_tx",
)

/**
 * One table: `series`, then for every run its `sec` rows (the phone's cumulative counters and the module's last STATE),
 * `app` (the phone's total) and `module` (STATS). Measurements only: no device, caller or key is known here.
 */
internal fun LabReport.csv(started: Instant, version: String): String = buildString {
    fun row(vararg cells: Pair<String, Any?>) {
        val values = cells.toMap()
        check(COLUMNS.containsAll(values.keys))
        COLUMNS.joinTo(this, ",") { values[it]?.toString().orEmpty() }
        append('\n')
    }
    fun share(value: Double) = String.format(Locale.ROOT, "%.5f", value)
    fun LabSample.cells(periodMs: Int) = arrayOf<Pair<String, Any?>>(
        "elapsed_ms" to elapsedMs, "sent" to sent, "skip_win" to skipWin, "skip_busy" to skipBusy, "skip_late" to skipLate,
        "skip_share" to share(skipShare(periodMs)), "records" to records, "bytes" to bytes, "bad" to bad, "gap_max_ms" to gapMax,
        "qd_p95" to qdP95, "qd_p99" to qdP99, "rtt_n" to rttCount, "rtt_p50" to rttP50, "rtt_p95" to rttP95, "rtt_p99" to rttP99,
        "rtt_max" to rttMax, "depth" to depth, "depth_max" to depthMax, "write_p95_ms" to writeP95, "write_max_ms" to writeMax,
    )

    append(COLUMNS.joinToString(",")).append('\n')
    row(
        "kind" to "series", "started" to started, "version" to version, "end" to end, "verdict" to verdict(), "reopened" to reopened,
        "hold_acl" to if (holdActive) 1 else 0,
    )
    for (result in runs) {
        val spec = result.spec
        val plan = arrayOf<Pair<String, Any?>>(
            "run" to result.run, "mode" to spec.mode, "duration_s" to spec.seconds, "size" to spec.size,
            "period_ms" to spec.periodMs, "window" to spec.window, "hold_acl" to if (holdActive) 1 else 0,
        )
        for (second in result.seconds) {
            val state = second.state
            row(
                "kind" to "sec", *plan, *second.app.cells(spec.periodMs), "sco" to if (state.sco) 1 else 0, "acl_mode" to state.aclMode,
                "acl_interval" to state.aclInterval, "sco_pkt_len" to state.scoPacket, "heap_min" to state.heapMin,
            )
        }
        row(
            "kind" to "app", *plan, *result.app.cells(spec.periodMs), "tail_records" to result.tailRecords, "end" to result.end,
            "verdict" to result.grade(series.sco),
        )
        result.stats?.let {
            row(
                "kind" to "module", *plan, "elapsed_ms" to it.elapsedMs, "sent" to it.sent, "skip_win" to it.skipWin,
                "skip_busy" to it.skipBusy, "skip_share" to share(it.skipShare(spec.periodMs)), "records" to it.records,
                "bytes" to it.bytes, "gap_max_ms" to it.gapMax, "qd_p95" to it.qdP95, "qd_p99" to it.qdP99, "rtt_p50" to it.rttP50,
                "rtt_p95" to it.rttP95, "rtt_p99" to it.rttP99, "rtt_max" to it.rttMax, "sco_rx" to it.scoReceived, "sco_tx" to it.scoSent,
            )
        }
    }
}
