package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Playback of the module's sound by slot: audio-over-rfcomm.md, 3.8, 1–5. The recipient's phone sets the pace. */
class PlaybackTest {
    private val counters = BridgeAudioCounters()
    private val pipe = SipPcm(counters).apply { open() }
    private val target = ByteArray(SipPcm.FRAME_BYTES)

    private fun offer(vararg slots: Long) = slots.forEach { slot ->
        assertTrue(pipe.offerFromModule(slot, ByteArray(SipPcm.FRAME_BYTES) { (slot % 100 + 1).toByte() }))
    }

    /** The slot that plays now (they stay below 100 here), or null for silence. */
    private fun play(): Int? {
        pipe.readForSip(target)
        return (target.last() - 1).takeIf { it >= 0 }
    }

    private fun play(periods: Int): List<Int?> = List(periods) { play() }

    private fun late() = counters.summary(0).substringAfter("опоздало ").substringBefore(",").toInt()
    private fun crowdedOut() = counters.summary(0).substringAfter("сброшено ").substringBefore(",").toInt()
    private fun surplus() = counters.summary(0).substringAfter("лишних ").substringBefore(",").toInt()
    private fun realigned() = counters.summary(0).substringAfter("подстроек ").substringBefore(".").toInt()

    @Test
    fun `the first frame waits until two have been collected`() {
        offer(5)
        assertEquals(null, play())
        offer(6)
        assertEquals(5, play())
        offer(7)
        assertEquals(listOf<Int?>(6, 7), play(2))
        assertEquals(listOf(0, 0), listOf(late(), realigned()))
    }

    @Test
    fun `a missing slot is silence and the next frame does not take its place`() {
        offer(0)
        assertEquals(null, play())
        offer(2)
        assertEquals(listOf(0, null, 2), play(3))
        assertEquals(listOf(0, 0), listOf(late(), realigned()))
    }

    @Test
    fun `a frame behind the position is dropped and counted`() {
        offer(0)
        assertEquals(listOf(null, 0, null, null), play(4))
        offer(1, 2, 3) // Slots 1 and 2 have been played as silence.
        assertEquals(3, play())
        assertEquals(listOf(2, 0), listOf(late(), realigned()))
    }

    @Test
    fun `three late frames of the last eight start over from the third one`() {
        offer(20)
        assertEquals(listOf(null, 20), play(2))
        offer(10, 22, 11, 23, 24, 25, 26, 27) // Two of eight.
        assertEquals(listOf(2, 0), listOf(late(), realigned()))
        offer(12) // The first one is nine frames ago.
        assertEquals(listOf(3, 0), listOf(late(), realigned()))
        offer(13)
        assertEquals(listOf(4, 1), listOf(late(), realigned()))
        assertEquals(listOf(null, 13, null), play(3))
        offer(1, 2) // What was late before the new start does not count any more.
        assertEquals(listOf(6, 1), listOf(late(), realigned()))
        offer(3)
        assertEquals(listOf(7, 2), listOf(late(), realigned()))
    }

    @Test
    fun `a new start after silence forgets the late frames as well`() {
        offer(5)
        assertEquals(listOf(null, 5), play(2))
        offer(1, 2)
        assertEquals(listOf<Int?>(null, null, null), play(3))
        offer(20, 3, 4)
        assertEquals(listOf(4, 1), listOf(late(), realigned()))
        assertEquals(listOf(null, 20), play(2))
    }

    @Test
    fun `an eighth frame takes the place of the oldest one only and nothing waits again`() {
        offer(0)
        assertEquals(listOf(null, 0), play(2))
        offer(1, 2, 3, 4, 5, 6, 7)
        assertEquals(0, crowdedOut())
        offer(8)
        assertEquals((2..8).toList<Int?>(), play(7))
        offer(9)
        assertEquals(9, play(), "The positions have moved by one frame and stay so")
        assertEquals(listOf(0, 1, 0), listOf(late(), crowdedOut(), realigned()))
    }

