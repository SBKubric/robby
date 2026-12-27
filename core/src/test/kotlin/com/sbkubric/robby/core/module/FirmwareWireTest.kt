package com.sbkubric.robby.core.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** The shared vectors of the firmware update contract, over the session of the open vectors in module-protocol.md. */
class FirmwareWireTest {
    private val image = FirmwareIdentity(assertNotNull(FirmwareVersion.parse("0.2.0-rc1")), 3, SHA)

    @Test
    fun `the phone's records match the shared vectors`() = withPair { phone, module ->
        val vectors = listOf(
            Triple(ModuleControlType.FW_QUERY, "", "gd9CpGEUJ3NVIx70y6zfuQ=="),
            Triple(ModuleControlType.FW_BEGIN, ID + "00000003" + SHA + "09" + VERSION, "O3seEfk/47HQX5T5C5RuGEUzyevR+hqLQERP9yH+8YHRBdUyIXD5u9BUr9w8UbEsu9fDRZGm4KgYUueq9Diuna+B"),
            Triple(ModuleControlType.FW_DATA, ID + "00000000" + "616263", "+DsU1h9zEWoXRXJweLkTJ01w4ugviqMOcuVh"),
            Triple(ModuleControlType.FW_END, ID, "alnkqpIynLurpyYDEeSSjfrH7uI="),
        )
        for ((seq, vector) in vectors.withIndex()) check(phone, module, seq, vector)
    }

    @Test
    fun `the module's records match the shared vectors`() = withPair { phone, module ->
        repeat(2) { // The places of `hfp` and `call`.
            phone.readControl(module.encodeControl(ModuleControlType.PING, 0, byteArrayOf()).inputStream())
        }
        val vectors = listOf(
            Triple(ModuleControlType.FW_INFO, "000900000003" + SHA + VERSION, "mrVswd1ZF9MG5avovdDPgQBOcM6ES5CX5hirt7dyjyq0aK1nUkTk34crUrwgi8/RHTu02TPOQkNU6JtXGMsM"),
            Triple(ModuleControlType.FW_STATUS, ID + "010000000000", "RmQxqNZlUJppWQWRtEhxj7JQhHuiIWSKqHc="),
            Triple(ModuleControlType.FW_STATUS, ID + "020000000003", "DKI26FF0yhhUc1jAsXAszvDzUgw4i/MjMYU="),
        )
        for ((index, vector) in vectors.withIndex()) check(module, phone, index + 2, vector)
    }

    private fun check(from: ModuleWireSession, to: ModuleWireSession, seq: Int, vector: Triple<ModuleControlType, String, String>) {
        val (type, body, data) = vector
        val line = from.encodeControl(type, 0, body.hexToByteArray())
        val name = type.name.lowercase()
        assertEquals("""{"v":1,"type":"$name","sid":"0000000000000000","seq":"%08x","data":"$data"}""".format(seq) + "\n", line.toString(Charsets.US_ASCII))
        val frame = assertNotNull(to.readControl(line.inputStream()))
        assertEquals(listOf<Any>(type, 0L, body), listOf(frame.type, frame.sessionId, frame.payload.toHexString()))
    }

    @Test
    fun `the phone writes the bodies of the vectors`() {
        assertEquals(ID + "00000003" + SHA + "09" + VERSION, FirmwareWire.begin(0x01020304, image).toHexString())
        assertEquals(ID + "00000000" + "616263", FirmwareWire.data(0x01020304, 0, "abc".toByteArray()).toHexString())
        assertEquals(ID, FirmwareWire.end(0x01020304).toHexString())
        assertEquals("fffffffe" + "fffffffd" + "00", FirmwareWire.data(0xffff_fffe, 0xffff_fffd, ByteArray(1)).toHexString())
        for (size in listOf(0, 513)) assertFailsWith<IllegalArgumentException> { FirmwareWire.data(1, 0, ByteArray(size)) }
    }

    @Test
    fun `fw_info names the running image or is refused`() {
        val body = "000900000003" + SHA + VERSION
        assertEquals(image, FirmwareWire.info(body.hexToByteArray()))
        val bad = mapOf(
            "another state" to "01" + body.drop(2),
            "n = 8" to body.replaceRange(2, 4, "08"),
            "n = 10" to body.replaceRange(2, 4, "0a"),
            "no version" to "000000000003" + SHA,
            "a version with v" to "000600000003" + SHA + "76302e322e30",
            "a leading zero" to "000600000003" + SHA + "302e30322e30",
            "NUL" to "000600000003" + SHA + "302e322e3000",
        )
        for ((case, hex) in bad) {
            assertEquals(ModuleWireException.Reason.FORMAT, assertFailsWith<ModuleWireException>(case) { FirmwareWire.info(hex.hexToByteArray()) }.reason)
        }
    }

