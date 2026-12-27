package com.sbkubric.robby.lab

import com.sbkubric.robby.core.module.ModuleRecord

/**
 * The clock and the one SPP channel, as the stand's single worker sees them. Only [poll] waits; the outcome of
 * [open] and [send] comes back as an event. [wake] is the only call allowed from another thread.
 */
internal interface LabPort {
    /** Monotonic milliseconds. */
    fun now(): Long

    /** The next event, or null once [until] has come. */
    fun poll(until: Long): LabEvent?
    fun wake()
    fun open(channel: Int)

    /** One record in work at a time: wait for [LabEvent.Written]. */
    fun send(record: ModuleRecord)

    /** Also abandons an opening. No event reports it. */
    fun close()
}

/** [channel] tells events of a channel that is already closed from those of its successor. */
internal sealed interface LabEvent {
    val channel: Int

    class Opened(override val channel: Int) : LabEvent
    class Received(override val channel: Int, val record: ModuleRecord, val at: Long) : LabEvent
    class Written(override val channel: Int, val tookMs: Long) : LabEvent

    /** Not opened, closed or broken; [badRecord]: closed by the phone because of what the module sent. */
    class Lost(override val channel: Int, val at: Long, val badRecord: Boolean) : LabEvent
    data object Wake : LabEvent {
        override val channel = 0
    }
}

internal enum class LabRunEnd { DONE, NO_STATS, NO_ACK, REJECTED, STOPPED, SCO_CHANGED, LINK_LOST }

internal enum class LabSeriesEnd { DONE, STOPPED, SCO_CHANGED, LINK_LOST, NO_CALL, NO_LINK, NO_STATE }

internal enum class LabPhase { WAITING, RUNNING, PAUSE, REOPENING, FINISHED }

internal class LabSecond(val app: LabSample, val state: LabMessage.State)

internal class LabRunResult(
    val spec: LabRunSpec, val run: Int, val end: LabRunEnd, val app: LabSample, val tailRecords: Long,
    val stats: LabMessage.Stats?, val seconds: List<LabSecond>, val sniffSeen: Boolean,
)

/** [end]: null while the series goes on. [reopened]: whether the one attempt after a broken channel succeeded; null if none. */
internal class LabReport(
    val series: LabSeries, val holdActive: Boolean, val runs: List<LabRunResult>, val end: LabSeriesEnd?,
    val reopened: Boolean?, val badRecord: Boolean,
)

internal class LabCurrent(val spec: LabRunSpec, val run: Int, val app: LabSample?)

internal class LabProgress(
    val series: LabSeries, val phase: LabPhase, val connected: Boolean, val state: LabMessage.State?, val current: LabCurrent?,
    val runs: List<LabRunResult>, val report: LabReport?,
)

