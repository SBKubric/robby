package com.sbkubric.robby.core.engine

import com.sbkubric.robby.core.log.Run

/** Immediate handoff only. Called under the engine's lock: never wait for I/O or retry. */
fun interface LiveActionPort {
    /** Check that [event] is still current and unclaimed. [run] is the stored fallback, not an event identifier. */
    fun tryStart(event: Event, run: Run): LiveStart
}

sealed interface LiveStart {
    /** The owner will update the same [Run.id] with the actual outcome. This is not a successful outcome yet. */
    data object Accepted : LiveStart

    /** Nothing started. [reason] goes straight to the activity log. */
    data class Rejected(val reason: String) : LiveStart
}