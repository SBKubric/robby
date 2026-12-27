package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters

/**
 * The module's sound on its way to SIP. A frame plays in the period its slot gives it, counted from the first frame;
 * a missing one is silence in its own place. The clocks of the two sides differ and delays change. Too many frames, or
 * a reserve that has been larger than usual for long, shift the positions by one frame at a time; when the positions no
 * longer fit at all, playback starts over from the frame that has just come. Not thread-safe.
 */
internal class Playback(private val counters: BridgeAudioCounters?) {
    // A queue in a ring; the slots in it grow.
    private val frames = Array(CAPACITY) { ByteArray(SipPcm.FRAME_BYTES) }
    private val slots = LongArray(CAPACITY)
    private var head = 0
    private var size = 0

    private var aligned = false
    private var startedOnce = false
    private var next = 0L // The slot whose turn it is.
    private var wait = 0 // Periods before that turn begins.
    private var lateHistory = 0 // One bit for each of the last eight frames, the newest one is the lowest.
    private var emptyInRow = 0
    private var reservedInRow = 0 // Played frames in a row that have left a reserve larger than usual.

    /** One frame: [SipPcm.FRAME_BYTES] of [pcm] from [offset] on. */
    fun offer(slot: Long, pcm: ByteArray, offset: Int) {
        val earliest = if (size > 0) slots[(head + size - 1) % CAPACITY] + 1 else next
        val late = aligned && slot < earliest
        lateHistory = (lateHistory shl 1 or if (late) 1 else 0) and LAST_EIGHT
        if (late) {
            counters?.frameLate()
            // Not "in a row": of a pair that no longer fits only the first frame may be late.
            if (lateHistory.countOneBits() < LATE_LIMIT) return
            drop()
        }
        if (!aligned) startFrom(slot)
        if (size == CAPACITY) {
            // Starting over here would never end: a group that does not fit would come again before playback begins.
            skipOldest()
            counters?.frameCrowdedOut()
        }
        val index = (head + size) % CAPACITY
        pcm.copyInto(frames[index], 0, offset, offset + SipPcm.FRAME_BYTES)
        slots[index] = slot
        size++
    }

    /** One period. False: silence, and the target is not touched. */
    fun read(target: ByteArray): Boolean {
        if (!aligned) return false
        if (wait > 0) {
            wait--
            return false
        }
        emptyInRow = if (size > 0) 0 else emptyInRow + 1
        val sound = size > 0 && slots[head] == next
        next++
        if (sound) {
            frames[head].copyInto(target)
            takeOldest()
        }
        reservedInRow = if (sound && size > USUAL_RESERVE) reservedInRow + 1 else 0
        if (reservedInRow == TEN_SECONDS) {
            // Left over from a stall: without this the delay would stay longer until the end of the call. One period goes,
            // with its frame if there is one; gaps further on stay where they are.
            if (slots[head] == next) takeOldest()
            next++
            counters?.frameSurplus()
            reservedInRow = 0
        }
        if (emptyInRow == EMPTY_LIMIT) drop()
        return sound
    }

    /** Forgets everything; the next frame starts a new playback. */
    fun clear() {
        drop()
        startedOnce = false
    }

    private fun startFrom(slot: Long) {
        if (startedOnce) counters?.playbackRealigned()
        startedOnce = true
        aligned = true
        next = slot
        wait = COLLECTED_AT_START - 1
        lateHistory = 0
        emptyInRow = 0
        reservedInRow = 0
    }

    private fun drop() {
        aligned = false
        while (size > 0) takeOldest()
    }

    /** Playback goes on from the frame after the oldest one; at least one more is there. */
    private fun skipOldest() {
        takeOldest()
        next = maxOf(next, slots[head])
    }

    private fun takeOldest() {
        frames[head].fill(0)
        head = (head + 1) % CAPACITY
        size--
    }

    private companion object {
        const val CAPACITY = 7
        const val COLLECTED_AT_START = 2
        const val EMPTY_LIMIT = 3
        const val LATE_LIMIT = 3
        const val LAST_EIGHT = 0xff
        const val USUAL_RESERVE = 1
        const val TEN_SECONDS = 500
    }
}
