package com.sbkubric.robby.core.module

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One handshake per channel. The owner supplies the streams and a handshake deadline. */
object ModuleHandshake {
    const val VERSION = 1
    const val MODULE_KEY_BYTES = 32

    /** Robby/server. Returns only after authenticating the module's finish. */
    fun accept(moduleKey: ByteArray, input: InputStream, output: OutputStream): ModuleWireSession =
        accept(moduleKey, input, output, SecureRandom())

    /** Module/client. Returns only after authenticating Robby and flushing the client's finish. */
    fun connect(moduleKey: ByteArray, input: InputStream, output: OutputStream): ModuleWireSession =
        connect(moduleKey, input, output, SecureRandom())

    internal fun accept(
        moduleKey: ByteArray, input: InputStream, output: OutputStream, random: SecureRandom,
    ): ModuleWireSession = withKey(moduleKey) { key ->
        val hello = readHandshake(input, HELLO)
        val clientNonce = decodeNonce(hello.groupValues[1])
        val serverNonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val nonces = clientNonce + serverNonce
        writeLine(output, """{"v":$VERSION,"type":"challenge","nonce":"${WireText.base64(serverNonce)}","proof":"${WireText.base64(proof(key, nonces, SERVER_PROOF))}"}""")
        val finish = readHandshake(input, FINISH)
        verifyProof(key, nonces, CLIENT_PROOF, finish.groupValues[1])
        establish(key, nonces, server = true)
    }

    internal fun connect(
        moduleKey: ByteArray, input: InputStream, output: OutputStream, random: SecureRandom,
    ): ModuleWireSession = withKey(moduleKey) { key ->
        val clientNonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        writeLine(output, """{"v":$VERSION,"type":"hello","nonce":"${WireText.base64(clientNonce)}"}""")
        val challenge = readHandshake(input, CHALLENGE)
        val serverNonce = decodeNonce(challenge.groupValues[1])
        val nonces = clientNonce + serverNonce
        verifyProof(key, nonces, SERVER_PROOF, challenge.groupValues[2])
        writeLine(output, """{"v":$VERSION,"type":"finish","proof":"${WireText.base64(proof(key, nonces, CLIENT_PROOF))}"}""")
        establish(key, nonces, server = false)
    }

    private inline fun <T> withKey(moduleKey: ByteArray, use: (ByteArray) -> T): T {
        require(moduleKey.size == MODULE_KEY_BYTES) { "Expected a 32-byte module key" }
        val key = moduleKey.copyOf()
        return try {
            use(key)
        } finally {
            key.fill(0)
        }
    }

    private fun readHandshake(input: InputStream, pattern: Regex): MatchResult {
        val line = WireText.readLine(input) ?: WireText.badFormat()
        WireText.requireVersion(line)
        return pattern.matchEntire(line) ?: WireText.badFormat()
    }

    private fun writeLine(output: OutputStream, line: String) {
        output.write(WireText.encodeLine(line))
        output.flush()
    }

    private fun decodeNonce(text: String): ByteArray = WireText.unbase64(text).also {
        if (it.size != NONCE_BYTES) WireText.badFormat()
    }

    private fun proof(key: ByteArray, nonces: ByteArray, role: Byte): ByteArray = hmac(
        key, HANDSHAKE_LABEL, byteArrayOf(VERSION.toByte()), nonces, byteArrayOf(role),
    )

    private fun verifyProof(key: ByteArray, nonces: ByteArray, role: Byte, text: String) {
        val actual = WireText.unbase64(text)
        if (actual.size != 32 || !MessageDigest.isEqual(proof(key, nonces, role), actual)) {
            throw ModuleWireException(ModuleWireException.Reason.AUTHENTICATION)
        }
    }

    private fun establish(key: ByteArray, nonces: ByteArray, server: Boolean): ModuleWireSession {
        // RFC 5869: Extract, then a single Expand block (16 bytes < SHA-256 HashLen).
        val prk = hmac(nonces, key)
        try {
            fun expand(route: String): ByteArray {
                val info = "robby-module/v$VERSION/$route".toByteArray(Charsets.US_ASCII)
                val block = hmac(prk, info, byteArrayOf(1))
                return block.copyOf(16).also { block.fill(0) }
            }
            val outgoing = if (server) "s2c" else "c2s"
            val incoming = if (server) "c2s" else "s2c"
            return ModuleWireSession(
                WireKeys(expand("tcp/$outgoing"), expand("tcp/$incoming"), expand("udp/$outgoing"), expand("udp/$incoming")),
                server,
            )
        } finally {
            prk.fill(0)
        }
    }

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { update(it) }
        doFinal()
    }

    private const val NONCE_BYTES = 32
    private const val SERVER_PROOF: Byte = 1
    private const val CLIENT_PROOF: Byte = 2
    private val HANDSHAKE_LABEL = "robby-module/handshake".toByteArray(Charsets.US_ASCII)
    private const val BINARY = "([A-Za-z0-9+/]{43}=)"
    private val HELLO = Regex("""\{"v":$VERSION,"type":"hello","nonce":"$BINARY"\}""")
    private val CHALLENGE = Regex("""\{"v":$VERSION,"type":"challenge","nonce":"$BINARY","proof":"$BINARY"\}""")
    private val FINISH = Regex("""\{"v":$VERSION,"type":"finish","proof":"$BINARY"\}""")
}
