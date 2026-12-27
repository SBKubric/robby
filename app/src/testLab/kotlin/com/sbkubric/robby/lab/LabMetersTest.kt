package com.sbkubric.robby.lab

import kotlin.test.Test
import kotlin.test.assertEquals

class LabMetersTest {
    @Test
    fun `percentiles are nearest rank on a 5 ms grid`() {
        val histogram = LabHistogram()
        for (value in 1L..100L) histogram.add(value)
        assertEquals(listOf(50, 95, 100, 100), listOf(histogram.percentile(50), histogram.percentile(95), histogram.percentile(99), histogram.max))
        assertEquals(100, histogram.count)
    }

    @Test
    fun `a value on a threshold stays on it and one above does not`() {
        for (threshold in listOf(80, 120, 150, 250)) {
            assertEquals(threshold, LabHistogram().apply { repeat(100) { add(threshold.toLong()) } }.percentile(95))
            assertEquals(threshold + 5, LabHistogram().apply {
                repeat(99) { add(threshold + 1L) }
                add(threshold + 100L)
            }.percentile(95))
        }
    }

    @Test
    fun `everything above one second is in the last cell and reported by its maximum`() {
        val histogram = LabHistogram()
        histogram.add(10)
        histogram.add(1_700)
        histogram.add(4_000)
        assertEquals(10, histogram.percentile(1))
        assertEquals(4_000, histogram.percentile(50))
        assertEquals(4_000, histogram.max)
    }

    @Test
    fun `an empty histogram and a negative value read as zero`() {
        val histogram = LabHistogram()
        assertEquals(listOf(0, 0), listOf(histogram.percentile(99), histogram.max))
        histogram.add(-3)
        assertEquals(listOf(0, 0, 1), listOf(histogram.percentile(99), histogram.max, histogram.count))
    }

    @Test
    fun `queue delay is the excess over the smallest difference of the last 30 seconds`() {
        val delay = LabQueueDelay()
        assertEquals(0, delay.add(receivedAt = 10_000, sentAt = 500))
        assertEquals(30, delay.add(receivedAt = 10_050, sentAt = 520))
        assertEquals(0, delay.add(receivedAt = 10_055, sentAt = 560)) // A new minimum, five below the first.
        assertEquals(5, delay.add(receivedAt = 40_054, sentAt = 30_554)) // Still within 30 s of the minimum.
        // The minimum of 9 495 has expired; the smallest left is 9 500.
        assertEquals(0, delay.add(receivedAt = 40_100, sentAt = 30_600))
        assertEquals(12, delay.add(receivedAt = 40_120, sentAt = 30_608))
    }

    @Test
    fun `queue delay survives the wrap of the sender's 32-bit clock`() {
        val delay = LabQueueDelay()
        assertEquals(0, delay.add(receivedAt = 1_000, sentAt = 0xffff_fff0))
        assertEquals(4, delay.add(receivedAt = 1_036, sentAt = 0x10))
    }
}
