package com.sbkubric.robby.core.module

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class G711Test {
    @Test
    fun `control values of the contract`() {
        val encoded = mapOf(
            0 to 0xff, 8 to 0xfe, 100 to 0xf2, 1_000 to 0xce, -1_000 to 0x4e, 10_000 to 0x9c, -10_000 to 0x1c,
            32_767 to 0x80, -32_768 to 0x00,
        )
        for ((sample, code) in encoded) assertEquals(code, encode(sample), "$sample")
        assertEquals(988, decode(0xce))
        assertEquals(0, decode(0xff))
    }

    @Test
    fun `every code survives the round trip except the second zero`() {
        for (code in 0..255) assertEquals(if (code == 0x7f) 0xff else code, encode(decode(code)), "code $code")
    }

    @Test
    fun `every sample keeps its sign and stays within its quantisation step`() {
        for (sample in -32_768..32_767) {
            val restored = decode(encode(sample))
            assertTrue(restored == 0 || (restored > 0) == (sample > 0), "$sample became $restored")
            // Steps grow from 8 to 1024 with the magnitude; the top is clipped at 32 635.
            assertTrue(abs(restored - sample) <= maxOf(4, abs(sample) / 16) + 4, "$sample became $restored")
        }
    }

    @Test
    fun `frames are little-endian PCM16 and twice as long as their codes`() {
        val codes = ByteArray(160) { it.toByte() }
        val pcm = G711.decode(codes)
        assertEquals(320, pcm.size)
        assertEquals(decode(1), ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort(2).toInt())
        assertContentEquals(ByteArray(160) { if (it == 0x7f) -1 else it.toByte() }, G711.encode(pcm))
        assertContentEquals(ByteArray(160) { -1 }, G711.encode(ByteArray(320)))
        assertFailsWith<IllegalArgumentException> { G711.encode(ByteArray(319)) }
    }

    private fun encode(sample: Int): Int =
        G711.encode(byteArrayOf(sample.toByte(), (sample shr 8).toByte())).single().toInt() and 0xff

    private fun decode(code: Int): Int =
        ByteBuffer.wrap(G711.decode(byteArrayOf(code.toByte()))).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
}