/** Runs one series on the calling thread, from waiting for the module to the report. Use an instance once. */
internal class RfcommLab(
    private val port: LabPort, private val series: LabSeries, private val holdActive: Boolean, private val publish: (LabProgress) -> Unit,
) {
    @Volatile private var stopRequested = false

    // Everything below belongs to the thread in run().
    private val results = mutableListOf<LabRunResult>()
    private var channel = 0
    private var opening = false
    private var openedAt = 0L // When the last opening began.
    private var connected = false
    private var busy = false
    private var lostAt: Long? = null
    private var badRecord = false
    private var state: LabMessage.State? = null
    private var silentChannels = 0 // In a row: opened and lost without a STATE.
    private var lastRun = 0
    private var current: LabCurrent? = null

    // The run in progress.
    private var exchange: LabExchange? = null
    private var ack: Pair<LabMessage.Ack, Long>? = null
    private var stats: LabMessage.Stats? = null
    private var sniffSeen = false

    /** Any thread. A run in progress still sends STOP and waits for its STATS. */
    fun stop() {
        stopRequested = true
        port.wake()
    }

    fun run(): LabReport {
        var reopened: Boolean? = null
        val end = try {
            val end = waitUntilReady() ?: runAll()
            if (end == LabSeriesEnd.LINK_LOST) reopened = reopen()
            end
        } finally {
            port.close()
        }
        val report = LabReport(series, holdActive, results.toList(), end, reopened, badRecord)
        connected = false
        current = null
        publish(LabPhase.FINISHED, report)
        return report
    }

    private fun waitUntilReady(): LabSeriesEnd? {
        val deadline = port.now() + series.waitMs
        var everConnected = false
        publish(LabPhase.WAITING)
        while (true) {
            everConnected = everConnected || connected
            val now = port.now()
            val sco = state?.sco
            when {
                stopRequested -> return LabSeriesEnd.STOPPED
                sco == series.sco -> return null
                sco != null && !series.sco -> return LabSeriesEnd.SCO_CHANGED
                // The laboratory firmware sends STATE at once; the ordinary one waits for the bridge's SETUP.
                silentChannels >= SILENT_CHANNELS -> return LabSeriesEnd.NO_STATE
                now >= deadline -> return if (everConnected) LabSeriesEnd.NO_CALL else LabSeriesEnd.NO_LINK
            }
            // The next thing to do about the channel: give a hanging opening up, or open it 2 s after the last loss.
            val turn = when {
                connected -> deadline
                opening -> openedAt + OPEN_LIMIT_MS
                else -> lostAt?.plus(REOPEN_AFTER_MS) ?: now
            }
            if (now >= turn) {
                if (opening) abandon(now) else open()
                continue
            }
            val before = connected to state
            pump(minOf(deadline, turn))
            if (before != connected to state) publish(LabPhase.WAITING)
        }
    }

    private fun runAll(): LabSeriesEnd {
        for ((index, spec) in series.runs.withIndex()) {
            if (index > 0) {
                current = null
                publish(LabPhase.PAUSE)
                val until = port.now() + PAUSE_MS
                while (port.now() < until && interruption() == null) pump(until)
            }
            interruption()?.let { return it }
            val result = oneRun(spec)
            results += result
            when (result.end) {
                LabRunEnd.LINK_LOST -> return LabSeriesEnd.LINK_LOST
                LabRunEnd.SCO_CHANGED -> return LabSeriesEnd.SCO_CHANGED
                LabRunEnd.STOPPED -> return LabSeriesEnd.STOPPED
                LabRunEnd.DONE, LabRunEnd.NO_STATS, LabRunEnd.NO_ACK, LabRunEnd.REJECTED -> Unit
            }
        }
        return LabSeriesEnd.DONE
    }

    private fun interruption(): LabSeriesEnd? = when {
        !connected -> LabSeriesEnd.LINK_LOST
        state?.sco != series.sco -> LabSeriesEnd.SCO_CHANGED
        stopRequested -> LabSeriesEnd.STOPPED
        else -> null
    }

    private fun oneRun(spec: LabRunSpec): LabRunResult {
        val run = ++lastRun
        ack = null
        stats = null
        sniffSeen = false
        current = LabCurrent(spec, run, null)
        publish(LabPhase.RUNNING)

        var end: LabRunEnd? = null
        val seconds = mutableListOf<LabSecond>()
        sendControl(LabWire.run(spec, run, holdActive))
        val ackDeadline = port.now() + ANSWER_LIMIT_MS
        while (ack == null && connected && port.now() < ackDeadline) pump(ackDeadline)

        val accepted = ack
        val exchange = LabExchange(spec, run, accepted?.second ?: port.now())
        when {
            !connected -> end = LabRunEnd.LINK_LOST
            accepted == null -> end = LabRunEnd.NO_ACK
            accepted.first.status != 0 || accepted.first.version != LabWire.VERSION -> end = LabRunEnd.REJECTED
            else -> {
                this.exchange = exchange
                noteAcl()
                end = exchangeUntil(accepted.second, spec, run, exchange, seconds)
            }
        }
        exchange.finish(lostAt.takeIf { !connected } ?: port.now())
        // STOP also after a missing ACK: the module may have started without the phone knowing.
        if (connected && end != LabRunEnd.REJECTED && sendControl(LabWire.stop(run)) && end != LabRunEnd.NO_ACK) {
            val deadline = port.now() + ANSWER_LIMIT_MS
            while (stats == null && connected && port.now() < deadline) pump(deadline)
        }
        this.exchange = null
        val finished = when {
            end == LabRunEnd.SCO_CHANGED || end == LabRunEnd.STOPPED -> end
            // The phone had to give the channel up, or lost it, before the run was over for both sides.
            !connected && stats == null -> LabRunEnd.LINK_LOST
            end != null -> end
            stats == null -> LabRunEnd.NO_STATS
            else -> LabRunEnd.DONE
        }
        return LabRunResult(spec, run, finished, exchange.sample(port.now()), exchange.tailRecords, stats, seconds, sniffSeen)
    }

    /** Null when the time is up as planned. */
    private fun exchangeUntil(
        startedAt: Long, spec: LabRunSpec, run: Int, exchange: LabExchange, seconds: MutableList<LabSecond>,
    ): LabRunEnd? {
        val end = startedAt + spec.seconds * 1000L
        var second = startedAt + 1_000
        while (true) {
            while (pump(port.now())) { /* Everything that has already come precedes the next decision. */ }
            val now = port.now()
            if (now >= second) {
                val sample = exchange.sample(now)
                state?.let { seconds += LabSecond(sample, it) }
                current = LabCurrent(spec, run, sample)
                publish(LabPhase.RUNNING)
                second += ((now - second) / 1_000 + 1) * 1_000
            }
            when {
                !connected -> return LabRunEnd.LINK_LOST
                state?.sco != series.sco -> return LabRunEnd.SCO_CHANGED
                stopRequested -> return LabRunEnd.STOPPED
                now >= end -> return null
            }
            exchange.tick(now, busy)?.let(::send)
            pump(minOf(end, second, exchange.wakeAt(busy)))
        }
    }

    /** 2.4, 7: one attempt, 2 s after the loss. The series is over either way. */
    private fun reopen(): Boolean? {
        current = null
        publish(LabPhase.REOPENING)
        val from = (lostAt ?: port.now()) + REOPEN_AFTER_MS
        while (port.now() < from && !stopRequested) pump(from)
        if (stopRequested) return null
        open()
        val deadline = port.now() + OPEN_LIMIT_MS
        while (opening && !stopRequested && port.now() < deadline) pump(deadline)
        return connected
    }

    /** False when the writer has not become free in time or the channel is gone; the channel is closed then. */
    private fun sendControl(record: ModuleRecord): Boolean {
        val deadline = port.now() + ANSWER_LIMIT_MS
        while (busy && connected && port.now() < deadline) pump(deadline)
        if (!connected) return false
        if (busy) {
            abandon(port.now())
            return false
        }
        send(record)
        return true
    }

    private fun send(record: ModuleRecord) {
        busy = true
        port.send(record)
    }

    private fun open() {
        opening = true
        openedAt = port.now()
        port.open(++channel)
    }

    private fun abandon(at: Long) {
        port.close()
        lost(at)
    }

    private fun lost(at: Long) {
        if (connected && state == null) silentChannels++
        channel++ // Whatever the old channel still reports is not ours.
        lostAt = at
        opening = false
        connected = false
        busy = false
        state = null
        lastRun = 0
    }

    /** Waits for one event and applies it. False if none came. */
    private fun pump(until: Long): Boolean {
        val event = port.poll(until) ?: return false
        if (event.channel != channel) return true
        when (event) {
            is LabEvent.Opened -> {
                opening = false
                connected = true
            }
            is LabEvent.Lost -> {
                badRecord = badRecord || event.badRecord
                port.close()
                lost(event.at)
            }
            is LabEvent.Written -> {
                busy = false
                exchange?.written(event.tookMs)
            }
            is LabEvent.Received -> received(LabWire.parse(event.record), event.at)
            LabEvent.Wake -> Unit
        }
        return true
    }

    private fun received(message: LabMessage, at: Long) {
        when (message) {
            is LabMessage.State -> {
                state = message
                silentChannels = 0
                noteAcl()
            }
            is LabMessage.Ack -> if (message.run == lastRun && ack == null) ack = message to at
            is LabMessage.Stats -> if (message.run == lastRun) stats = message
            is LabMessage.Data -> exchange?.receive(message, at)
            is LabMessage.Echo -> exchange?.receive(message)
        }
    }

    private fun noteAcl() {
        if (state?.aclMode == ACL_SNIFF) sniffSeen = true
    }

    private fun publish(phase: LabPhase, report: LabReport? = null) {
        publish(LabProgress(series, phase, connected, state, current, results.toList(), report))
    }

    private companion object {
        const val ANSWER_LIMIT_MS = 5_000L
        const val PAUSE_MS = 2_000L
        const val REOPEN_AFTER_MS = 2_000L
        const val OPEN_LIMIT_MS = 12_000L
        const val SILENT_CHANNELS = 2
        const val ACL_SNIFF = 2
    }
}
