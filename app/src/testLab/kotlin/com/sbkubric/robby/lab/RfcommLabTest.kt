package com.sbkubric.robby.lab

import com.sbkubric.robby.core.module.ModuleRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RfcommLabTest {
    private val world = LabWorld()
    private val module get() = world.module
    private val progress = mutableListOf<LabProgress>()
    private lateinit var lab: RfcommLab

    private fun run(series: LabSeries, holdActive: Boolean = false): LabReport {
        lab = RfcommLab(world, series, holdActive) { progress += it }
        return lab.run()
    }

    private fun one(spec: LabRunSpec = SHORT, vararg more: LabRunSpec) = LabSeries(sco = false, waitMs = 30_000, runs = listOf(spec, *more))

    // --- Slots -------------------------------------------------------------------------------------------------------

    @Test
    fun `a clean run fills every slot in both directions`() {
        val result = run(one(LabRunSpec(1, 60, 204, 20, 8))).runs.single()
        val seen = module.runs.single()
        assertEquals(LabRunEnd.DONE, result.end)
        assertEquals(listOf(3_000L, 0L, 0L, 0L), with(result.app) { listOf(sent, skipWin, skipBusy, skipLate) })
        assertEquals(60_000, result.app.elapsedMs)
        assertEquals(0, result.app.bad + seen.bad)
        assertEquals((0L until 3_000L).toList(), seen.received)
        val stats = assertNotNull(result.stats)
        assertEquals(stats.sent, result.app.records + result.tailRecords)
        assertEquals(stats.records, result.app.sent)
        assertEquals(60, result.seconds.size)
        assertEquals(204L * result.app.records, result.app.bytes)
    }

    @Test
    fun `late wakeups never accumulate into a drift`() {
        world.oversleep = { it % 7 } // Up to 6 ms late, every time.
        val result = run(one(LabRunSpec(1, 60, 204, 20, 8))).runs.single()
        assertEquals(3_000L, result.app.sent)
        val times = module.runs.single().sentTimes
        times.forEachIndexed { slot, time -> assertTrue(time - times.first() - 20L * slot in -6..6, "slot $slot") }
        assertEquals(0, result.app.skipLate)
    }

    @Test
    fun `slots lost to a sleeping phone are counted and not sent in a burst`() {
        var slept = false
        world.oversleep = { if (!slept && world.now() > 5_003_000) 130L.also { slept = true } else 0L }
        val result = run(one()).runs.single()
        assertTrue(slept)
        assertEquals(6, result.app.skipLate)
        assertEquals(500, result.app.sent + result.app.skipLate)
        val gaps = module.runs.single().sentTimes.zipWithNext { a, b -> b - a }
        assertTrue(gaps.min() >= 10, "Two records left together after the pause: ${gaps.min()}")
        assertEquals(6 / 500.0, result.app.skipShare(20), 1e-9)
    }

    @Test
    fun `a busy writer skips slots without catching up`() {
        val from = 5_003_000L
        world.phoneWriteMs = { if (it in from until from + 20) 110 else 1 }
        val result = run(one()).runs.single()
        assertEquals(5, result.app.skipBusy)
        assertEquals(495, result.app.sent)
        assertEquals(0, result.app.skipWin + result.app.skipLate)
        assertEquals(110, result.app.writeMax)
        assertEquals((0L until 495L).toList(), module.runs.single().received)
    }

    // --- Window and ECHO --------------------------------------------------------------------------------------------

    @Test
    fun `a stalled channel holds at most one window and recovers`() {
        world.at(5_004_000) { world.stall = 5_004_000L..5_004_999L }
        val result = run(one()).runs.single()
        assertEquals(LabRunEnd.DONE, result.end)
        assertEquals(8, result.app.depthMax)
        assertTrue(result.app.skipWin in 40..50, "skip_win ${result.app.skipWin}")
        assertEquals(500, result.app.sent + result.app.skipWin + result.app.skipBusy)
        assertEquals(0, result.app.bad + module.runs.single().bad)
        assertTrue(result.app.gapMax in 1_000..1_100)
        assertTrue(result.app.rttMax >= 1_000)
    }

    @Test
    fun `ECHO reopens windows closed on both sides`() {
        // The module does not send its own ECHO: the phone's alone must break the deadlock.
        module.sendsEcho = false
        world.at(5_004_000) { world.stall = 5_004_000L..5_004_999L }
        val result = run(one()).runs.single()
        assertTrue(module.runs.single().echoes.isNotEmpty())
        assertTrue(result.app.sent > 400, "The exchange stayed blocked: ${result.app.sent}")
        assertTrue(module.runs.single().sent > 400)
    }

    @Test
    fun `rare DATA is confirmed by ECHO after 100 ms, once per new seq`() {
        val result = run(one(LabRunSpec(6, 30, 40, 1000, 8))).runs.single()
        val seen = module.runs.single()
        assertEquals(30, result.app.sent)
        assertEquals(seen.echoes.distinct(), seen.echoes)
        assertTrue(seen.echoes.size in 28..30, "${seen.echoes}")
        assertEquals(0, result.app.skipWin)
    }

    // --- What is counted --------------------------------------------------------------------------------------------

    @Test
    fun `RTT excludes the peer's holding time and queue delay excludes the clock offset`() {
        world.latency = 32
        val app = run(one()).runs.single().app
        assertEquals(listOf(64, 64, 64, 64), listOf(app.rttP50, app.rttP95, app.rttP99, app.rttMax))
        assertEquals(listOf(0, 0), listOf(app.qdP95, app.qdP99))
        assertTrue(app.rttCount > 450)
    }

    @Test
    fun `measurements survive the wrap of the 32-bit clock`() {
        val wrapping = LabWorld(start = 0xffff_ffffL - 4_000)
        wrapping.latency = 25
        val app = RfcommLab(wrapping, one(), false) {}.run().runs.single().app
        assertEquals(listOf(50, 50, 0, 0), listOf(app.rttP50, app.rttMax, app.qdP99, app.bad))
        assertEquals(500, app.sent)
    }

    @Test
    fun `damage is counted per record and does not end the run`() {
        module.mangle = { _, seq, bytes ->
            when (seq) {
                100L -> bytes.also { it[40] = (it[40] + 1).toByte() } // Fill.
                200L -> bytes.also { it[11] = (it[11] + 5).toByte() } // Low octet of seq: this one and the next are off.
                else -> bytes
            }
        }
        val result = run(one()).runs.single()
        assertEquals(LabRunEnd.DONE, result.end)
        assertEquals(3, result.app.bad)
    }

    @Test
    fun `records of another run are read and dropped`() {
        module.extraOnData = { _, seq ->
            if (seq != 50L) null else {
                val alien = LabWire.data(204, run = 9, seq = 7, sentAt = 0, echoSeq = 3, echoAt = 0, holdMs = 0).body
                "a57300c8".hexToByteArray() + alien + "a5770006000900000003".hexToByteArray() +
                    "a57200080009000100780001".hexToByteArray() + ("a5760034" + "0009" + "0".repeat(100)).hexToByteArray()
            }
        }
        val result = run(one()).runs.single()
        assertEquals(LabRunEnd.DONE, result.end)
        assertEquals(0, result.app.bad)
        assertEquals(1, result.stats?.run)
        assertEquals(500, result.app.sent)
    }

    @Test
    fun `per-second rows accumulate and carry the module's last STATE`() {
        world.at(5_005_500) { module.changeAcl(2) }
        val result = run(one()).runs.single()
        assertEquals((1_000L..10_000L step 1_000).toList(), result.seconds.map { it.app.elapsedMs })
        assertTrue(result.seconds.zipWithNext().all { (a, b) -> b.app.sent > a.app.sent && b.app.records > a.app.records })
        assertEquals(setOf(0, 2), result.seconds.map { it.state.aclMode }.toSet())
        assertTrue(result.sniffSeen)
        assertEquals(100_000, result.seconds.last().state.heapMin)
    }

    // --- Series ----------------------------------------------------------------------------------------------------

    @Test
    fun `an armed series waits for the call and runs the whole table in order`() {
        world.at(5_000_000 + 400_000) { module.changeSco(true) }
        val report = run(LabSeries.FULL, holdActive = true)
        assertEquals(LabSeriesEnd.DONE, report.end)
        assertEquals(LabSeries.FULL.runs, report.runs.map { it.spec })
        assertTrue(report.runs.all { it.end == LabRunEnd.DONE })
        assertEquals((1..7).toList(), module.runs.map { it.id })
        assertTrue(module.runs.all { it.flags == 1 })
        assertTrue(module.runs.first().start in 5_400_000..5_400_100)
        // The run ends on time and the next one follows 2 s after its STATS.
        module.runs.zipWithNext { a, b -> assertTrue(b.start - assertNotNull(a.stoppedAt) in 2_000..2_100) }
        assertTrue(progress.any { it.phase == LabPhase.WAITING && it.connected && it.state?.sco == false })
        assertEquals(1, world.openedAt.size)
        assertNull(report.reopened)
        assertFalse(module.rejectedBytes)
    }

    @Test
    fun `an armed series gives up after ten minutes without a call`() {
        val report = run(LabSeries.FULL)
        assertEquals(LabSeriesEnd.NO_CALL, report.end)
        assertEquals(5_600_000, world.now())
        assertTrue(report.runs.isEmpty() && module.runs.isEmpty())
    }

    @Test
    fun `while waiting the channel is opened again until the module answers`() {
        world.openFails = { it < 4 }
        world.at(5_020_000) { module.changeSco(true) }
        val report = run(LabSeries(sco = true, waitMs = 600_000, runs = listOf(SHORT)))
        assertEquals(LabSeriesEnd.DONE, report.end)
        // Each attempt fails after 300 ms and is repeated 2 s later.
        assertEquals(listOf(2_300L, 2_300L, 2_300L), world.openedAt.zipWithNext { a, b -> b - a })
    }

    @Test
    fun `an opening that hangs is abandoned and repeated`() {
        world.openTakes = { if (it == 1) 3_600_000 else 300 }
        assertEquals(LabSeriesEnd.DONE, run(one()).end)
        assertEquals(listOf(14_000L), world.openedAt.zipWithNext { a, b -> b - a })
    }

    @Test
    fun `no channel at all is told apart from no call`() {
        world.openFails = { true }
        assertEquals(LabSeriesEnd.NO_LINK, run(LabSeries.BASE).end)
    }

    /** Channels to a module that closes each of them after 8 s; [answers]: whether it says its STATE in the n-th one, null if that does not open. */
    private class ClosingModule(private val answers: (Int) -> Boolean?) : LabPort {
        private var time = 0L
        private val agenda = ArrayDeque<Pair<Long, LabEvent>>()
        var openings = 0
        var sent = 0

        override fun now() = time
        override fun poll(until: Long): LabEvent? {
            val next = agenda.firstOrNull()?.takeIf { it.first <= until }
            time = maxOf(time, next?.first ?: until)
            if (next != null) agenda.removeFirst()
            return next?.second
        }
        override fun open(channel: Int) {
            val at = time + 100
            val answer = answers(++openings)
            if (answer != null) agenda += at to LabEvent.Opened(channel)
            if (answer == true) agenda += at to LabEvent.Received(channel, ModuleRecord(0x75, ByteArray(10)), at)
            val end = if (answer == null) at else at + 8_000
            agenda += end to LabEvent.Lost(channel, end, badRecord = false)
        }
        override fun send(record: ModuleRecord) { sent++ }
        override fun wake() = Unit
        override fun close() = Unit
    }

    @Test
    fun `two channels in a row without STATE mean the ordinary firmware`() {
        for (series in listOf(LabSeries.FULL, LabSeries.BASE)) {
            val module = ClosingModule { false }
            assertEquals(LabSeriesEnd.NO_STATE, RfcommLab(module, series, false) {}.run().end)
            assertEquals(listOf(2, 0), listOf(module.openings, module.sent))
        }
    }

    @Test
    fun `a channel that has not opened says nothing about the firmware and STATE clears it of suspicion`() {
        fun openings(vararg answers: Boolean?): Int {
            val module = ClosingModule { answers.getOrElse(it - 1) { false } }
            assertEquals(LabSeriesEnd.NO_STATE, RfcommLab(module, LabSeries.FULL, false) {}.run().end)
            return module.openings
        }
        assertEquals(5, openings(null, false, null, null, false))
        assertEquals(5, openings(false, true, true, false, false))
    }

    @Test
    fun `losing the voice link aborts the series and keeps finished runs`() {
        module.changeSco(true)
        world.at(5_075_000) { module.changeSco(false) }
        val report = run(LabSeries.FULL)
        assertEquals(LabSeriesEnd.SCO_CHANGED, report.end)
        assertEquals(listOf(LabRunEnd.DONE, LabRunEnd.SCO_CHANGED), report.runs.map { it.end })
        assertEquals(2, module.runs.size)
        assertNotNull(module.runs.last().stoppedAt, "The module must be told to stop")
        assertTrue(report.runs.last().app.elapsedMs in 12_000..13_000)
        assertEquals(1, world.openedAt.size)
    }

    @Test
    fun `losing the voice link between runs aborts the series too`() {
        module.changeSco(true)
        world.at(5_061_500) { module.changeSco(false) }
        val report = run(LabSeries.FULL)
        assertEquals(LabSeriesEnd.SCO_CHANGED, report.end)
        assertEquals(listOf(LabRunEnd.DONE), report.runs.map { it.end })
        assertEquals(1, module.runs.size)
    }

    @Test
    fun `a broken channel ends the run and the series after one reopening`() {
        module.changeSco(true)
        world.at(5_080_000) { world.breakLink() }
        val report = run(LabSeries.FULL)
        assertEquals(LabSeriesEnd.LINK_LOST, report.end)
        assertEquals(listOf(LabRunEnd.DONE, LabRunEnd.LINK_LOST), report.runs.map { it.end })
        assertTrue(report.runs.last().app.elapsedMs in 17_000..18_000)
        assertNull(report.runs.last().stats)
        assertEquals(true, report.reopened)
        assertEquals(2, world.openedAt.size)
        assertEquals(5_082_000, world.openedAt.last())
        assertEquals(2, module.runs.size)
    }

    @Test
    fun `a failed reopening is not repeated`() {
        world.openFails = { it > 1 }
        world.at(5_005_000) { world.breakLink() }
        val report = run(one())
        assertEquals(false, report.reopened)
        assertEquals(2, world.openedAt.size)
    }

    @Test
    fun `STATS is awaited for five seconds and its absence does not stop the series`() {
        module.silentStats = { it == 1 }
        val report = run(one(SHORT, SHORT))
        assertEquals(listOf(LabRunEnd.NO_STATS, LabRunEnd.DONE), report.runs.map { it.end })
        assertNull(report.runs.first().stats)
        val (first, second) = module.runs
        assertTrue(second.start - assertNotNull(first.stoppedAt) in 6_950..7_050, "5 s for STATS and 2 s of pause")
    }

    @Test
    fun `a writer that never returns is a broken channel, not an endless wait`() {
        world.phoneWriteMs = { if (it > 5_004_000) 3_600_000 else 1 }
        val report = run(one(SHORT, SHORT))
        assertEquals(LabSeriesEnd.LINK_LOST, report.end)
        assertEquals(listOf(LabRunEnd.LINK_LOST), report.runs.map { it.end })
        assertTrue(world.now() < 5_035_000)
    }

    @Test
    fun `a refused RUN is reported and the next mode still runs`() {
        module.ackStatus = { if (it == 1) 1 else 0 }
        val report = run(one(SHORT, SHORT))
        assertEquals(listOf(LabRunEnd.REJECTED, LabRunEnd.DONE), report.runs.map { it.end })
        assertEquals(0, report.runs.first().app.sent)
    }

    @Test
    fun `a missing ACK ends the run after five seconds`() {
        module.silentAck = true
        val report = run(one())
        assertEquals(listOf(LabRunEnd.NO_ACK), report.runs.map { it.end })
        assertEquals(LabSeriesEnd.DONE, report.end)
    }

    @Test
    fun `stop ends the wait at once and a run with STOP and STATS`() {
        world.at(5_003_000) { lab.stop() }
        assertEquals(LabSeriesEnd.STOPPED, run(LabSeries.FULL).end)
        assertEquals(5_003_000, world.now())

        val again = LabWorld()
        val second = RfcommLab(again, one(), false) {}
        again.at(5_006_000) { second.stop() }
        val report = second.run()
        assertEquals(LabSeriesEnd.STOPPED, report.end)
        assertEquals(LabRunEnd.STOPPED, report.runs.single().end)
        assertNotNull(again.module.runs.single().stoppedAt)
        assertNotNull(report.runs.single().stats)
    }

    @Test
    fun `hanging up while the last STATS is on its way leaves the series complete`() {
        module.changeSco(true)
        world.at(5_010_100) { world.stall = 5_010_100L..5_010_900L }
        world.at(5_010_600) { module.changeSco(false) }
        val report = run(LabSeries(sco = true, waitMs = 1_000, runs = listOf(SHORT)))
        assertEquals(listOf(LabRunEnd.DONE), report.runs.map { it.end })
        assertEquals(LabSeriesEnd.DONE, report.end)
    }

    @Test
    fun `a channel closed right after the call is not reported as broken by the exchange`() {
        module.changeSco(true)
        world.at(5_005_000) { module.changeSco(false) }
        world.at(5_005_011) { world.breakLink() }
        val report = run(LabSeries(sco = true, waitMs = 1_000, runs = listOf(SHORT)))
        assertEquals(listOf(LabRunEnd.SCO_CHANGED), report.runs.map { it.end })
        assertEquals(LabSeriesEnd.SCO_CHANGED, report.end)
    }

    @Test
    fun `an echo of what was never sent is neither a confirmation nor an RTT sample`() {
        val exchange = LabExchange(SHORT, run = 1, startedAt = 0)
        assertNotNull(exchange.tick(0, busy = false))
        fun data(seq: Long, echo: Long) = LabWire.parse(LabWire.data(204, 1, seq, 0, echo, 0, 0)) as LabMessage.Data
        exchange.receive(data(0, echo = 40), at = 900)
        assertEquals(listOf(0L, 1L), with(exchange.sample(900)) { listOf(rttCount.toLong(), depth) })
        exchange.receive(data(1, echo = 0), at = 910)
        assertEquals(listOf(1L, 0L), with(exchange.sample(910)) { listOf(rttCount.toLong(), depth) })
    }

    @Test
    fun `a base series refuses to run during a call`() {
        module.changeSco(true)
        val report = run(LabSeries.BASE)
        assertEquals(LabSeriesEnd.SCO_CHANGED, report.end)
        assertTrue(report.runs.isEmpty())
    }

    @Test
    fun `finished runs are published as soon as they end`() {
        run(one(SHORT, SHORT))
        assertTrue(progress.any { it.phase == LabPhase.RUNNING && it.runs.size == 1 && it.current?.spec == SHORT })
        assertEquals(LabPhase.FINISHED, progress.last().phase)
        assertEquals(2, progress.last().runs.size)
    }

    private companion object {
        val SHORT = LabRunSpec(mode = 1, seconds = 10, size = 204, periodMs = 20, window = 8)
    }
}