    @Test
    fun `the oldest frame gives way before the start and after a gap as well`() {
        offer(0, 1, 2, 3, 4, 5, 6, 7, 8)
        assertEquals(listOf(null, 2), play(2))
        offer(10) // Slot 9 is missing.
        assertEquals(2, crowdedOut())
        offer(11)
        assertEquals(listOf(4, 5, 6, 7, 8, null, 10), play(7))
        assertEquals(listOf(0, 3, 0), listOf(late(), crowdedOut(), realigned()))
    }

    @Test
    fun `a slot that does not grow is late`() {
        offer(5, 7, 6, 7)
        assertEquals(2, late())
        assertEquals(listOf(null, 5, null, 7), play(4))
        assertEquals(0, realigned())
    }

    @Test
    fun `three empty periods in a row start over and two do not`() {
        offer(0)
        assertEquals(listOf(null, 0, null, null), play(4))
        offer(3)
        assertEquals(listOf<Int?>(3, null, null, null), play(4))
        offer(7) // Its turn by the old positions.
        assertEquals(listOf(null, 7), play(2))
        assertEquals(listOf(0, 1), listOf(late(), realigned()))
    }

    @Test
    fun `silence of a missing slot is not an empty buffer`() {
        offer(0)
        assertEquals(listOf(null, 0), play(2))
        offer(3)
        assertEquals(listOf(null, null, 3), play(3))
        offer(4) // Were the gap counted as empty, this would be the first of a new start.
        assertEquals(4, play())
        assertEquals(null, play())
        offer(8) // One empty period and two missing slots are not three empty periods.
        assertEquals(listOf(null, null, 8), play(3))
        assertEquals(0, realigned())
    }

    /** One frame comes in each period but [gapAt]; how many newer ones stay behind the one that plays, null for silence. */
    private fun depthsAfterReserve(extra: Int, periods: Int, gapAt: Int = -1): List<Int?> {
        val target = ByteArray(SipPcm.FRAME_BYTES)
        val playback = Playback(counters)
        fun offer(slot: Long) = playback.offer(slot, ByteBuffer.allocate(SipPcm.FRAME_BYTES).putInt(slot.toInt()).array(), 0)
        for (slot in 0L..extra) offer(slot)
        playback.read(target)
        return List(periods) { period ->
            val sound = playback.read(target)
            val behind = period + extra - ByteBuffer.wrap(target).int
            val next = period + extra + 1L
            if (period != gapAt) offer(next)
            behind.takeIf { sound }
        }
    }

    @Test
    fun `sound that has been waiting for ten seconds gives up one frame and then waits ten seconds again`() {
        assertEquals(List(500) { 3 } + List(500) { 2 } + List(1_000) { 1 }, depthsAfterReserve(extra = 3, periods = 2_000))
        assertEquals(listOf(0, 0, 2, 0), listOf(late(), crowdedOut(), surplus(), realigned()))
    }

    @Test
    fun `a single frame that waits is the usual reserve`() {
        assertEquals(List(5_000) { 1 }, depthsAfterReserve(extra = 1, periods = 5_000))
        assertEquals(0, surplus())
    }

    @Test
    fun `a missing frame begins the ten seconds anew`() {
        val depths = depthsAfterReserve(extra = 2, periods = 1_000, gapAt = 300) // Heard as silence in period 303.
        assertEquals(List(303) { 2 } + listOf(null) + List(500) { 2 } + List(196) { 1 }, depths)
    }

    /** Slots that play, one frame comes in each period until the last of [slots]; two of them wait behind the first one. */
    private fun played(slots: List<Int>, periods: Int): List<Int?> {
        val target = ByteArray(SipPcm.FRAME_BYTES)
        val playback = Playback(counters)
        val source = slots.iterator()
        fun offer() {
            if (source.hasNext()) source.next().let { playback.offer(it.toLong(), ByteBuffer.allocate(SipPcm.FRAME_BYTES).putInt(it).array(), 0) }
        }
        repeat(3) { offer() }
        playback.read(target)
        return List(periods) {
            val sound = playback.read(target)
            offer()
            ByteBuffer.wrap(target).int.takeIf { sound }
        }
    }

    @Test
    fun `giving up a frame takes one period away and leaves the gaps behind it in their places`() {
        val slots = (0..500) + (503..510)
        assertEquals((0..499) + listOf(null, null) + (503..510), played(slots, periods = 510))
        assertEquals(listOf(0, 0, 1, 0), listOf(late(), crowdedOut(), surplus(), realigned()))
    }

