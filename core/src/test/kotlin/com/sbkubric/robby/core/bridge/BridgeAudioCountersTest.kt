package com.sbkubric.robby.core.bridge

import kotlin.test.Test
import kotlin.test.assertEquals

class BridgeAudioCountersTest {
    private val counters = BridgeAudioCounters()

    /** One frame of PCM16 LE silence except for its last sample. */
    private fun frame(sample: Int) = ByteArray(320).also {
        it[318] = sample.toByte()
        it[319] = (sample shr 8).toByte()
    }

    @Test
    fun `each direction has its own numbers and the module's leg adds skips and the deepest window`() {
        repeat(6) { counters.frameFromModule(frame(if (it < 1) 1_000 else 0)) }
        repeat(9) { counters.frameToModule(frame(if (it < 2) 1_000 else 0)) }
        repeat(8) { counters.frameFromSip(frame(if (it < 3) 1_000 else 0)) }
        repeat(5) { counters.frameToSip(frame(if (it < 4) 1_000 else 0)) }
        repeat(3) { counters.frameLate() }
        repeat(2) { counters.frameCrowdedOut() }
        repeat(4) { counters.frameSurplus() }
        counters.playbackRealigned()
        repeat(2) { counters.framesSkipped(2) }
        for (frames in listOf(1, 5, 3)) counters.framesInFlight(frames)
        for (frames in listOf(7, 1)) counters.framesWithheld(frames)
        counters.window(9)
        assertEquals(
            "Звук 18 с. Окно 9. Модуль→Robby 6/1, пропущено 8, опоздало 3, сброшено 2, убрано лишних 4, подстроек 1. Robby→модуль 9/2, пропущено 4, в пути до 5. SIP→Robby 8/3. Robby→SIP 5/4.",
            counters.summary(18),
        )
    }

    @Test
    fun `codec idle noise of either sign is silence and anything louder is sound`() {
        // A-law has no zero: its two quietest levels decode to 8 and 24.
        for (quiet in listOf(0, 8, -8, 24, -24, 32, -32)) counters.frameFromSip(frame(quiet))
        for (loud in listOf(33, -33, 256, -256, 32_767, -32_768)) counters.frameToSip(frame(loud))
        assertEquals(
            "Звук 0 с. Модуль→Robby 0/0, пропущено 0, опоздало 0, сброшено 0, убрано лишних 0, подстроек 0. Robby→модуль 0/0, пропущено 0, в пути до 0. SIP→Robby 7/0. Robby→SIP 6/6.",
            counters.summary(0),
        )
    }
}
