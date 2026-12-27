package com.sbkubric.robby.applets.module

import com.sbkubric.robby.applets.module.ModuleAudio.Outgoing
import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sender rules of audio-over-rfcomm.md, 3.4, in virtual time. */
class ModuleAudioTest {
    private var frame = 0
    private val counters = BridgeAudioCounters()

    /** Each frame of the recipient carries its number. */
    private val pull = { ByteArray(320) { frame.toByte() }.also { frame++ } }

    private fun ModuleAudio.step(now: Long): Outgoing? {
        tick(now, pull)
        return next(now)
    }

    private fun started(frames: Int, window: Int = 6) = ModuleAudio(frames, window).apply { start(7, now = 0, counters) }

    @Test
    fun `one frame per record keeps six of them in flight`() {
        val audio = started(frames = 1)
        val sent = (0L until 10L).mapNotNull { audio.step(it * 20) as? Outgoing.Audio }
        assertEquals((0L..5L).toList(), sent.map { it.slot })
        assertTrue(sent.all { it.sid == 7L && it.pcm.size == 320 })
        assertEquals("пропущено 4, в пути до 6", counters.module())
        // The slot has moved over the four frames given up; their sound is not sent later.
        assertTrue(audio.acknowledged(6, 200))
        val next = assertIs<Outgoing.Audio>(audio.step(200))
        assertEquals(10L, next.slot)
        assertContentEquals(ByteArray(320) { 10 }, next.pcm)
        assertNull(audio.next(200), "Nothing may follow in the same 20 ms")
    }

    @Test
    fun `two frames per record keep three records in flight`() {
        val audio = started(frames = 2)
        val sent = (0L until 12L).mapNotNull { audio.step(it * 20) as? Outgoing.Audio }
        assertEquals(listOf(0L, 2L, 4L), sent.map { it.slot })
        assertTrue(sent.all { it.pcm.size == 640 })
        assertEquals(listOf(2, 3), listOf(sent[1].pcm[0].toInt(), sent[1].pcm[320].toInt()))
        assertEquals("пропущено 6, в пути до 6", counters.module())
        // One confirmed record makes room for exactly one more.
        assertTrue(audio.acknowledged(1, 240))
        val more = (12L until 16L).mapNotNull { audio.step(it * 20) as? Outgoing.Audio }
        assertEquals(listOf(12L), more.map { it.slot })
    }

    @Test
    fun `the window is as wide as the channel has been told`() {
        for (window in 6..12) for (frames in 1..2) {
            val audio = started(frames, window)
            var closedAt = -1L
            var sent = 0L
            for (now in 0L until 800L step 20) if (audio.step(now) is Outgoing.Audio) {
                sent++
                closedAt = now
            }
            assertEquals(window / frames.toLong(), sent, "window $window, frames $frames")
            assertFalse(audio.stalled(closedAt + 1_999))
            assertTrue(audio.stalled(closedAt + 2_000))
            assertTrue(audio.acknowledged(1, 800))
            assertEquals(1, (800L until 1_000L step 20).count { audio.step(it) is Outgoing.Audio })
        }
    }

    @Test
    fun `a busy writer leaves at most two frames waiting and they are not sent faster later`() {
        val audio = started(frames = 1)
        assertEquals(0L, (audio.step(0) as Outgoing.Audio).slot)
        for (now in 20L..100L step 20) audio.tick(now, pull) // The writer is busy: next() is not asked.
        val late = listOf(audio.next(105), audio.next(105), audio.step(120), audio.next(120), audio.step(140))
        assertEquals(listOf(4L, null, 5L, null, 6L), late.map { (it as Outgoing.Audio?)?.slot })
    }

    @Test
    fun `whatever holds the writer up, at most one frame stays waiting afterwards`() {
        for (frames in 1..2) {
            val random = Random(frames)
            repeat(200) {
                val audio = started(frames)
                var now = 0L
                var last: Outgoing.Audio? = null
                var confirmed = 0L
                repeat(8) {
                    // The writer is busy: next() is not asked, only the clock runs.
                    val busyUntil = now + random.nextLong(400)
                    while (now < busyUntil) audio.tick(now++, pull)
                    repeat(20 * frames * 4) {
                        (audio.step(now) as? Outgoing.Audio)?.let {
                            last = it
                            assertTrue(audio.acknowledged(++confirmed, now))
                            // The last frame of the record against the last one the source has given.
                            assertTrue(now / 20 - (it.slot + frames - 1) <= 1, "frames $frames, slot ${it.slot} at $now")
                        }
                        now++
                    }
                }
                assertTrue(now - (assertNotNull(last).slot + frames) * 20 <= 20 * (frames + 1))
            }
        }
    }