    @Test
    fun `if the next slot is missing its silence is given up and no sound`() {
        val slots = (0..499) + (501..510)
        assertEquals((0..499) + (501..510), played(slots, periods = 510))
        assertEquals(listOf(0, 0, 1, 0), listOf(late(), crowdedOut(), surplus(), realigned()))
    }

    @Test
    fun `an hour with clocks that differ does not end in silence`() {
        for (frames in 1..2) for (ppm in listOf(-100, -40, -20, 20, 40, 100)) for (jitter in listOf(0.0, 15.0)) for (phase in listOf(3.0, 11.0)) {
            val call = Call(ppm, jitter, phase, frames).run(minutes = 60)
            val label = "frames $frames, $ppm ppm, jitter $jitter, phase $phase: $call"
            assertTrue(call.sounding > 0.995, label)
            assertTrue(call.lastMinute > 0.98, label)
            // 100 ppm make 360 ms in an hour, eighteen frames.
            assertTrue(call.realigned <= 40, label)
        }
    }

    @Test
    fun `an hour of an even stream gives up nothing, whatever the phase`() {
        for (frames in 1..2) for (jitter in listOf(0.0, 5.0)) for (phase in 0 until 20) {
            val call = Call(0, jitter, phase + 0.5, frames, readerJitter = jitter).run(minutes = 60)
            val label = "frames $frames, jitter $jitter, phase $phase: $call"
            assertEquals(0, call.surplus, label)
            assertEquals(0, call.realigned, label)
            assertTrue(call.sounding > 0.9999, label)
        }
    }

    @Test
    fun `sixty seconds after a stall of 120 or 160 ms the delay is what it was`() {
        for (length in listOf(120.0, 160.0)) for (frames in 1..2) for (jitter in listOf(0.0, 10.0)) for (phase in 0 until 20) {
            val call = Call(0, jitter, phase + 0.5, frames, stalls = { if (it in 60_000.0..60_000.0 + length) 60_000 + length else it }).run(minutes = 4)
            val label = "$length ms, frames $frames, jitter $jitter, phase $phase: ${call.delay(30, 60)} then ${call.delay(121, 240)} ms. $call"
            assertTrue(abs(call.delay(121, 240) - call.delay(30, 60)) <= 25, label)
            assertTrue(call.sounding > 0.99, label)
        }
    }

    @Test
    fun `a lasting change of the delay by 40 ms costs a moment and not the rest of the call`() {
        for (step in listOf(-40.0, 40.0)) for (phase in 0..19 step 5) for (jitter in listOf(0.0, 15.0)) {
            val call = Call(0, jitter, phase + 0.5, stalls = { if (it >= 60_000) it + step else it }).run(minutes = 2)
            val label = "$step ms, phase $phase, jitter $jitter: $call"
            assertTrue(call.sounding > 0.99, label)
            assertTrue(call.lastMinute > 0.99, label)
        }
    }

    /**
     * Share of silence with sound that comes in groups, as 3.9, 4 asks. [phase]: of the first read after the first group.
     * The start is left out, as in the reviewer's test of the firmware.
     */
    private fun silenceInGroups(group: Int, phase: Double, jitter: Double, seed: Int): Double {
        val playback = Playback(null)
        val random = Random(seed)
        val frame = ByteArray(SipPcm.FRAME_BYTES) { 42 }
        val target = ByteArray(SipPcm.FRAME_BYTES)
        var slot = 0L
        var arrival = jitter * random.nextDouble()
        var silent = 0
        repeat(PERIODS) { period ->
            while (arrival <= phase + period * 20) {
                repeat(group) { playback.offer(slot++, frame, 0) }
                arrival = maxOf(arrival, slot * 20 + jitter * random.nextDouble())
            }
            if (!playback.read(target) && period >= 100) silent++
        }
        return silent / (PERIODS - 100.0)
    }

