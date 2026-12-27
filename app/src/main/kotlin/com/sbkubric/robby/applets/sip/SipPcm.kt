package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters

/**
 * Per-attachment bounded queues. Each direction has a lock of its own, held for the copy of one record at most and never
 * during a call to anyone else. So waiting for it costs the native media clock and the module's worker next to nothing,
 * whereas giving up on it would lose a frame.
 */
internal class SipPcm(private val counters: BridgeAudioCounters? = null) {
    private val toSip = Playback(counters)
    private val toModule = Ring()
    @Volatile private var open = false // Written under both locks; counting reads it without one.
    private var closed = false

    private inline fun locked(action: () -> Unit) = synchronized(toSip) { synchronized(toModule) { action() } }

    fun open() = locked { if (!closed) open = true }

    fun pause() = locked { clear() }

    fun close() = locked {
        closed = true
        clear()
    }

    private fun clear() {
        open = false
        toSip.clear()
        toModule.clear()
    }

    /**
     * The frames of one record, from [slot] on: they are heard as a whole. True if the pipe is open; whether they are
     * still in time shows in the counters.
     */
    fun offerFromModule(slot: Long, pcm: ByteArray): Boolean {
        if (pcm.isEmpty() || pcm.size % FRAME_BYTES != 0) return false
        synchronized(toSip) {
            if (!open) return false
            for (frame in 0 until pcm.size / FRAME_BYTES) toSip.offer(slot + frame, pcm, frame * FRAME_BYTES)
        }
        return true
    }

    fun offerFromSip(frame: ByteArray): Boolean {
        if (frame.size != FRAME_BYTES) return false
        if (open) counters?.frameFromSip(frame)
        synchronized(toModule) {
            if (!open) return false
            toModule.offer(frame)
        }
        return true
    }

    /** Always fills the target: the frame whose turn it is, or silence. */
    fun readForSip(target: ByteArray) {
        if (!synchronized(toSip) { open && toSip.read(target) }) target.fill(0)
        if (open) counters?.frameToSip(target)
    }

    fun pollForModule(): ByteArray? {
        val frame = ByteArray(FRAME_BYTES)
        return if (synchronized(toModule) { open && toModule.read(frame) }) frame else null
    }

    /**
     * Frames of the recipient. They come and are taken every 20 ms, but by two clocks: after a read the queue is usually
     * empty, or one frame deep if their phases require it, or now one and now the other. A backlog is what has been
     * above the usual depth for a second.
     */
    private class Ring {
        private val frames = Array(3) { ByteArray(FRAME_BYTES) }
        private var head = 0
        private var size = 0

        private var listened = false
        private var started = false // A frame has been read.
        private var missed = 0 // Reads in a row that have found nothing.

        // The usual depth after a read, added up over a second. While [learning] it is a guess: no frame is waiting, or
        // exactly one if a late frame has just shown that the phases require it.
        private var usual = 0
        private var learning = true
        private var reads = 0
        private var depth = 0

        // Reads in a row that have left something behind.
        private var run = 0
        private var runDepth = 0
        private var lowest = 0

        fun offer(frame: ByteArray) {
            if (size == frames.size) advance() // Prefer recent speech to stale backlog after a stall.
            frame.copyInto(frames[(head + size) % frames.size])
            size++
        }

        fun read(target: ByteArray): Boolean {
            if (!listened) {
                listened = true
                while (size > 1) advance() // It has piled up while nobody listened.
            }
            if (size == 0) {
                missed++
                return false
            }
            if (started && missed == 1) expect(ONE_FRAME) // A longer silence is a stall of the source.
            started = true
            missed = 0
            frames[head].copyInto(target)
            advance()

            lowest = if (run == 0) size else minOf(lowest, size)
            run = if (size > 0) run + 1 else 0
            runDepth = if (size > 0) runDepth + size else 0
            depth += size
            if (run == READS_A_SECOND) dropBacklog()
            if (++reads >= READS_A_SECOND) learn()
            return true
        }

        /** Left over from a stall: without this the delay would stay longer until the end of the call. */
        private fun dropBacklog() {
            // If the phases make the depth change, it reaches zero. So all that stays below the changes is of no use.
            val changes = runDepth - run * lowest >= ONE_FRAME / 10
            val backlog = if (learning && changes) lowest else minOf(lowest, (runDepth - usual + ONE_FRAME / 4) / ONE_FRAME)
            repeat(backlog) { advance() }
            run = 0
            runDepth = 0
            if (backlog > 0) forgetSecond()
        }

        private fun learn() {
            if (!learning) {
                // The clocks drift past each other slowly; a stall changes the depth at once.
                usual = minOf(depth, usual + ONE_FRAME / 10, ONE_FRAME)
            } else if (run < READS_A_SECOND / 2) {
                // The queue has been empty not long ago; whatever has begun since then may be a backlog.
                usual = minOf(depth - runDepth, ONE_FRAME)
                learning = false
            }
            forgetSecond()
        }

        private fun expect(guess: Int) {
            usual = guess
            learning = true
            forgetSecond()
        }

        private fun forgetSecond() {
            reads = 0
            depth = 0
        }

        private fun advance() {
            frames[head].fill(0)
            head = (head + 1) % frames.size
            size--
        }

        fun clear() {
            while (size > 0) advance()
            listened = false
            started = false
            missed = 0
            run = 0
            runDepth = 0
            expect(0)
        }
    }

    companion object {
        const val FRAME_BYTES = 320
        private const val READS_A_SECOND = 50
        private const val ONE_FRAME = READS_A_SECOND // Its share in the sum of the depths of a second.
    }
}
