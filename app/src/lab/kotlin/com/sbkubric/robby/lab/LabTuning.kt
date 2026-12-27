package com.sbkubric.robby.lab

import com.sbkubric.robby.applets.module.ModuleTuning
import com.sbkubric.robby.core.module.ModuleChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.pow
import kotlin.math.roundToInt

/** What the lab build changes about the bridge's sound. Kept apart from the call settings and never exported with them. */
internal class LabTuning(private val store: Store) : ModuleTuning {
    interface Store {
        fun read(name: String): Int?
        fun write(name: String, value: Int)
    }

    /** [boost] in decibels. */
    data class Choice(val window: Int, val boost: Int)

    private val state = MutableStateFlow(
        Choice(
            window = store.read(WINDOW)?.takeIf { it in WINDOWS } ?: ModuleTuning.Standard.window,
            boost = store.read(BOOST)?.takeIf { it in BOOSTS } ?: 0,
        ),
    )
    val chosen: StateFlow<Choice> = state.asStateFlow()

    override val window: Int get() = state.value.window
    val boost: Int get() = state.value.boost

    fun setWindow(frames: Int) {
        if (frames !in WINDOWS) return
        state.value = state.value.copy(window = frames)
        store.write(WINDOW, frames)
    }

    fun setBoost(decibels: Int) {
        state.value = state.value.copy(boost = decibels)
        store.write(BOOST, decibels)
    }

    override fun toGsm(pcm: ByteArray): ByteArray {
        val decibels = boost
        if (decibels == 0) return pcm
        val factor = 10.0.pow(decibels / 20.0)
        val louder = ByteArray(pcm.size)
        for (i in pcm.indices step 2) {
            val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)
            val scaled = (sample * factor).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            louder[i] = scaled.toByte()
            louder[i + 1] = (scaled shr 8).toByte()
        }
        return louder
    }

    companion object {
        val WINDOWS = ModuleChannel.WINDOWS
        val BOOSTS = listOf(0, 3, 6, 9, 12)
        private const val WINDOW = "window"
        private const val BOOST = "boost"
    }
}
