package com.sbkubric.robby.core.module

import java.io.IOException
import java.io.InputStream
import java.util.Base64

class ModuleWireException internal constructor(val reason: Reason, val peerVersion: Int? = null) :
    IOException(reason.name) {
    enum class Reason { FORMAT, VERSION, AUTHENTICATION, SEQUENCE, EXHAUSTED, CLOSED }
}

internal object WireText {
    const val MAX_LINE_BYTES = 4096 // Including LF.
    private val versionPrefix = Regex("""^\{"v":(0|[1-9][0-9]{0,8}),""")
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    fun base64(data: ByteArray): String = encoder.encodeToString(data)

    fun unbase64(text: String): ByteArray {
        val data = try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            badFormat()
        }
        if (base64(data) != text) badFormat()
        return data
    }

    fun encodeLine(text: String): ByteArray = (text + '\n').toByteArray(Charsets.US_ASCII)

    /** Only consume one record. Clean EOF is distinct from a truncated line. */
    fun readLine(input: InputStream): String? {
        val bytes = ByteArray(MAX_LINE_BYTES - 1)
        for (i in 0..bytes.size) {
            when (val octet = input.read()) {
                -1 -> if (i == 0) return null else badFormat()
                10 -> return String(bytes, 0, i, Charsets.US_ASCII)
                in 32..126 -> if (i < bytes.size) bytes[i] = octet.toByte() else badFormat()
                else -> badFormat()
            }
        }
        badFormat()
    }

    fun requireVersion(line: String) {
        val version = versionPrefix.find(line)?.groupValues?.get(1)?.toInt() ?: badFormat()
        if (version != ModuleHandshake.VERSION) {
            throw ModuleWireException(ModuleWireException.Reason.VERSION, version)
        }
    }

    fun badFormat(): Nothing = throw ModuleWireException(ModuleWireException.Reason.FORMAT)
}