    @Test
    fun `a frame left waiting for a second is given up once and the delay is as before the stall`() {
        val audio = started(frames = 1)
        var sent = 0L
        fun step(now: Long): Long = assertIs<Outgoing.Audio>(audio.step(now)).also { assertTrue(audio.acknowledged(++sent, now)) }.slot
        assertEquals(0L, step(0))
        audio.tick(20, pull) // The writer was busy once.
        assertEquals((1L..49L).toList(), (40L..1_000L step 20).map(::step), "One frame behind the source")
        assertEquals((51L..200L).toList(), (1_020L..4_000L step 20).map(::step), "On time; `slot` has skipped one number")
        assertEquals(200L, sent, "`seq` has not")
    }

    @Test
    fun `a writer that stays busy costs one more frame a second and not the whole queue`() {
        val audio = started(frames = 1)
        for (now in 0L..1_500L step 20) audio.tick(now, pull)
        assertEquals(74L, assertIs<Outgoing.Audio>(audio.next(1_500)).slot, "Frames 74 and 75 are still waiting")
    }

    @Test
    fun `half of a record that waits for the other half is not a backlog`() {
        val audio = started(frames = 2)
        var sent = 0L
        val slots = (0L until 6_000L step 20).mapNotNull { now ->
            (audio.step(now) as? Outgoing.Audio)?.also { assertTrue(audio.acknowledged(++sent, now)) }?.slot
        }
        assertEquals((0L until 300L step 2).toList(), slots)
    }

    @Test
    fun `slots follow the clock over a pause of the worker`() {
        val audio = started(frames = 1)
        audio.step(0)
        val after = assertIs<Outgoing.Audio>(audio.step(1_000))
        assertEquals(49L, after.slot)
        assertEquals(50L, (audio.step(1_020) as Outgoing.Audio).slot)
        assertEquals(51L, (audio.step(1_046) as Outgoing.Audio).slot, "A late step does not shift the schedule")
        assertEquals(52L, (audio.step(1_060) as Outgoing.Audio).slot)
    }

    @Test
    fun `a new call starts from slot zero with an empty queue and the same window`() {
        val audio = started(frames = 1)
        repeat(4) { audio.step(it * 20L) }
        audio.tick(80, pull)
        audio.stop()
        assertNull(audio.step(100))
        audio.start(8, now = 200, counters)
        val first = assertIs<Outgoing.Audio>(audio.step(200))
        assertEquals(listOf(8L, 0L), listOf(first.sid, first.slot))
        assertIs<Outgoing.Audio>(audio.step(220))
        assertNull(audio.step(240), "Four unconfirmed records of the previous call still count")
    }

    @Test
    fun `a missing frame of the recipient is silence`() {
        val audio = started(frames = 1)
        audio.tick(0) { null }
        assertContentEquals(ByteArray(320), assertIs<Outgoing.Audio>(audio.next(0)).pcm)
    }

    @Test
    fun `the confirmation travels with audio or alone after 100 ms, even without a call`() {
        val idle = ModuleAudio(frames = 1, window = 6)
        assertNull(idle.next(0))
        idle.received(sequence = 0, now = 10)
        idle.received(sequence = 1, now = 60)
        assertEquals(110L, idle.wakeAt(writerFree = true))
        assertNull(idle.next(109))
        assertEquals(2L, assertIs<Outgoing.Ack>(idle.next(110)).ack)
        assertNull(idle.next(500), "Nothing new to confirm")

        val audio = started(frames = 1)
        audio.received(sequence = 0, now = 5)
        assertEquals(1L, assertIs<Outgoing.Audio>(audio.step(5)).ack)
        assertNull(audio.next(150))
    }