    @Test
    fun `frames that come in groups play with next to no silence`() {
        for (group in 3..6) for (jitter in listOf(0.0, 5.0, 15.0)) for (step in 0 until group * 16) for (seed in 1..3) {
            val silence = silenceInGroups(group, step * 1.25, jitter, seed)
            assertTrue(silence <= 0.02, "groups of $group, jitter $jitter, phase ${step * 1.25}: $silence")
        }
    }

    @Test
    fun `of a whole window that comes at once only the oldest frames are lost`() {
        for (window in 6..12) {
            val pipe = SipPcm(BridgeAudioCounters()).apply { open() }
            val heard = mutableListOf<Int>()
            fun period() {
                pipe.readForSip(target)
                if (target.last() > 0) heard += target.last().toInt()
            }
            fun come(slot: Int) = assertTrue(pipe.offerFromModule(slot.toLong(), ByteArray(SipPcm.FRAME_BYTES) { (slot + 1).toByte() }))
            for (slot in 0 until 20) {
                come(slot)
                period()
            }
            repeat(window) { period() }
            for (slot in 20 until 20 + window) come(slot)
            for (slot in 20 + window until 60 + window) {
                period()
                come(slot)
            }
            repeat(8) { period() }
            val lost = (window - 6).coerceAtLeast(0) // Seven fit in, but one more comes before playback begins again.
            assertEquals((1..20) + (21 + lost..60 + window), heard, "window $window")
        }
    }

    /**
     * One call in virtual time: the module sends [frames] every 20 ms each of its clock, which is slower than ours by
     * [ppm]; the recipient's side reads every 20 ms of ours from [phase] on, late by up to [readerJitter]. [stalls] moves
     * an arrival.
     */
    private class Call(
        private val ppm: Int, private val jitter: Double, private val phase: Double, private val frames: Int = 1,
        private val readerJitter: Double = 0.0, private val stalls: (Double) -> Double = { it },
    ) {
        private val counters = BridgeAudioCounters()
        private val pipe = SipPcm(counters).apply { open() }
        private val random = Random(1)
        var sounding = 0.0
        var lastMinute = 0.0
        val surplus get() = counters.summary(0).substringAfter("лишних ").substringBefore(",").toInt()
        /** For each second: how long after its making a frame plays, in ms, and how many have played. */
        private val delays = mutableMapOf<Int, Pair<Double, Int>>()
        val realigned get() = counters.summary(0).substringAfter("подстроек ").substringBefore(".").toInt()

        fun run(minutes: Int): Call {
            val record = ByteBuffer.allocate(frames * SipPcm.FRAME_BYTES)
            val target = ByteArray(SipPcm.FRAME_BYTES)
            val periods = minutes * 60 * 50
            var slot = 0
            var arrival = arrival(slot, 0.0)
            var sound = 0
            var soundAtTheEnd = 0
            repeat(periods) { period ->
                val now = phase + period * 20.0 + readerJitter * random.nextDouble()
                while (arrival <= now) {
                    repeat(frames) { record.putInt(it * SipPcm.FRAME_BYTES, slot + it + 1) }
                    pipe.offerFromModule(slot.toLong(), record.array())
                    slot += frames
                    arrival = arrival(slot, arrival)
                }
                pipe.readForSip(target)
                val number = ByteBuffer.wrap(target).int
                if (number > 0) {
                    sound++
                    val (sum, count) = delays[period / 50] ?: (0.0 to 0)
                    delays[period / 50] = sum + now - number * 20.0 * (1 + ppm * 1e-6) to count + 1
                    if (period >= periods - 3_000) soundAtTheEnd++
                }
            }
            sounding = sound / periods.toDouble()
            lastMinute = soundAtTheEnd / 3_000.0
            return this
        }

        /** Mean delay of what plays from one second until another. */
        fun delay(from: Int, until: Int): Double =
            delays.filterKeys { it in from until until }.values.let { all -> all.sumOf { it.first } / all.sumOf { it.second } }

        private fun arrival(slot: Int, previous: Double): Double =
            maxOf(previous, stalls((slot + frames) * 20.0 * (1 + ppm * 1e-6) + 30 + jitter * random.nextDouble()))

        override fun toString() = "sound ${100 * sounding}%, in the last minute ${100 * lastMinute}%. ${counters.summary(0)}"
    }

    private companion object {
        const val PERIODS = 3_000
    }
}
