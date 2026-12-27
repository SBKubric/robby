package com.sbkubric.robby.core.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class ModuleChannelTest {
    @Test
    fun `SETUP matches the shared vector`() {
        assertEquals(
            "a5010026524259320200000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
            sent(ModuleChannel.setup(ByteArray(32) { it.toByte() }, window = 6)),
        )
        assertFailsWith<IllegalArgumentException> { ModuleChannel.setup(ByteArray(31), window = 6) }
    }

    @Test
    fun `the flags of SETUP are the window, and none for the one that every module knows`() {
        fun flags(window: Int) = ModuleChannel.setup(ByteArray(32), window).body[5].toInt()
        assertEquals(listOf(0) + (7..12), (6..12).map(::flags))
        for (window in listOf(-1, 0, 5, 13, 16, 256 + 9)) {
            assertFailsWith<IllegalArgumentException>("$window") { ModuleChannel.setup(ByteArray(32), window) }
        }
    }

    @Test
    fun `AUDIO_ACK carries an unsigned number both ways`() {
        assertEquals("a5810004fffffffe", sent(ModuleChannel.audioAck(0xffff_fffeL)))
        assertEquals(0xffff_fffeL, ModuleChannel.audioAck(received("a5810004fffffffe")))
    }

    @Test
    fun `the module may send only LINE, AUDIO and AUDIO_ACK of the right length`() {
        for (header in listOf("a5010026", "a5020000", "a5021001", "a58000c7", "a5800028", "a5800208", "a5810003", "a5810005", "a573")) {
            assertFailsWith<ModuleWireException>(header) { received(header) }
        }
        for ((header, size) in listOf("a5020001" to 1, "a5021000" to 4096, "a58000c8" to 200, "a5800168" to 360)) {
            assertEquals(size, received(header + "00".repeat(size)).body.size)
        }
    }

    @Test
    fun `a LINE holds exactly one LF and it is the last byte`() {
        assertEquals("a5020003" + "7b7d0a", sent(ModuleChannel.line("{}\n".toByteArray())))
        for (bad in listOf("{}", "\n{}", "{}\n\n", "{\n}\n")) {
            assertFailsWith<ModuleWireException>(bad) { ModuleChannel.checkLine(bad.toByteArray()) }
        }
    }

    private fun sent(record: ModuleRecord) =
        ByteArrayOutputStream().also { ModuleChannel.TO_MODULE.write(it, record) }.toByteArray().toHexString()

    private fun received(hex: String) = assertNotNull(ModuleChannel.FROM_MODULE.read(ByteArrayInputStream(hex.hexToByteArray())))
}
