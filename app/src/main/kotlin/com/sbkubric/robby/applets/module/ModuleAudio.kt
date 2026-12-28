package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.bridge.BridgeAudioCounters

/**
 * What may leave for the module and when: the source's 20 ms, the window and the confirmations of one channel.
 * Belongs to the link's worker; does no I/O and reads no clock. [frames] is announced in `audio_start`,
 * [window] in SETUP.
 */
internal class ModuleAudio(private val frames: Int, private val window: Int) {
    sealed interface Outgoing {
        val ack: Long

        /** Takes the next `seq` of the channel. [slot] is the number of the first frame in [pcm]. */
        class Audio(val sid: Long, val slot: Long, override val ack: Long, val pcm: ByteArray) : Outgoing
        class Ack(override val ack: Long) : Outgoing
    }

    // Both directions of the channel, across calls.
    private var sent = 0L
    private var confirmed = 0L
    private var closedSince: Long? = null
    private var expected = 0L // The next seq of the module.
    private var unreportedSince: Long? = null

    // The current call.
    private var sid: Long? = null
    private var paused: Long? = null
    private var counters: BridgeAudioCounters? = null
    private var tickAt = 0L
    private var nextSlot = 0L
    private var turn = false
    private val waiting = ArrayDeque<ByteArray>() // Consecutive frames that end just before nextSlot.
    private var waitingSince: Long? = null // Since when it has never been empty.

    val open: Boolean get() = inFlight() + frames <= window

    init {
        require(frames in 1..2)
    }

    fun start(sid: Long, now: Long, counters: BridgeAudioCounters?) {
        if (paused == sid) { // The time of the pause counts, as it does for a stall.
            this.sid = sid
            this.counters = counters
            paused = null
            return
        }
        stop()
        this.sid = sid
        this.counters = counters
        tickAt = now
        nextSlot = 0
    }

    /** For [start] with the same call. */
    fun pause() {
        val call = sid
        stop()
        paused = call
    }

    fun stop() {
        sid = null
        paused = null
        counters = null
        turn = false
        waiting.clear()
        waitingSince = null
    }

    /** Takes the frames that are due; a frame the recipient has not sent in time is silence. */
    fun tick(now: Long, pull: () -> ByteArray?) {
        if (sid == null || now < tickAt) return
        var due = (now - tickAt) / FRAME_MS + 1
        val missed = (due - WAITING_FRAMES).coerceAtLeast(0)
        nextSlot += missed
        tickAt += missed * FRAME_MS
        due -= missed
        while (due-- > 0) {
            waiting.addLast(pull()?.takeIf { it.size == PCM_BYTES } ?: ByteArray(PCM_BYTES))
            if (waiting.size > WAITING_FRAMES) waiting.removeFirst()
            nextSlot++
            tickAt += FRAME_MS
        }
        val since = waitingSince ?: now.also { waitingSince = it }
        if (now >= since + BACKLOG_MS) {
            // Left over from a stall: without this the delay would stay longer until the end of the call.
            waiting.removeFirst()
            waitingSince = if (waiting.isEmpty()) null else now
        }
        turn = true
    }

    /** Call only when the writer is free: a returned record has to be sent. At most one AUDIO per source interval. */
    fun next(now: Long): Outgoing? {
        val call = sid
        if (call != null && turn && waiting.size >= frames) {
            turn = false
            val slot = nextSlot - waiting.size
            val pcm = ByteArray(frames * PCM_BYTES)
            repeat(frames) { waiting.removeFirst().copyInto(pcm, it * PCM_BYTES) }
            if (waiting.isEmpty()) waitingSince = null
            if (open) {
                sent++
                noteWindow(now)
                counters?.framesInFlight(inFlight().toInt())
                return Outgoing.Audio(call, slot, report(), pcm)
            }
            counters?.framesSkipped(frames)
        }
        return overdueAck(now)
    }

    /** The confirmation that has waited for a record with sound long enough. Call only when the writer is free. */
    fun overdueAck(now: Long): Outgoing.Ack? {
        val since = unreportedSince ?: return null
        return if (now >= since + ACK_AFTER_MS) Outgoing.Ack(report()) else null
    }

    fun received(sequence: Long, now: Long) {
        expected = sequence + 1
        if (unreportedSince == null) unreportedSince = now
    }

    /** False when the module breaks the protocol: it confirms less than before or more than was sent. */
    fun acknowledged(ack: Long, now: Long): Boolean {
        if (ack !in confirmed..sent) return false
        confirmed = ack
        noteWindow(now)
        return true
    }

    fun stalled(now: Long): Boolean = closedSince?.let { now >= it + STALL_MS } == true

    /** When there may be something to do without any event. */
    fun wakeAt(writerFree: Boolean): Long = minOf(
        if (sid == null) Long.MAX_VALUE else tickAt,
        unreportedSince?.takeIf { writerFree }?.plus(ACK_AFTER_MS) ?: Long.MAX_VALUE,
        closedSince?.plus(STALL_MS) ?: Long.MAX_VALUE,
    )

    private fun report(): Long {
        unreportedSince = null
        return expected
    }

    private fun inFlight(): Long = (sent - confirmed) * frames

    private fun noteWindow(now: Long) {
        closedSince = if (open) null else closedSince ?: now
    }

    private companion object {
        const val PCM_BYTES = 320
        const val FRAME_MS = 20L
        const val WAITING_FRAMES = 2
        const val BACKLOG_MS = 1_000L
        const val ACK_AFTER_MS = 100L
        const val STALL_MS = 2_000L
    }
}
