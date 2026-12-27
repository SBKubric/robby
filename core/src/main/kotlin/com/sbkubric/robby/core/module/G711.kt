package com.sbkubric.robby.core.module

/** ITU-T G.711 µ-law between codes and PCM16 little-endian. */
object G711 {
    const val SILENCE: Byte = -1

    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size % 2 == 0) { "Expected whole PCM16 samples" }
        return ByteArray(pcm.size / 2) { encodeSample((pcm[2 * it + 1].toInt() shl 8) or (pcm[2 * it].toInt() and 0xff)) }
    }

    fun decode(ulaw: ByteArray): ByteArray {
        val pcm = ByteArray(ulaw.size * 2)
        for (i in ulaw.indices) {
            val sample = decodeSample(ulaw[i])
            pcm[2 * i] = sample.toByte()
            pcm[2 * i + 1] = (sample shr 8).toByte()
        }
        return pcm
    }

    private fun encodeSample(sample: Int): Byte {
        val sign = if (sample < 0) 0x80 else 0
        val biased = minOf(if (sample < 0) -sample else sample, CLIP) + BIAS // 132…32767: its top bit is 7…14.
        val exponent = 24 - Integer.numberOfLeadingZeros(biased)
        val mantissa = (biased shr (exponent + 3)) and 0x0f
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    private fun decodeSample(code: Byte): Int {
        val bits = code.toInt().inv()
        val magnitude = ((((bits and 0x0f) shl 3) + BIAS) shl ((bits shr 4) and 0x07)) - BIAS
        return if (bits and 0x80 != 0) -magnitude else magnitude
    }

    private const val BIAS = 0x84
    private const val CLIP = 32_635
}
