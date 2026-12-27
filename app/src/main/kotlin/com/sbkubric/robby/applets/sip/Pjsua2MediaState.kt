package com.sbkubric.robby.applets.sip

internal data class Pjsua2AudioStream(val index: Int, val slot: Int)

/** Use the settled native snapshot, not teardown callbacks for individual streams. */
internal class Pjsua2MediaState(private val graceNs: Long) {
    enum class Transition { NONE, READY, PAUSE, LOST }

    @Volatile var current: Pjsua2AudioStream? = null
        private set
    var advertised = false
        private set
    @Volatile var ended = false
        private set
    private var missingSince: Long? = null

    /** For any thread. The grace period keeps a call alive but is no reason to begin one. */
    val flows: Boolean get() = !ended && current != null

    /** The call is over, whatever is still reported about its streams. */
    fun end() { ended = true }

    fun update(next: Pjsua2AudioStream?, now: Long): Transition {
        current = next
        if (next != null) {
            missingSince = null
            if (advertised) return Transition.NONE
            advertised = true
            return Transition.READY
        }
        if (!advertised) return Transition.NONE
        val since = missingSince
        if (since == null) {
            missingSince = now
            return Transition.PAUSE
        }
        if (now - since < graceNs) return Transition.NONE
        advertised = false
        missingSince = null
        return Transition.LOST
    }
}
