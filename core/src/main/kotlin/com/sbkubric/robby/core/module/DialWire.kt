package com.sbkubric.robby.core.module

import java.nio.ByteBuffer

/** The module's `dial_state`. [refusal] and [end] are there exactly in their own phases; [token] is 0 until the call is proved. */
data class DialState(val phase: Phase, val token: Int, val refusal: DialRefusal? = null, val end: DialEnd? = null) {
    enum class Phase(val code: Int) { STARTED(0x01), OWNED(0x02), ANSWERED(0x04), END(0x05), REFUSED(0x7f) }
}

/** The number has not been dialled. */
enum class DialRefusal(val code: Int) { BUSY(0x01), UPDATING(0x02), NUMBER(0x03), NOT_IDLE(0x04), NOT_ACCEPTED(0x05) }

enum class DialEnd(val code: Int) {
    ENDED(0x00), CANCELLED(0x01), BUSY(0x02), NO_ANSWER(0x03), UNAVAILABLE(0x04), EXPIRED(0x05), UNPROVED(0x06), SOUND_TAKEN(0x07),
    UNCONFIRMED(0x08), NO_SOUND(0x09),
}

/** The `sid` and the bodies of the `dial_*` records. */
object DialWire {
    const val MAX_COUNTER = (1L shl 62) - 1
    private const val OUTGOING = 1L shl 62
    private val NUMBER = Regex("[+][1-9][0-9]{7,14}")

    /** [counter]: from 1 on each channel. */
    fun sid(counter: Long): Long {
        require(counter in 1..MAX_COUNTER) { "Invalid counter of a call" }
        return OUTGOING or counter
    }

    /** Whether it belongs to a call from the phone. All other calls have small numbers, so bit 62 tells them apart. */
    fun outgoing(sid: Long): Boolean = sid > OUTGOING
    fun counter(sid: Long): Long = sid and MAX_COUNTER

    fun canonical(number: String): Boolean = NUMBER.matches(number)

    fun number(canonical: String): ByteArray {
        require(canonical(canonical)) { "Not a canonical number" } // Never the number itself.
        return canonical.toByteArray(Charsets.US_ASCII)
    }

    /** Null for a combination that the protocol does not know. */
    fun state(body: ByteArray): DialState? {
        if (body.size != 6) return null
        val phase = DialState.Phase.entries.firstOrNull { it.code == body[0].toInt() } ?: return null
        val code = body[1].toInt() and 0xff
        val token = ByteBuffer.wrap(body, 2, 4).int
        return when (phase) {
            DialState.Phase.STARTED -> DialState(phase, 0).takeIf { code == 0 && token == 0 }
            DialState.Phase.OWNED, DialState.Phase.ANSWERED -> DialState(phase, token).takeIf { code == 0 && token != 0 }
            DialState.Phase.END -> DialEnd.entries.firstOrNull { it.code == code }?.let { DialState(phase, token, end = it) }
            DialState.Phase.REFUSED -> DialRefusal.entries.firstOrNull { it.code == code && token == 0 }?.let { DialState(phase, 0, refusal = it) }
        }
    }
}
