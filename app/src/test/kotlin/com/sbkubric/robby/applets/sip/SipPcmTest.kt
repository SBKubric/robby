package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class SipPcmTest {
    @Test fun anUnderrunProducesExactlyOneSilentFrame() {
        val pipe = SipPcm().apply { open() }
        val result = ByteArray(SipPcm.FRAME_BYTES) { 0x7f }
        pipe.readForSip(result)
        assertArrayEquals(ByteArray(320), result)
        assertNull(pipe.pollForModule())
    }

    @Test fun framesAreCopiedInEachDirectionWithoutMixing() {
        val pipe = SipPcm().apply { open() }
        val source = ByteArray(320) { it.toByte() }
        val expected = source.copyOf()
        assertFalse(pipe.offerFromModule(0, ByteArray(319)))
        assertFalse(pipe.offerFromSip(ByteArray(321)))
        assertTrue(pipe.offerFromModule(0, source))
        source.fill(7)
        assertTrue(pipe.offerFromSip(source))
        val result = ByteArray(320)
        repeat(2) { pipe.readForSip(result) }
        assertArrayEquals(expected, result)
        assertArrayEquals(ByteArray(320) { 7 }, pipe.pollForModule())
    }

    @Test fun renegotiationMutesAndDropsBufferedFramesBeforeResuming() {
        val pipe = SipPcm().apply { open() }
        val frame = ByteArray(SipPcm.FRAME_BYTES) { 42 }
        assertTrue(pipe.offerFromSip(frame))
        assertTrue(pipe.offerFromModule(0, frame))
        pipe.pause()
        assertFalse(pipe.offerFromSip(frame))
        assertFalse(pipe.offerFromModule(1, frame))
        pipe.open()
        assertNull(pipe.pollForModule())
        val result = frame.copyOf()
        repeat(3) {
            pipe.readForSip(result)
            assertArrayEquals(ByteArray(SipPcm.FRAME_BYTES), result)
        }
        assertTrue(pipe.offerFromSip(frame))
        assertArrayEquals(frame, pipe.pollForModule())
    }

    @Test fun oldestFramesAreDroppedAndClosedPipeCannotBeReused() {
        val pipe = SipPcm().apply { open() }
        assertNull(pipe.pollForModule()) // From now on someone listens.
        repeat(5) { id -> assertTrue(pipe.offerFromSip(ByteArray(320) { id.toByte() })) }
        assertEquals(2, pipe.pollForModule()?.first()?.toInt())
        assertEquals(3, pipe.pollForModule()?.first()?.toInt())
        pipe.close()
        pipe.open()
        assertNull(pipe.pollForModule())
        assertFalse(pipe.offerFromSip(ByteArray(320)))
    }

    private val pipe = SipPcm().apply { open() }
    private var made = 0
    private fun offer() = pipe.offerFromSip(ByteArray(320) { made.toByte() }).also { made++ }
    /** A frame comes and one is taken: how many newer ones stay behind it. */
    private fun depth(): Int { offer(); return (made - 1 - pipe.pollForModule()!!.first()) and 0xff }
    private fun depths(periods: Int) = List(periods) { depth() }

    @Test fun aBacklogForTheModuleIsGivenUpInASecond() {
        assertEquals(List(60) { 0 }, depths(60))
        repeat(2) { offer() } // The worker was held up, and from now on it takes a frame for a frame.
        assertEquals(List(50) { 2 } + List(150) { 0 }, depths(200))
        // A backlog that empties by itself in between is not touched.
        repeat(3) {
            offer()
            assertEquals(List(30) { 1 }, depths(30))
            assertNotNull(pipe.pollForModule())
            assertEquals(List(69) { 0 }, depths(69))
        }
    }

    @Test fun aFrameThatThePhaseOfTheClocksNeedsIsNotABacklog() {
        depths(60)
        assertNull(pipe.pollForModule()) // The next frame is a little late: one frame in reserve helps from now on.
        offer()
        assertEquals(List(500) { 1 }, depths(500))
        // It is still no more than one.
        offer()
        assertEquals(List(50) { 2 }, depths(50))
        assertEquals(List(500) { 1 }, depths(500))
    }

    @Test fun aBacklogOfTheVeryFirstSecondIsNotTheUsualDepth() {
        // After so many frames: right away, in the middle of the first second and at its end.
        for (calm in listOf(1, 20, 30, 49, 50)) for (extra in 1..2) {
            pipe.pause()
            pipe.open()
            assertEquals(List(calm) { 0 }, depths(calm))
            repeat(extra) { offer() }
            assertEquals("after $calm frames", List(50) { extra } + List(150) { 0 }, depths(200))
        }
    }

    @Test fun aReadThatWasTooEarlyForTheFirstFrameSaysNothingAboutThePhase() {
        assertNull(pipe.pollForModule())
        depths(1)
        offer()
        assertEquals(List(50) { 1 } + List(50) { 0 }, depths(100))
    }

    @Test fun aBacklogRightAfterALateFrameIsNotTakenForTheReserve() {
        // Frames come in twos, so every other read leaves one behind.
        fun flicker(periods: Int): List<Int> = List(periods) { period ->
            if (period % 2 == 0) repeat(2) { offer() }
            (made - 1 - pipe.pollForModule()!!.first()) and 0xff
        }
        depths(60)
        assertNull(pipe.pollForModule())
        assertEquals(List(5) { listOf(1, 0) }.flatten(), flicker(10))
        offer() // A stall in the second that should have told how much is usual.
        assertEquals(List(25) { listOf(2, 1) }.flatten() + List(100) { listOf(1, 0) }.flatten(), flicker(250))
    }

    @Test fun nothingIsGivenUpThatHasNotStayedForTheWholeSecond() {
        depths(60)
        repeat(2) { offer() }
        assertEquals(List(45) { 2 }, depths(45))
        assertNotNull(pipe.pollForModule()) // The source has left one frame out, so only one is left of the two.
        assertEquals(List(4) { 1 }, depths(4))
        assertEquals(List(100) { 0 }, depths(100))
    }

    @Test fun aSecondStallRightAfterTheFirstOneIsRecognisedAsWell() {
        assertEquals(List(10) { 0 }, depths(10))
        repeat(2) { offer() }
        assertEquals(List(50) { 2 } + List(40) { 0 }, depths(90))
        offer()
        assertEquals(List(50) { 1 } + List(50) { 0 }, depths(100))
    }

    @Test fun aReserveThatIsKnownToBeNeededSurvivesReadsThatComeInPairs() {
        depths(60)
        assertNull(pipe.pollForModule())
        offer()
        depths(30)
        assertNotNull(pipe.pollForModule()) // The reserve is used...
        offer()
        depths(500) // ...and is there again. By now it is usual.
        repeat(100) {
            offer()
            assertEquals(2, depth()) // The worker was late,
            assertNotNull(pipe.pollForModule()) // so it comes twice.
            assertEquals(List(3) { 1 }, depths(3))
        }
    }

    @Test fun aSourceThatWasSilentForLongerIsNotAMatterOfPhase() {
        depths(50)
        repeat(3) { assertNull(pipe.pollForModule()) }
        repeat(2) { offer() } // All of it comes at once.
        assertEquals(List(50) { 2 } + List(50) { 0 }, depths(100))
    }

    @Test fun whatHasPiledUpBeforeAnyoneListenedIsNotADelay() {
        repeat(3) { offer() }
        assertEquals(List(100) { 0 }, depths(100))
    }

    @Test fun noFrameOfTheModuleIsLostWhenBothSidesCallAtTheSameTime() {
        val pairs = 100_000
        val offered = AtomicInteger()
        val played = AtomicInteger()
        val refused = AtomicInteger()
        val worker = thread {
            val pair = ByteBuffer.allocate(2 * SipPcm.FRAME_BYTES)
            for (slot in 0 until 2 * pairs step 2) {
                while (offered.get() - played.get() > 1) Thread.onSpinWait()
                pair.putInt(0, slot + 1).putInt(SipPcm.FRAME_BYTES, slot + 2)
                if (!pipe.offerFromModule(slot.toLong(), pair.array())) refused.incrementAndGet()
                offered.addAndGet(2)
            }
        }
        val target = ByteArray(SipPcm.FRAME_BYTES)
        var wrong = 0
        while (offered.get() == 0) Thread.onSpinWait()
        pipe.readForSip(target) // The initial wait.
        for (slot in 0 until 2 * pairs) {
            while (offered.get() == played.get()) Thread.onSpinWait()
            pipe.readForSip(target)
            if (ByteBuffer.wrap(target).int != slot + 1) wrong++
            played.incrementAndGet()
        }
        worker.join()
        assertEquals("refused, wrong", listOf(0, 0), listOf(refused.get(), wrong))
    }

    @Test fun noFrameOfTheRecipientIsLostWhenBothSidesCallAtTheSameTime() {
        val frames = 200_000
        val offered = AtomicInteger()
        val taken = AtomicInteger()
        assertNull(pipe.pollForModule())
        val sip = thread {
            val frame = ByteBuffer.allocate(SipPcm.FRAME_BYTES)
            for (number in 0 until frames) {
                // Empty now and then, so that nothing counts as a backlog.
                while (offered.get() - taken.get() > if (number % 20 == 0) 0 else 1) Thread.onSpinWait()
                frame.putInt(0, number)
                pipe.offerFromSip(frame.array())
                offered.incrementAndGet()
            }
        }
        var wrong = 0
        for (number in 0 until frames) {
            while (offered.get() == taken.get()) Thread.onSpinWait()
            if (pipe.pollForModule()?.let { ByteBuffer.wrap(it).int } != number) wrong++
            taken.incrementAndGet()
        }
        sip.join()
        assertEquals(0, wrong)
    }

    @Test fun aPairIsNeverHeardInHalves() {
        // A read between the two halves would find the first frame alone and start the count of the initial wait there.
        assertFalse(pipe.offerFromModule(0, ByteArray(0)))
        assertFalse(pipe.offerFromModule(0, ByteArray(330)))
        assertTrue(pipe.offerFromModule(4, ByteArray(640) { if (it < 320) 4 else 5 }))
        val target = ByteArray(320)
        assertEquals(listOf(0, 4, 5, 0), List(4) { pipe.readForSip(target); target.last().toInt() })
    }

    @Test fun framesCrossingTheSipBorderAreCountedOnlyWhileThePipeIsOpen() {
        val counters = BridgeAudioCounters()
        val pipe = SipPcm(counters)
        val sound = ByteArray(320) { 42 }
        val target = ByteArray(320)
        pipe.offerFromSip(sound)
        pipe.readForSip(target)
        pipe.open()
        repeat(5) { pipe.offerFromSip(sound) } // The module took none: still received from SIP.
        pipe.offerFromSip(ByteArray(320))
        pipe.offerFromSip(ByteArray(319))
        pipe.offerFromModule(0, sound)
        repeat(3) { pipe.readForSip(target) } // The initial wait, one frame of sound, an underrun.
        pipe.close()
        pipe.offerFromSip(sound)
        pipe.readForSip(target)
        val summary = counters.summary(0)
        assertTrue(summary, summary.contains("SIP→Robby 6/5. Robby→SIP 3/1."))
        assertTrue(summary, summary.contains("Модуль→Robby 0/0, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. Robby→модуль 0/0, пропущено 0, в пути до 0."))
    }
}
