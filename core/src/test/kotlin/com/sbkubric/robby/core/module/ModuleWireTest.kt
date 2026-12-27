package com.sbkubric.robby.core.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ModuleWireTest {
    @Test
    fun handshakeMatchesIndependentWireVectors() {
        val helloOut = ByteArrayOutputStream()
        ModuleHandshake.connect(psk(), input(CHALLENGE), helloOut, FixedRandom(32)).close()
        assertEquals(HELLO + FINISH, helloOut.toString(Charsets.US_ASCII))

        val challengeOut = ByteArrayOutputStream()
        ModuleHandshake.accept(psk(), input(HELLO + FINISH), challengeOut, FixedRandom(64)).close()
        assertEquals(CHALLENGE, challengeOut.toString(Charsets.US_ASCII))
    }

    @Test
    fun neitherSideReturnsSessionWithoutPeerProof() {
        val wrongKey = ByteArray(32)
        val clientOut = ByteArrayOutputStream()
        assertEquals(ModuleWireException.Reason.AUTHENTICATION, assertFailsWith<ModuleWireException> {
            ModuleHandshake.connect(wrongKey, input(CHALLENGE), clientOut, FixedRandom(32))
        }.reason)
        assertEquals(HELLO, clientOut.toString(Charsets.US_ASCII))

        assertEquals(ModuleWireException.Reason.AUTHENTICATION, assertFailsWith<ModuleWireException> {
            ModuleHandshake.accept(wrongKey, input(HELLO + FINISH), ByteArrayOutputStream(), FixedRandom(64))
        }.reason)
    }

    @Test
    fun helloVersionMismatchReportsPeerVersionWithoutSendingChallenge() {
        val output = ByteArrayOutputStream()
        val error = assertFailsWith<ModuleWireException> {
            ModuleHandshake.accept(psk(), input(HELLO.replace("\"v\":1", "\"v\":2")), output, FixedRandom(64))
        }
        assertEquals(ModuleWireException.Reason.VERSION, error.reason)
        assertEquals(2, error.peerVersion)
        assertEquals(0, output.size())
    }

    @Test
    fun tcpMatchesIndependentVectorsInBothDirections() {
        client().use { client ->
            server().use { server ->
                val call = """{"state":"ringing"}""".toByteArray()
                val outgoing = client.encodeControl(ModuleControlType.CALL, SID, call)
                assertEquals(TCP_CALL, outgoing.toString(Charsets.US_ASCII))
                val received = server.readControl(outgoing.inputStream())!!
                assertEquals(ModuleControlType.CALL, received.type)
                assertEquals(SID, received.sessionId)
                assertEquals(0L, received.sequence)
                assertContentEquals(call, received.payload)

                val port = byteArrayOf(0x9c.toByte(), 0x40)
                val reply = server.encodeControl(ModuleControlType.AUDIO_START, SID, port)
                assertEquals(TCP_AUDIO_START, reply.toString(Charsets.US_ASCII))
                assertContentEquals(port, client.readControl(reply.inputStream())!!.payload)
            }
        }
    }

    @Test
    fun tcpCountersDoNotResetWithCallIdAndReplayClosesLink() {
        client().use { client ->
            server().use { server ->
                val first = client.encodeControl(ModuleControlType.CALL, 1, byteArrayOf(42))
                val second = client.encodeControl(ModuleControlType.CALL, 2, byteArrayOf(43))
                val stream = (first + second + first).inputStream()
                assertEquals(0L, server.readControl(stream)!!.sequence)
                assertEquals(1L, server.readControl(stream)!!.sequence)
                assertEquals(ModuleWireException.Reason.SEQUENCE, assertFailsWith<ModuleWireException> {
                    server.readControl(stream)
                }.reason)
                assertEquals(ModuleWireException.Reason.CLOSED, assertFailsWith<ModuleWireException> {
                    server.encodeControl(ModuleControlType.PING, 0, byteArrayOf())
                }.reason)
            }
        }
    }

    @Test
    fun tcpAuthenticatesTypeSessionAndBodyBeforeReturningPlaintext() {
        val tampered = listOf(
            TCP_CALL.replace("\"call\"", "\"hfp\""),
            TCP_CALL.replace("0102030405060708", "0102030405060709"),
            TCP_CALL.replace("ajz1", "bjz1"),
        )
        for (line in tampered) server().use { server ->
            assertEquals(ModuleWireException.Reason.AUTHENTICATION, assertFailsWith<ModuleWireException> {
                server.readControl(input(line))
            }.reason)
        }
    }

    @Test
    fun tcpRejectsNoncanonicalOrTruncatedRecords() {
        val invalid = listOf(
            TCP_CALL.trimEnd(), TCP_CALL.replace("\n", "\r\n"), TCP_CALL.replace("=\"}", "\"}"),
            TCP_CALL.replace("Aw=", "Ax="), TCP_CALL.replace("\"v\":1", "\"v\":1,\"v\":1"),
            "a".repeat(4096) + "\n", TCP_CALL.replace("\"call\"", "\"answer\""),
        )
        for (line in invalid) server().use { server ->
            assertEquals(ModuleWireException.Reason.FORMAT, assertFailsWith<ModuleWireException> {
                server.readControl(input(line))
            }.reason)
        }
        server().use { assertNull(it.readControl(input(""))) }
    }

    @Test
    fun tcpRejectsLocalOversizeWithoutConsumingSequence() {
        client().use { client ->
            server().use { server ->
                val max = ModuleWireSession.MAX_CONTROL_PAYLOAD_BYTES
                assertFailsWith<IllegalArgumentException> {
                    client.encodeControl(ModuleControlType.CALL, SID, ByteArray(max + 1))
                }
                val largest = client.encodeControl(ModuleControlType.CALL, SID, ByteArray(max))
                val received = server.readControl(largest.inputStream())!!
                assertEquals(0L, received.sequence)
                assertEquals(max, received.payload.size)
            }
        }
    }

    @Test
    fun tcpRejectsLinkScopedCommandsAndInvalidAudioPorts() {
        server().use { server ->
            for (type in listOf(ModuleControlType.ANSWER, ModuleControlType.HANGUP, ModuleControlType.AUDIO_STOP)) {
                assertFailsWith<IllegalArgumentException> { server.encodeControl(type, 0, byteArrayOf()) }
            }
            for (body in listOf(byteArrayOf(), byteArrayOf(0, 0), byteArrayOf(1, 2, 3))) {
                assertFailsWith<IllegalArgumentException> { server.encodeControl(ModuleControlType.AUDIO_START, SID, body) }
            }
            for (body in listOf(byteArrayOf(0), ByteArray(4))) {
                assertFailsWith<IllegalArgumentException>("audio_stop has no body") {
                    server.encodeControl(ModuleControlType.AUDIO_STOP, SID, body)
                }
            }
            assertFailsWith<IllegalArgumentException> { server.encodeControl(ModuleControlType.PING, SID, byteArrayOf()) }
            assertFailsWith<IllegalArgumentException> { server.encodeControl(ModuleControlType.PING, 0, byteArrayOf(1)) }
            assertEquals(TCP_AUDIO_START, server.encodeControl(ModuleControlType.AUDIO_START, SID, byteArrayOf(0x9c.toByte(), 0x40))
                .toString(Charsets.US_ASCII))
        }
    }

    @Test
    fun checkIsServerOnlyWithPositiveSessionAndExactlyFourBytes() {
        client().use { client ->
            server().use { server ->
                // Resolve by name so a missing enum is a runtime RED, not a compilation error.
                val check = ModuleControlType.valueOf("CHECK")
                val token = byteArrayOf(0, 0, 0, 42)
                assertFailsWith<IllegalArgumentException> { client.encodeControl(check, SID, token) }
                assertFailsWith<IllegalArgumentException> { server.encodeControl(check, 0, token) }
                assertFailsWith<IllegalArgumentException> { server.encodeControl(check, SID, ByteArray(3)) }
                assertFailsWith<IllegalArgumentException> { server.encodeControl(check, SID, ByteArray(5)) }
                val record = server.encodeControl(check, SID, token)
                val frame = client.readControl(record.inputStream())!!
                assertEquals(10, check.code.toInt())
                assertEquals("check", check.wireName)
                assertEquals(check, frame.type)
                assertEquals(SID, frame.sessionId)
                assertContentEquals(token, frame.payload)
            }
        }
    }

    @Test
    fun freshHandshakeRejectsOldTrafficUnderTheSameModuleKey() {
        val (firstClient, firstServer) = liveHandshake()
        val (secondClient, secondServer) = liveHandshake()
        firstClient.use { oldClient ->
            firstServer.use { oldServer ->
                secondClient.use { client ->
                    secondServer.use { server ->
                        val oldAudio = oldClient.encodeAudio(SID, 0, 0, ByteArray(160))
                        val oldControl = oldClient.encodeControl(ModuleControlType.PING, 0, byteArrayOf())
                        assertEquals(0L, oldServer.decodeAudio(oldAudio).sequence)
                        assertEquals(0L, oldServer.readControl(oldControl.inputStream())!!.sequence)
                        assertEquals(ModuleWireException.Reason.AUTHENTICATION, assertFailsWith<ModuleWireException> {
                            server.readControl(oldControl.inputStream())
                        }.reason)
                        assertEquals(ModuleWireException.Reason.AUTHENTICATION, assertFailsWith<ModuleWireException> {
                            client.decodeAudio(oldServer.encodeAudio(SID, 0, 0, ByteArray(160)))
                        }.reason)
                    }
                }
            }
        }
    }

    @Test
    fun audioMatchesIndependentVectorsInBothDirections() {
        client().use { client ->
            server().use { server ->
                // The vector is the second record of its direction; the first one only takes seq 0.
                server.decodeAudio(client.encodeAudio(SID, 2, 0, ByteArray(160)))
                val ulaw = ByteArray(160) { it.toByte() }
                val body = client.encodeAudio(SID, slot = 3, ack = 2, ulaw = ulaw)
                assertEquals(AUDIO_C2S, record(body))
                val incoming = server.decodeAudio(body)
                assertEquals(listOf(SID, 1L, 3L, 2L), with(incoming) { listOf(sessionId, sequence, slot, ack) })
                assertContentEquals(ulaw, incoming.ulaw)

                val silence = ByteArray(160) { -1 }
                val reply = server.encodeAudio(SID, slot = 0, ack = 0, ulaw = silence)
                assertEquals(AUDIO_S2C, record(reply))
                assertContentEquals(silence, client.decodeAudio(reply).ulaw)
            }
        }
    }

    @Test
    fun audioCarriesOneOrTwoFramesAndUnsignedNumbers() {
        client().use { client ->
            server().use { server ->
                val body = client.encodeAudio(SID, 0xffff_fffeL, 0xffff_ffffL, ByteArray(320) { 5 })
                assertEquals(360, body.size)
                val frame = server.decodeAudio(body)
                assertEquals(listOf(0xffff_fffeL, 0xffff_ffffL, 320L), listOf(frame.slot, frame.ack, frame.ulaw.size.toLong()))
                for (size in listOf(0, 159, 161, 480)) {
                    assertFailsWith<IllegalArgumentException> { client.encodeAudio(SID, 0, 0, ByteArray(size)) }
                }
                assertFailsWith<IllegalArgumentException> { client.encodeAudio(0, 0, 0, ByteArray(160)) }
                assertFailsWith<IllegalArgumentException> { client.encodeAudio(SID, 0x1_0000_0000L, 0, ByteArray(160)) }
                // None of the rejected calls has used up a number.
                assertEquals(1L, server.decodeAudio(client.encodeAudio(SID, 0, 0, ByteArray(160))).sequence)
            }
        }
    }

    @Test
    fun audioOfAnotherCallIsAuthenticAndStillCounted() {
        client().use { client ->
            server().use { server ->
                assertEquals(listOf(7L, 0L), server.decodeAudio(client.encodeAudio(7, 0, 0, ByteArray(160))).let { listOf(it.sessionId, it.sequence) })
                val control = client.encodeControl(ModuleControlType.PING, 0, byteArrayOf())
                assertEquals(0L, server.readControl(control.inputStream())!!.sequence)
                assertEquals(listOf(8L, 1L), server.decodeAudio(client.encodeAudio(8, 0, 0, ByteArray(160))).let { listOf(it.sessionId, it.sequence) })
            }
        }
    }

    @Test
    fun aGapOrARepeatInAudioClosesTheSession() {
        for (order in listOf(listOf(0, 0), listOf(1), listOf(0, 2))) client().use { client ->
            server().use { server ->
                val bodies = List(3) { client.encodeAudio(SID, it.toLong(), 0, ByteArray(160)) }
                for (index in order.dropLast(1)) server.decodeAudio(bodies[index])
                assertEquals(ModuleWireException.Reason.SEQUENCE, assertFailsWith<ModuleWireException>("$order") {
                    server.decodeAudio(bodies[order.last()])
                }.reason)
                assertEquals(ModuleWireException.Reason.CLOSED, assertFailsWith<ModuleWireException> {
                    server.encodeAudio(SID, 0, 0, ByteArray(160))
                }.reason)
            }
        }
    }

    @Test
    fun audioAuthenticatesItsWholeHeaderAndBody() {
        val expected = mapOf(
            0 to ModuleWireException.Reason.FORMAT, 2 to ModuleWireException.Reason.FORMAT, 3 to ModuleWireException.Reason.FORMAT,
            11 to ModuleWireException.Reason.AUTHENTICATION, 15 to ModuleWireException.Reason.SEQUENCE,
            19 to ModuleWireException.Reason.AUTHENTICATION, 23 to ModuleWireException.Reason.AUTHENTICATION,
            24 to ModuleWireException.Reason.AUTHENTICATION, 199 to ModuleWireException.Reason.AUTHENTICATION,
        )
        for ((offset, reason) in expected) client().use { client ->
            server().use { server ->
                val body = client.encodeAudio(SID, 4, 5, ByteArray(160))
                body[offset] = (body[offset].toInt() xor 1).toByte()
                assertEquals(reason, assertFailsWith<ModuleWireException> { server.decodeAudio(body) }.reason, "changed offset $offset")
                assertEquals(ModuleWireException.Reason.CLOSED, assertFailsWith<ModuleWireException> {
                    server.decodeAudio(body)
                }.reason)
            }
        }
        // The session number is signed on the phone: zero and the upper half are not calls.
        for (sid in listOf("0000000000000000", "8000000000000000")) server().use { server ->
            val body = AUDIO_S2C.drop(8).replaceRange(8, 24, sid).hexToByteArray()
            assertEquals(ModuleWireException.Reason.FORMAT, assertFailsWith<ModuleWireException> { server.decodeAudio(body) }.reason)
        }
    }

    private fun record(body: ByteArray): String =
        ByteArrayOutputStream().also { ModuleChannel.TO_MODULE.write(it, ModuleRecord(ModuleChannel.AUDIO, body)) }.toByteArray().toHexString()

    @Test
    fun lastUnsignedSequenceIsUsedOnceAndNeverWraps() {
        val counter = WireSequence(0xffff_fffe)
        assertEquals(0xffff_fffeL, counter.take())
        assertEquals(0xffff_ffffL, counter.take())
        repeat(2) {
            assertEquals(ModuleWireException.Reason.EXHAUSTED, assertFailsWith<ModuleWireException> { counter.take() }.reason)
        }
    }

    private fun liveHandshake(): Pair<ModuleWireSession, ModuleWireSession> {
        val serverInput = PipedInputStream()
        val clientInput = PipedInputStream()
        val serverOutput = PipedOutputStream(clientInput)
        val clientOutput = PipedOutputStream(serverInput)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val server = pool.submit<ModuleWireSession> { ModuleHandshake.accept(psk(), serverInput, serverOutput) }
            val client = pool.submit<ModuleWireSession> { ModuleHandshake.connect(psk(), clientInput, clientOutput) }
            return client.get(5, TimeUnit.SECONDS) to server.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
            listOf(serverOutput, clientOutput, serverInput, clientInput).forEach { it.close() }
        }
    }

    private fun client() = ModuleHandshake.connect(psk(), input(CHALLENGE), ByteArrayOutputStream(), FixedRandom(32))
    private fun server() = ModuleHandshake.accept(psk(), input(HELLO + FINISH), ByteArrayOutputStream(), FixedRandom(64))

    private class FixedRandom(private val start: Int) : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) {
            bytes.indices.forEach { bytes[it] = (start + it).toByte() }
        }
    }

    private fun psk() = ByteArray(32) { it.toByte() }
    private fun input(ascii: String) = ByteArrayInputStream(ascii.toByteArray(Charsets.US_ASCII))

    private companion object {
        const val HELLO = """{"v":1,"type":"hello","nonce":"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8="}""" + "\n"
        const val CHALLENGE = """{"v":1,"type":"challenge","nonce":"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8=","proof":"T6H6DUBsDGzUD4VY/GCBaddswjv0ziHeybI8MzKH1co="}""" + "\n"
        const val FINISH = """{"v":1,"type":"finish","proof":"7YeMei6pNE8AKwVrmLk2pd1/3/kIghQpc3SxRTOJMS8="}""" + "\n"
        const val SID = 0x0102030405060708L
        const val TCP_CALL = """{"v":1,"type":"call","sid":"0102030405060708","seq":"00000000","data":"ajz1PyN0TqShKqmpWt54wGIPiegCFdQDfV54ftPITCdXGAw="}""" + "\n"
        const val TCP_AUDIO_START = """{"v":1,"type":"audio_start","sid":"0102030405060708","seq":"00000000","data":"YPOErNQEmM8RjxNwFUUPwWxQ"}""" + "\n"
        // audio-over-rfcomm.md, 3.6: whole records.
        const val AUDIO_C2S = "a58000c8524202800102030405060708000000010000000300000002d7f9d77d79405c47473f132c98035234d33c4b2a7fb0d50ba297998b02001991ce360ea931dea5de433f50f282cfb358b54fb722ab1861d220addcd6d7d8177c46afa3dd7094ef85533889e1839aed7ef0ee3143fe12247ee77e24b1596f8a01cb2e621f15c97e294597aade372b3e4e60a786b697ea5bcdc34a2df1cfe0133d00e34523e169d04b94eb1ecab2f2507c7643858ef8dd1f6c0225c80a7b67e5e22e9cb99a5b50c26770f21ab5d8553823"
        const val AUDIO_S2C = "a58000c8524202800102030405060708000000000000000000000000c2c1cd7f0f77d82e2e37a8873a16ad70bc3d0292166fe38245c97273f55185ff9177887c9d7ac6914ff9bf598315d537d7a4d79ce6052380431a2ac2a1b2c97a00a7cd95d9bf3c233dad730a1215338164313824182a53dd2c47a9c3f632351154c3e755f42aa616dd7fe45f5c647a817781e664f353e55491540795d54daf2ec5db73ca5e4987a600f8cde64cc745619c52c2468b0800ec213b3bfef5327b26f362c1cfa5d3c6343e25781e0a9037fd"
    }
}
