package com.sbkubric.robby.lab

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LabReportTest {
    // --- One run: thresholds of 2.8, both sides ----------------------------------------------------------------------

    @Test
    fun `every threshold is inclusive on either side`() {
        assertEquals(LabGrade.A, run().grade(sco = true))
        val cases = listOf<Triple<String, LabGrade, LabRunResult>>(
            Triple("rtt p95 80", LabGrade.A, run(app = APP.copy(rttP95 = 80), stats = STATS.copy(rttP95 = 80))),
            Triple("rtt p95 81 app", LabGrade.B, run(app = APP.copy(rttP95 = 81))),
            Triple("rtt p95 81 module", LabGrade.B, run(stats = STATS.copy(rttP95 = 81))),
            Triple("rtt p95 120", LabGrade.B, run(stats = STATS.copy(rttP95 = 120))),
            Triple("rtt p95 121", LabGrade.FAIL, run(stats = STATS.copy(rttP95 = 121))),
            Triple("rtt p99 150", LabGrade.A, run(app = APP.copy(rttP99 = 150))),
            Triple("rtt p99 151", LabGrade.B, run(app = APP.copy(rttP99 = 151))),
            Triple("rtt p99 250", LabGrade.B, run(stats = STATS.copy(rttP99 = 250))),
            Triple("rtt p99 251", LabGrade.FAIL, run(stats = STATS.copy(rttP99 = 251))),
            // 60 s of 20 ms slots: 0.5 % is 15 slots, 2 % is 60.
            Triple("skips 15", LabGrade.A, run(app = APP.copy(skipWin = 5, skipBusy = 5, skipLate = 5))),
            Triple("skips 16", LabGrade.B, run(app = APP.copy(skipLate = 16))),
            Triple("skips 60 module", LabGrade.B, run(stats = STATS.copy(skipWin = 30, skipBusy = 30))),
            Triple("skips 61 module", LabGrade.FAIL, run(stats = STATS.copy(skipBusy = 61))),
            Triple("gap 200", LabGrade.A, run(app = APP.copy(gapMax = 200))),
            Triple("gap 201", LabGrade.B, run(stats = STATS.copy(gapMax = 201))),
            Triple("gap 400", LabGrade.B, run(app = APP.copy(gapMax = 400))),
            Triple("gap 401", LabGrade.FAIL, run(stats = STATS.copy(gapMax = 401))),
            Triple("sco 130/s", LabGrade.A, run(stats = STATS.copy(scoReceived = 7_800, scoSent = 7_800))),
            Triple("sco below received", LabGrade.FAIL, run(stats = STATS.copy(scoReceived = 7_799))),
            Triple("sco below sent", LabGrade.FAIL, run(stats = STATS.copy(scoSent = 7_799))),
            Triple("damage", LabGrade.FAIL, run(app = APP.copy(bad = 1))),
        )
        for ((name, grade, result) in cases) assertEquals(grade, result.grade(sco = true), name)
    }

    @Test
    fun `without a call the voice link is not judged`() {
        assertEquals(LabGrade.A, run(stats = STATS.copy(scoReceived = 0, scoSent = 0)).grade(sco = false))
    }

    @Test
    fun `an unfinished run has no grade but a broken channel fails`() {
        for (end in listOf(LabRunEnd.STOPPED, LabRunEnd.SCO_CHANGED, LabRunEnd.NO_ACK, LabRunEnd.REJECTED)) {
            assertNull(run(end = end).grade(sco = true), end.name)
        }
        assertEquals(LabGrade.FAIL, run(end = LabRunEnd.LINK_LOST, stats = null).grade(sco = true))
        // Half of the evidence can only prove a failure.
        assertNull(run(end = LabRunEnd.NO_STATS, stats = null).grade(sco = true))
        assertEquals(LabGrade.FAIL, run(end = LabRunEnd.NO_STATS, stats = null, app = APP.copy(gapMax = 401)).grade(sco = true))
    }

    @Test
    fun `the one-second background mode is measured but not graded`() {
        assertNull(run(LabSeries.FULL.runs.last(), app = APP.copy(gapMax = 1_010)).grade(sco = true))
    }

    @Test
    fun `the table shows the worse side`() {
        val row = run(
            app = APP.copy(rttP50 = 30, rttP95 = 70, rttP99 = 90, rttMax = 95, gapMax = 50, skipWin = 3),
            stats = STATS.copy(rttP50 = 40, rttP95 = 60, rttP99 = 99, rttMax = 100, gapMax = 45, skipBusy = 6),
        ).worst()
        assertEquals(listOf(40, 70, 99, 100, 50), listOf(row.rttP50, row.rttP95, row.rttP99, row.rttMax, row.gapMax))
        assertEquals(0.002, row.skipShare, 1e-9)
    }

    // --- Series ----------------------------------------------------------------------------------------------------

    @Test
    fun `fits when both formats pass A and the limit mode carries 37 kB per second each way`() {
        assertEquals(LabVerdict.FIT, verdict(LONG_A, PCM_A, limit(37_000)))
        assertEquals(LabVerdict.COMPRESSED, verdict(LONG_A, PCM_A, limit(37_000, moduleToPhone = 36_990)))
        assertEquals(LabVerdict.COMPRESSED, verdict(LONG_A, PCM_A, limit(36_990, moduleToPhone = 37_000)))
    }

    @Test
    fun `needs compression when only the long G711 run passes`() {
        assertEquals(LabVerdict.COMPRESSED, verdict(LONG_A, run(PCM, app = APP.copy(rttP95 = 81)), limit(49_000)))
        assertEquals(LabVerdict.COMPRESSED, verdict(LONG_B)) // Nothing else can change it.
        assertEquals(LabVerdict.COMPRESSED, verdict(LONG_A, PCM_A, run(LIMIT, end = LabRunEnd.LINK_LOST, stats = null)))
    }

    @Test
    fun `does not fit when G711 fails B, long or already short`() {
        val short = LabSeries.FULL.runs[0]
        assertEquals(LabVerdict.UNFIT, verdict(run(LONG, app = APP.copy(gapMax = 401)), PCM_A, limit(49_000)))
        assertEquals(LabVerdict.UNFIT, verdict(run(short, end = LabRunEnd.LINK_LOST, stats = null)))
        // The ten minutes outweigh the first one.
        assertEquals(LabVerdict.FIT, verdict(run(short, app = APP.copy(gapMax = 401)), LONG_A, PCM_A, limit(49_000)))
    }

    @Test
    fun `an early hangup is not a verdict`() {
        assertEquals(LabVerdict.INSUFFICIENT, verdict(run(LabSeries.FULL.runs[0]), PCM_A))
        assertEquals(LabVerdict.INSUFFICIENT, verdict(PCM_A, run(LONG, end = LabRunEnd.SCO_CHANGED)))
        assertEquals(LabVerdict.INSUFFICIENT, verdict(LONG_A, PCM_A))
        assertEquals(LabVerdict.INSUFFICIENT, verdict(LONG_A, limit(49_000)))
        assertEquals(LabVerdict.INSUFFICIENT, verdict())
        assertEquals(LabVerdict.BASE, LabReport(LabSeries.BASE, false, listOf(run()), LabSeriesEnd.DONE, null, false).verdict())
    }

    // --- CSV -------------------------------------------------------------------------------------------------------

    @Test
    fun `CSV holds every second, both totals and the verdict in one rectangular table`() {
        val world = LabWorld()
        world.module.changeSco(true)
        val runs = listOf(LabRunSpec(1, 3, 204, 20, 8), LabRunSpec(2, 2, 364, 20, 8))
        val report = RfcommLab(world, LabSeries(sco = true, waitMs = 1_000, runs = runs), true) {}.run()
        val csv = report.csv(Instant.parse("2026-12-25T10:00:00Z"), "1.2-calls")
        assertTrue(csv.endsWith("\n"))
        val rows = csv.trimEnd().lines().map { it.split(",") }
        assertEquals(1, rows.map { it.size }.distinct().size)
        assertEquals(
            listOf("kind", "series", "sec", "sec", "sec", "app", "module", "sec", "sec", "app", "module"),
            rows.map { it.first() },
        )
        fun value(row: Int, column: String) = rows[row][rows[0].indexOf(column)]
        assertEquals(listOf("2026-12-25T10:00:00Z", "1.2-calls", "DONE", "INSUFFICIENT"),
            listOf("started", "version", "end", "verdict").map { value(1, it) })
        assertEquals(listOf("1", "1000", "1", "60"), listOf("run", "elapsed_ms", "sco", "sco_pkt_len").map { value(2, it) })
        assertEquals("204", value(5, "size"))
        assertEquals(listOf("150", "0", "A"), listOf("sent", "bad", "verdict").map { value(5, it) })
        assertEquals("", value(6, "bad"), "STATS does not carry the module's bad counter")
        assertEquals(report.runs[1].app.sent.toString(), value(9, "sent"))
        assertFalse(csv.contains(Regex("(?:[0-9A-Fa-f]{2}:){5}")))
    }

    private fun verdict(vararg runs: LabRunResult) =
        LabReport(LabSeries.FULL, false, runs.toList(), LabSeriesEnd.DONE, null, false).verdict()

    private companion object {
        val PCM = LabSeries.FULL.runs[1]
        val LONG = LabSeries.FULL.runs[2]
        val LIMIT = LabSeries.FULL.runs[3]

        val APP = LabSample(
            elapsedMs = 60_000, sent = 3_000, skipWin = 0, skipBusy = 0, skipLate = 0, records = 3_000, bytes = 612_000, bad = 0,
            gapMax = 40, qdP95 = 5, qdP99 = 10, rttCount = 3_000, rttP50 = 30, rttP95 = 40, rttP99 = 50, rttMax = 60,
            depth = 1, depthMax = 3, writeP95 = 1, writeMax = 2,
        )
        val STATS = LabMessage.Stats(
            run = 1, elapsedMs = 60_000, sent = 3_000, skipWin = 0, skipBusy = 0, records = 3_000, bytes = 612_000, gapMax = 40,
            qdP95 = 5, qdP99 = 10, rttP50 = 30, rttP95 = 40, rttP99 = 50, rttMax = 60, scoReceived = 7_980, scoSent = 7_980,
        )
        val LONG_A = run(LONG)
        val LONG_B = run(LONG, app = APP.copy(rttP95 = 100))
        val PCM_A = run(PCM)

        fun run(
            spec: LabRunSpec = LabSeries.FULL.runs[0], end: LabRunEnd = LabRunEnd.DONE, app: LabSample = APP, stats: LabMessage.Stats? = STATS,
        ) = LabRunResult(spec, 1, end, app, 0, stats, emptyList(), false)

        /** Bytes per second; the module's own byte counter must not matter, its records do. */
        fun limit(phoneToModule: Int, moduleToPhone: Int = phoneToModule) = run(
            LIMIT, app = APP.copy(elapsedMs = 98_000, bytes = moduleToPhone * 98L),
            stats = STATS.copy(elapsedMs = 98_000, records = phoneToModule / 10L, bytes = 0, scoReceived = 13_000, scoSent = 13_000),
        )
    }
}
