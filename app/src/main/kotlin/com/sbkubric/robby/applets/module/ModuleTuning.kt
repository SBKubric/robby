package com.sbkubric.robby.applets.module

/** What a build may change about the module's channel. */
interface ModuleTuning {
    /** Unconfirmed frames of sound allowed in either direction, 6 to 12. Asked for each channel that opens. */
    val window: Int get() = 9

    /** PCM16 little-endian on its way to the GSM caller. */
    fun toGsm(pcm: ByteArray): ByteArray = pcm

    object Standard : ModuleTuning
}
