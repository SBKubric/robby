package com.sbkubric.robby.core.module

import com.sbkubric.robby.core.module.DialState.Phase
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shared vectors of the reverse bridge, over the session of the open vectors in module-protocol.md. */
class DialWireTest {
    private val sid = 0x4000000000000001
    private val number = "+7" + "0".repeat(10)

    private class Vector(val type: ModuleControlType, val body: String, val seq: Int, val length: Int, val data: String)

    private val dial = Vector(ModuleControlType.DIAL, "2b3730303030303030303030", 1, 0x72, "EU4tJckP04JaF7J2Z5A311GGvFHk+FITHWseIw==")
    private val cancel = Vector(ModuleControlType.DIAL_CANCEL, "", 2, 0x69, "PVHyluKq9eO3JU2FCC7xXw==")
    private fun state(body: String, seq: Int, data: String) = Vector(ModuleControlType.DIAL_STATE, body, seq, 0x70, data)
    private val started = state("010000000000", 3, "RmYyrNdlyL12+6lMbkqK2+0/LD7pOQ==")
    private val owned = state("020001020304", 4, "D6A07lBw8uwEB7uHDZwoPTt1B0qRHQ==")
    private val answered = state("040001020304", 5, "UuJJmMVDG+2bvThx5Ps4GM2qjso/vA==")

    @Test
    fun `the phone's records match the shared vectors`() = withPair { phone, module ->
        phone.pass(module, 1)
        check(phone, module, dial)
        check(phone, module, cancel)
    }

    @Test
    fun `the module's records match the shared vectors`() {
        val runs = listOf(
            listOf(started, owned, answered, state("050001020304", 6, "2qlxW3HekTyzOd3UwqBDa0xxuVnI9A==")),
            listOf(started, owned, answered, state("050901020304", 6, "2qBxW3HetHYF78Qc3kyZ8xFRvlXTBw==")),
            listOf(started, state("050200000000", 4, "CKI17FN0zJG/Ki0HW/VVRub4LH9ybA==")),
            listOf(state("7f0200000000", 3, "OGQyrNdlh1J3djLxZYJE+uOOCPMVDw==")),
        )
        for (run in runs) withPair { phone, module ->
            module.pass(phone, 3)
            run.forEach { check(module, phone, it) }
        }
    }

    private fun ModuleWireSession.pass(to: ModuleWireSession, count: Int) = repeat(count) {
        to.readControl(encodeControl(ModuleControlType.PING, 0, byteArrayOf()).inputStream())
    }

    private fun check(from: ModuleWireSession, to: ModuleWireSession, vector: Vector) {
        val line = from.encodeControl(vector.type, sid, vector.body.hexToByteArray())
        assertEquals(
            """{"v":1,"type":"${vector.type.name.lowercase()}","sid":"4000000000000001","seq":"%08x","data":"${vector.data}"}""".format(vector.seq) + "\n",
            line.toString(Charsets.US_ASCII),
        )
        assertEquals(vector.length, line.size)
        val frame = assertNotNull(to.readControl(line.inputStream()))
        assertEquals(listOf<Any>(vector.type, sid, vector.body), listOf(frame.type, frame.sessionId, frame.payload.toHexString()))
    }

    @Test
    fun `a record with a wrong sid or body is refused by both sides`() {
        val token = "01020304"
        val bad = listOf(
            Triple(ModuleControlType.DIAL, 1L, dial.body), Triple(ModuleControlType.DIAL, 1L shl 62, dial.body), Triple(ModuleControlType.DIAL, 0L, dial.body),
            Triple(ModuleControlType.DIAL_CANCEL, 0L, ""), Triple(ModuleControlType.DIAL_CANCEL, 7L, ""), Triple(ModuleControlType.DIAL_CANCEL, sid, "00"),
            Triple(ModuleControlType.DIAL_STATE, 1L, started.body), Triple(ModuleControlType.DIAL_STATE, sid, started.body + "00"),
        ) + listOf("", "+7000000", "+" + "7".repeat(16), "700000000000", "+070000000000", "+7 0000000000", "+70000000000;0", "+7000000000\u0000")
            .map { Triple(ModuleControlType.DIAL, sid, it.toByteArray().toHexString()) } +
            listOf(
                "0100$token", "010100000000", "020000000000", "0201$token", "030000000000", "0300$token", "040000000000", "0401$token", "050a$token", "050a00000000",
                "7f0000000000", "7f0600000000", "7f01$token", "000000000000", "060000000000",
            ).map { Triple(ModuleControlType.DIAL_STATE, sid, it) }
        for ((type, id, body) in bad) withPair { phone, module ->
            val case = "$type $id $body"
            val (from, to) = if (type == ModuleControlType.DIAL_STATE) module to phone else phone to module
            assertFailsWith<IllegalArgumentException>(case) { from.encodeControl(type, id, body.hexToByteArray()) }
            assertNotNull(to.readControl(from.encodeControl(ModuleControlType.PING, 0, byteArrayOf()).inputStream()), "No number is used up: $case")
        }
    }