    @Test
    fun `fw_status is one of the known combinations`() {
        fun status(id: Long, phase: FirmwareStatus.Phase, next: Long, refusal: FirmwareRefusal? = null) = FirmwareStatus(id, phase, refusal, next)
        val good = mapOf(
            ID + "010000000000" to status(0x01020304, FirmwareStatus.Phase.READY, 0),
            ID + "020000000003" to status(0x01020304, FirmwareStatus.Phase.WRITTEN, 3),
            ID + "030000000003" to status(0x01020304, FirmwareStatus.Phase.SWITCHING, 3),
            ID + "7f0300000000" to status(0x01020304, FirmwareStatus.Phase.REFUSED, 0, FirmwareRefusal.SIZE),
            ID + "7f0700000000" to status(0x01020304, FirmwareStatus.Phase.REFUSED, 0, FirmwareRefusal.SHA),
            "ffffffff" + "7f0a00000000" to status(0xffff_ffff, FirmwareStatus.Phase.REFUSED, 0, FirmwareRefusal.TIMEOUT),
        )
        for ((hex, expected) in good) assertEquals(expected, FirmwareWire.status(hex.hexToByteArray()))
        val codes = (0..255).filter { code -> runCatching { FirmwareWire.status((ID + "7f%02x00000000".format(code)).hexToByteArray()) }.isSuccess }
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 10), codes)
        val bad = listOf(
            ID + "7f0000000000", ID + "7f0300000001", ID + "010000000001", ID + "010100000000", ID + "020700000003",
            ID + "000000000000", ID + "040000000000", "00000000" + "010000000000",
        )
        for (hex in bad) assertFailsWith<ModuleWireException>(hex) { FirmwareWire.status(hex.hexToByteArray()) }
    }

    @Test
    fun `lengths, numbers and directions are checked before anyone sees a body`() {
        val lengths = mapOf(
            ModuleControlType.FW_QUERY to 0..0, ModuleControlType.FW_BEGIN to 42..72, ModuleControlType.FW_DATA to 9..520,
            ModuleControlType.FW_END to 4..4, ModuleControlType.FW_INFO to 39..69, ModuleControlType.FW_STATUS to 10..10,
        )
        for ((type, allowed) in lengths) withPair { phone, module ->
            val fromModule = type == ModuleControlType.FW_INFO || type == ModuleControlType.FW_STATUS
            val (writer, stranger) = if (fromModule) module to phone else phone to module
            for (size in listOf(allowed.first - 1, allowed.last + 1).filter { it >= 0 }) {
                assertFailsWith<IllegalArgumentException>("$type $size") { writer.encodeControl(type, 0, ByteArray(size)) }
            }
            assertFailsWith<IllegalArgumentException>("$type of a call") { writer.encodeControl(type, 1, ByteArray(allowed.first)) }
            assertFailsWith<IllegalArgumentException>("$type the wrong way") { stranger.encodeControl(type, 0, ByteArray(allowed.first)) }
            for (size in listOf(allowed.first, allowed.last)) writer.encodeControl(type, 0, ByteArray(size))
        }
    }

    @Test
    fun `a channel without the bit neither sends nor knows them`() = withPair { phone, module ->
        phone.firmware = false
        assertFailsWith<IllegalArgumentException> { phone.encodeControl(ModuleControlType.FW_QUERY, 0, byteArrayOf()) }
        val status = module.encodeControl(ModuleControlType.FW_STATUS, 0, ByteArray(10))
        for (reason in listOf(ModuleWireException.Reason.FORMAT, ModuleWireException.Reason.CLOSED)) {
            assertEquals(reason, assertFailsWith<ModuleWireException> { phone.readControl(status.inputStream()) }.reason)
        }
    }

    @Test
    fun `the largest records are as long as the contract has counted`() = withPair { phone, module ->
        val data = phone.encodeControl(ModuleControlType.FW_DATA, 0, FirmwareWire.data(1, 0, ByteArray(512)))
        assertEquals(797, ModuleRecords.HEADER_BYTES + data.size)
        assertEquals(119, ModuleRecords.HEADER_BYTES + module.encodeControl(ModuleControlType.FW_STATUS, 0, ByteArray(10)).size)
    }

    @Test
    fun `the bit of SETUP leaves the window as it was`() {
        fun flags(window: Int) = ModuleChannel.setup(ByteArray(32), window, firmware = true).body[5].toInt() and 0xff
        assertEquals(listOf(0x80) + (0x87..0x8c), (6..12).map(::flags))
        assertContentEquals(ModuleChannel.setup(ByteArray(32), 9).body, ModuleChannel.setup(ByteArray(32), 9, firmware = false).body)
        assertFailsWith<IllegalArgumentException> { ModuleChannel.setup(ByteArray(32), 13, firmware = true) }
    }

    private fun withPair(test: (ModuleWireSession, ModuleWireSession) -> Unit) {
        val key = ByteArray(32) { it.toByte() }
        ModuleHandshake.accept(key, input(HELLO + FINISH), ByteArrayOutputStream(), Fixed(64)).use { phone ->
            ModuleHandshake.connect(key, input(CHALLENGE), ByteArrayOutputStream(), Fixed(32)).use { module ->
                phone.firmware = true
                module.firmware = true
                test(phone, module)
            }
        }
    }

    private fun input(ascii: String) = ByteArrayInputStream(ascii.toByteArray(Charsets.US_ASCII))
    private class Fixed(private val start: Int) : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) = bytes.indices.forEach { bytes[it] = (start + it).toByte() }
    }

    private companion object {
        const val ID = "01020304"
        const val SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val VERSION = "302e322e302d726331"
        const val HELLO = """{"v":1,"type":"hello","nonce":"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8="}""" + "\n"
        const val CHALLENGE = """{"v":1,"type":"challenge","nonce":"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=","proof":"T6H6DUBsDGzUD4VY/GCBaddswjv0ziHeybI8MzKH1co="}""" + "\n"
        const val FINISH = """{"v":1,"type":"finish","proof":"7YeMei6pNE8AKwVrmLk2pd1/3/kIghQpc3SxRTOJMS8="}""" + "\n"
    }
}
