package com.sbkubric.robby.lab

import com.sbkubric.robby.applets.module.ModuleTuning
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LabTuningTest {
    private class Memory(vararg values: Pair<String, Int>) : LabTuning.Store {
        val values = mutableMapOf(*values)
        override fun read(name: String) = values[name]
        override fun write(name: String, value: Int) { values[name] = value }
    }

    private fun pcm(vararg samples: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach { putShort(it.toShort()) } }.array()

    private fun samples(pcm: ByteArray): List<Int> =
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).let { from -> List(pcm.size / 2) { from.short.toInt() } }

    @Test
    fun `nothing chosen means the values of the ordinary build`() {
        val tuning = LabTuning(Memory())
        assertEquals(9, tuning.window)
        assertEquals(9, ModuleTuning.Standard.window)
        assertEquals(0, tuning.boost)
        val sound = pcm(1, -1, 32_767, -32_768)
        assertSame(sound, tuning.toGsm(sound))
        assertSame(sound, ModuleTuning.Standard.toGsm(sound))
    }

    @Test
    fun `a choice works at once and outlives the process`() {
        val memory = Memory()
        val tuning = LabTuning(memory)
        for (window in 6..12) {
            tuning.setWindow(window)
            assertEquals(window, tuning.window)
            assertEquals(window, LabTuning(memory).window)
        }
        for (boost in listOf(3, 6, 9, 12, 0)) {
            tuning.setBoost(boost)
            assertEquals(listOf(boost, boost), listOf(tuning.boost, LabTuning(memory).boost))
        }
        assertEquals(12, LabTuning(memory).window)
    }

    @Test
    fun `the window is offered and accepted from 6 to 12 only`() {
        assertEquals(6..12, LabTuning.WINDOWS)
        for ((window, used) in listOf(5 to 9, 6 to 6, 12 to 12, 13 to 9)) {
            assertEquals(used, LabTuning(Memory("window" to window)).window, "$window kept by another version")
            val memory = Memory()
            assertEquals(used, LabTuning(memory).apply { setWindow(window) }.window, "$window chosen")
            assertEquals(used, LabTuning(memory).window)
        }
    }

    @Test
    fun `a value that a module would refuse is never used`() {
        val memory = Memory()
        LabTuning(memory).apply {
            setWindow(12)
            setBoost(6)
        }
        for (name in memory.values.keys.toList()) for (bad in listOf(-1, 5, 13, 256)) {
            val broken = LabTuning(Memory(*memory.values.toList().toTypedArray()).also { it.values[name] = bad })
            assertTrue(broken.window == 9 || broken.boost == 0)
            assertTrue(broken.window in 6..12 && broken.boost in listOf(0, 3, 6, 9, 12), "$name = $bad")
        }
    }

    @Test
    fun `the boost is exact, symmetric and stops at the ends of the scale`() {
        val tuning = LabTuning(Memory())
        for (boost in listOf(3, 6, 9, 12)) {
            tuning.setBoost(boost)
            val factor = 10.0.pow(boost / 20.0)
            for (sample in -32_767..32_767 step 7) {
                val (louder, opposite) = samples(tuning.toGsm(pcm(sample, -sample)))
                val exact = (sample * factor).coerceIn(-32_768.0, 32_767.0)
                assertTrue(abs(louder - exact) <= 0.5, "$sample at $boost dB: $louder")
                assertTrue(abs(louder + opposite) <= 1, "$sample at $boost dB: $louder and $opposite")
            }
            assertEquals(listOf(32_767, -32_768, 0), samples(tuning.toGsm(pcm(32_767, -32_768, 0))))
        }
    }

    @Test
    fun `the source is left as it was`() {
        val tuning = LabTuning(Memory()).apply { setBoost(12) }
        val sound = pcm(1_000, -1_000)
        assertEquals(listOf(3_981, -3_981), samples(tuning.toGsm(sound)))
        assertContentEquals(pcm(1_000, -1_000), sound)
    }
}