    @Test
    fun `a confirmation may neither go back nor run ahead`() {
        val audio = started(frames = 1)
        repeat(3) { audio.step(it * 20L) }
        assertFalse(audio.acknowledged(4, 60), "Only three records were sent")
        assertTrue(audio.acknowledged(3, 60))
        assertTrue(audio.acknowledged(3, 70))
        assertFalse(audio.acknowledged(2, 80))
    }

    @Test
    fun `a window closed for two seconds in a row is a stall`() {
        val audio = started(frames = 1)
        for (now in 0L..2_080L step 20) audio.step(now) // The sixth record left at 100 ms.
        assertFalse(audio.stalled(2_099))
        assertTrue(audio.stalled(2_100))
        assertTrue(audio.acknowledged(1, 2_099))
        assertFalse(audio.stalled(2_100), "One confirmation opens it")
        audio.step(2_100)
        assertFalse(audio.stalled(4_099))
        assertTrue(audio.stalled(4_100))
        // The rule does not depend on a call being active.
        audio.stop()
        assertTrue(audio.stalled(4_100))
    }

    @Test
    fun `windows closed on both sides always reopen`() {
        for (window in listOf(6, 9, 12)) for (frames in 1..2) for (blockedFor in listOf(window * 20L + 30, 700L, 1_900L)) {
            val phone = started(frames, window)
            val module = ModuleSide(frames, window)
            val toPhone = ArrayDeque<Pair<Long, LongArray>>() // Arrival, then seq (or -1) and ack.
            val toModule = ArrayDeque<Pair<Long, LongArray>>()
            var phoneSent = 0L
            var closedTogether = false
            for (now in 0L..4_000L) {
                // Everything sent during the pause arrives at its end.
                fun arrival() = if (now in 500 until 500 + blockedFor) 500 + blockedFor else now + 10
                while (toPhone.isNotEmpty() && toPhone.first().first <= now) {
                    val (seq, ack) = toPhone.removeFirst().second
                    if (seq >= 0) phone.received(seq, now)
                    assertTrue(phone.acknowledged(ack, now))
                }
                while (toModule.isNotEmpty() && toModule.first().first <= now) toModule.removeFirst().second.let { module.take(it[0], it[1], now) }
                when (val out = phone.step(now)) {
                    is Outgoing.Audio -> toModule += arrival() to longArrayOf(phoneSent++, out.ack)
                    is Outgoing.Ack -> toModule += arrival() to longArrayOf(-1, out.ack)
                    null -> Unit
                }
                module.step(now)?.let { toPhone += arrival() to it }
                if (now in 500 until 500 + blockedFor && !phone.open && !module.open) closedTogether = true
                assertFalse(phone.stalled(now), "stalled at $now, frames $frames, pause $blockedFor")
            }
            assertTrue(closedTogether, "The pause must close both windows")
            val slots = 4_000L / (20 * frames)
            val lost = (blockedFor + 150) / (20 * frames)
            assertTrue(phoneSent >= slots - lost, "phone sent $phoneSent of $slots, pause $blockedFor")
            assertTrue(module.sent >= slots - lost, "module sent ${module.sent} of $slots, pause $blockedFor")
        }
    }

    /** The module's half of 3.4, written from the document. */
    private class ModuleSide(private val frames: Int, private val window: Int) {
        var sent = 0L
        private var peerAck = 0L
        private var heard = 0L
        private var told = 0L
        private var untoldSince = -1L
        val open get() = (sent - peerAck) * frames + frames <= window

        fun take(seq: Long, ack: Long, now: Long) {
            assertTrue(ack in peerAck..sent, "ack $ack, sent $sent")
            peerAck = ack
            if (seq < 0) return
            assertEquals(heard, seq)
            heard++
            if (untoldSince < 0) untoldSince = now
        }

        fun step(now: Long): LongArray? {
            val seq = when {
                now % (20 * frames) == 0L && open -> sent++
                untoldSince >= 0 && now - untoldSince >= 100 -> -1L
                else -> return null
            }
            told = heard
            untoldSince = -1
            return longArrayOf(seq, told)
        }
    }

    private fun BridgeAudioCounters.module() = summary(0).substringAfter("Robby→модуль 0/0, ").substringBefore(". SIP")
}
