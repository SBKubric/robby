package com.sbkubric.robby.applets.module

import com.sbkubric.robby.applets.sip.SipPcm
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The recipient's sound from the SIP stack to the module's writer: both queues on the way, in virtual time. */
class UplinkTest {
    /**
     * SIP gives a frame every 20 ms from [phase] on, late by [lateness]; the worker comes every 20 ms, late by
     * [workerLateness]. [slower]: ppm by which the SIP clock is slower than the worker's.
     */
    private class Uplink(
        private val phase: Double, private val frames: Int = 1, private val slower: Double = 0.0,
        private val lateness: (Random) -> Double = { 0.0 }, private val workerLateness: (Random) -> Int = { 0 },
        private val sourceStall: ClosedFloatingPointRange<Double>? = null, private val workerStall: LongRange? = null,
    ) {
        private val random = Random((phase * 100).toInt())
        private val pipe = SipPcm().apply { open() }
        private val audio = ModuleAudio(frames, window = 6).apply { start(1, 0, null) }
        /** Frames of the source that the module never gets, without the ones before the first that it does get. */
        var lost = 0
        /** Records sent after [from] and how old their first frame was when the writer took it. */
        private val ages = mutableListOf<Pair<Long, Double>>()

        fun run(seconds: Int): Uplink {
            var made = 0
            var arrival = arrival(0, 0.0)
            var expected: Int? = null
            var acked = 0L
            for (period in 0L until seconds * 50L) {
                val now = period * 20 + workerLateness(random)
                while (arrival <= now) {
                    pipe.offerFromSip(ByteArray(SipPcm.FRAME_BYTES).also { ByteBuffer.wrap(it).putInt(made + 1) })
                    made++
                    arrival = arrival(made, arrival)
                }
                if (workerStall != null && now in workerStall) continue
                audio.tick(now, pipe::pollForModule)
                val record = audio.next(now) as? ModuleAudio.Outgoing.Audio ?: continue
                audio.acknowledged(++acked, now)
                repeat(frames) {
                    val number = ByteBuffer.wrap(record.pcm).getInt(it * SipPcm.FRAME_BYTES) - 1
                    if (number < 0) return@repeat // Silence.
                    lost += number - (expected ?: number)
                    expected = number + 1
                    if (it == 0) ages += now to now - ideal(number)
                }
            }
            return this
        }

        private fun ideal(number: Int) = phase + number * 20.0 * (1 + slower * 1e-6)
        private fun arrival(number: Int, previous: Double): Double {
            val at = maxOf(previous, ideal(number) + lateness(random))
            return if (sourceStall != null && at in sourceStall) sourceStall.endInclusive else at
        }

        fun age(from: Long, until: Long): Double = ages.filter { it.first in from until until }.map { it.second }.average()
    }

    @Test
    fun `an hour of an even stream loses nothing, whatever the phase of the two clocks`() {
        val jitters = mapOf<String, (Random) -> Double>(
            "none" to { 0.0 },
            "0..5 ms" to { it.nextDouble() * 5 },
            // The queue is one frame deep for seconds on end, and yet that frame is needed now and then.
            "5 ms in one frame of 200" to { if (it.nextInt(200) == 0) 5.0 else 0.0 },
            "5 ms early in one frame of 200" to { if (it.nextInt(200) == 0) 0.0 else 5.0 },
        )
        for ((name, jitter) in jitters) for (phase in 0 until 20) {
            val uplink = Uplink(phase + 0.5, lateness = jitter).run(3_600)
            assertEquals(0, uplink.lost, "jitter $name, phase $phase")
        }
        for (frames in 1..2) for (phase in 0 until 20) {
            val uplink = Uplink(phase + 0.5, frames, lateness = { it.nextDouble() * 5 }, workerLateness = { it.nextInt(6) }).run(3_600)
            assertEquals(0, uplink.lost, "both sides late by 0..5 ms, phase $phase, frames $frames")
        }
    }

    @Test
    fun `clocks that differ cost no more frames than they have to`() {
        for (ppm in listOf(-40.0, 40.0)) for (phase in 0 until 20 step 4) {
            // 40 ppm make 144 ms in an hour: seven or eight frames too many, or as many periods without one.
            val uplink = Uplink(phase + 0.5, slower = ppm, lateness = { it.nextDouble() * 5 }).run(3_600)
            assertTrue(uplink.lost <= if (ppm < 0) 9 else 0, "$ppm ppm, phase $phase: ${uplink.lost}")
            val delay = uplink.age(1_800_000, 3_600_000)
            assertTrue(delay < 42, "$ppm ppm, phase $phase: $delay ms")
        }
    }

    @Test
    fun `a stall in the first second of a call is over as soon as any other`() {
        for (frames in 1..2) for (phase in 0 until 20) for (jitter in listOf(0.0, 5.0)) for (at in listOf(0L, 100L, 300L, 500L, 900L, 1_100L)) {
            fun uplink(worker: LongRange?, source: ClosedFloatingPointRange<Double>?) = Uplink(
                phase + 0.5, frames, lateness = { it.nextDouble() * jitter }, workerStall = worker, sourceStall = source,
            ).run(30)
            val calm = uplink(null, null).age(at + 2_100, 30_000)
            for (stalled in listOf(uplink(at + 1..at + 100, null), uplink(null, at + 1.0..at + 100.0))) {
                val after = stalled.age(at + 2_100, 30_000)
                assertTrue(abs(after - calm) <= 2, "frames $frames, phase $phase, jitter $jitter, stall at $at: $after ms, undisturbed $calm")
            }
        }
    }

    @Test
    fun `two seconds after a stall of 100 ms the delay is what it was`() {
        for (frames in 1..2) for (phase in 0 until 20) for (jitter in listOf(0.0, 5.0)) for (worker in listOf(true, false)) {
            val at = 60_000L + phase * 47 // Anywhere in the second that the queue is judging.
            val uplink = Uplink(
                phase + 0.5, frames, lateness = { it.nextDouble() * jitter },
                workerStall = if (worker) at + 1..at + 100 else null,
                sourceStall = if (worker) null else at + 1.0..at + 100.0,
            ).run(80)
            val before = uplink.age(50_000, at)
            val after = uplink.age(at + 2_100, 80_000)
            val label = "frames $frames, phase $phase, jitter $jitter, ${if (worker) "worker" else "source"}: $before then $after ms"
            assertTrue(abs(after - before) <= 2, label)
        }
    }
}
