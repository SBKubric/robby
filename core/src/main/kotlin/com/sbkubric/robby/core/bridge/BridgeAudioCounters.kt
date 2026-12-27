package com.sbkubric.robby.core.bridge

import java.util.concurrent.atomic.AtomicInteger

/**
 * Where the sound of ONE bridge gets lost, as anonymous numbers for the activity log. Never keeps PCM,
 * numbers, addresses or dialog IDs. A new bridge gets a new instance, so a late frame of a finished
 * call cannot leak into the next one. Media threads only increment: no locks, no allocations.
 */
class BridgeAudioCounters {
    private class Flow {
        private val total = AtomicInteger()
        private val sound = AtomicInteger()

        fun add(pcm: ByteArray) {
            total.incrementAndGet()
            if (hasSound(pcm)) sound.incrementAndGet()
        }

        /** Reads in the reverse order of [add]: a concurrent frame never shows more sound than frames. */
        override fun toString(): String {
            val heard = sound.get()
            return "${total.get()}/$heard"
        }
    }

    private val fromModule = Flow()
    private val toModule = Flow()
    private val fromSip = Flow()
    private val toSip = Flow()
    private val late = AtomicInteger()
    private val crowdedOut = AtomicInteger()
    private val surplus = AtomicInteger()
    private val realigned = AtomicInteger()
    private val skipped = AtomicInteger()
    private val deepest = AtomicInteger()
    private val withheld = AtomicInteger()
    @Volatile private var window: Int? = null

    /** A frame of this call that passed every check of the channel. */
    fun frameFromModule(pcm: ByteArray) = fromModule.add(pcm)
    /** A frame that the channel accepted. */
    fun frameToModule(pcm: ByteArray) = toModule.add(pcm)
    /** A frame from the recipient, even if the module is too slow to take it. */
    fun frameFromSip(pcm: ByteArray) = fromSip.add(pcm)
    /** A frame handed to the SIP stack, including the silence that replaces missing module audio. */
    fun frameToSip(pcm: ByteArray) = toSip.add(pcm)
    /** A frame of the module that came after its turn. */
    fun frameLate() { late.incrementAndGet() }
    /** A frame of the module given up because newer ones needed its place. */
    fun frameCrowdedOut() { crowdedOut.incrementAndGet() }
    /** A frame of the module given up because sound has been waiting longer than it needs to. */
    fun frameSurplus() { surplus.incrementAndGet() }
    /** Playback towards SIP has started over from the frame that has just come. */
    fun playbackRealigned() { realigned.incrementAndGet() }
    /** Frames given up because the module had not confirmed the earlier ones. */
    fun framesSkipped(frames: Int) { skipped.addAndGet(frames) }
    /** Frames that the module has numbered and not sent: its window was closed, or it was too busy to send them in time. */
    fun framesWithheld(frames: Int) { withheld.addAndGet(frames) }
    /** The window of the channel, for both directions. */
    fun window(frames: Int) { window = frames }
    /** Frames on their way to the module right after a send; the largest number is kept. */
    fun framesInFlight(frames: Int) { deepest.accumulateAndGet(frames, ::maxOf) }

    /** In every pair the first number is the total and the second one is how many carried sound. */
    fun summary(seconds: Long): String = "Звук $seconds с. " + window?.let { "Окно $it. " }.orEmpty() +
        "Модуль→Robby $fromModule, пропущено ${withheld.get()}, опоздало ${late.get()}, сброшено ${crowdedOut.get()}, " +
        "убрано лишних ${surplus.get()}, подстроек ${realigned.get()}. " +
        "Robby→модуль $toModule, пропущено ${skipped.get()}, в пути до ${deepest.get()}. " +
        "SIP→Robby $fromSip. Robby→SIP $toSip."

    private companion object {
        /**
         * About -60 dBFS. A-law silence decodes to 8 rather than 0 and the noise of the quietest
         * G.711 steps stays within 32, while even quiet speech peaks in the hundreds.
         */
        const val SILENCE_PEAK = 32

        /** PCM16 little-endian. Stops at the first audible sample. */
        fun hasSound(pcm: ByteArray): Boolean {
            var i = 0
            while (i + 1 < pcm.size) {
                val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)
                if (sample > SILENCE_PEAK || sample < -SILENCE_PEAK) return true
                i += 2
            }
            return false
        }
    }
}