    @Test
    fun `every state that the module may name is read as it is`() {
        val token = 0x01020304
        val good = mapOf(
            started.body to DialState(Phase.STARTED, 0), owned.body to DialState(Phase.OWNED, token), answered.body to DialState(Phase.ANSWERED, token),
            "7f0200000000" to DialState(Phase.REFUSED, 0, refusal = DialRefusal.UPDATING), "050200000000" to DialState(Phase.END, 0, end = DialEnd.BUSY),
            "050901020304" to DialState(Phase.END, token, end = DialEnd.NO_SOUND), "0500ffffffff" to DialState(Phase.END, -1, end = DialEnd.ENDED),
        )
        for ((body, state) in good) assertEquals(state, DialWire.state(body.hexToByteArray()), body)
        assertEquals((1..5).toList(), DialRefusal.entries.map { it.code })
        assertEquals((0..9).toList(), DialEnd.entries.map { it.code })
        assertNull(DialWire.state(ByteArray(5)))
    }

    @Test
    fun `an outgoing sid has bit 62 and a counter`() {
        assertEquals(sid, DialWire.sid(1))
        assertEquals(Long.MAX_VALUE, DialWire.sid(DialWire.MAX_COUNTER))
        for (counter in listOf(0L, -1L, DialWire.MAX_COUNTER + 1)) assertFailsWith<IllegalArgumentException> { DialWire.sid(counter) }
        assertEquals(1, DialWire.counter(sid))
        for (incoming in listOf(0L, 1L, 0x3fffffffffffffff, 1L shl 62, -1L)) assertFalse(DialWire.outgoing(incoming), "$incoming")
        assertTrue(DialWire.outgoing(sid))
    }

    @Test
    fun `only a canonical number is a number`() {
        assertContentEquals(dial.body.hexToByteArray(), DialWire.number(number))
        for (bad in listOf("", number.drop(1), "+1234567", "+1234567890123456", "+0123456789", "$number ", "+٧0000000000")) {
            assertFalse(DialWire.canonical(bad), bad)
            val message = assertFailsWith<IllegalArgumentException>(bad) { DialWire.number(bad) }.message.orEmpty()
            assertTrue(bad.isEmpty() || bad !in message, "A number has no place in an exception")
        }
    }

    @Test
    fun `the update's records are a range of their own`() {
        assertEquals(listOf("fw_query", "fw_info", "fw_begin", "fw_data", "fw_end", "fw_status"), ModuleControlType.entries.filter { it.firmware }.map { it.wireName })
        assertEquals((1..19).map(Int::toByte), ModuleControlType.entries.map { it.code })
        assertEquals(setOf(ModuleControlType.DIAL, ModuleControlType.DIAL_CANCEL, ModuleControlType.DIAL_STATE), ModuleControlType.entries.filter { it.dialling }.toSet())
    }

    @Test
    fun `a channel without the offer does not know the records`() = withPair { phone, module ->
        val line = phone.encodeControl(ModuleControlType.DIAL, sid, dial.body.hexToByteArray())
        phone.firmware = false
        module.firmware = false
        assertFailsWith<IllegalArgumentException> { phone.encodeControl(ModuleControlType.DIAL_CANCEL, sid, byteArrayOf()) }
        assertFailsWith<ModuleWireException> { module.readControl(line.inputStream()) }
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
        const val HELLO = """{"v":1,"type":"hello","nonce":"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8="}""" + "\n"
        const val CHALLENGE = """{"v":1,"type":"challenge","nonce":"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=","proof":"T6H6DUBsDGzUD4VY/GCBaddswjv0ziHeybI8MzKH1co="}""" + "\n"
        const val FINISH = """{"v":1,"type":"finish","proof":"7YeMei6pNE8AKwVrmLk2pd1/3/kIghQpc3SxRTOJMS8="}""" + "\n"
    }
}
