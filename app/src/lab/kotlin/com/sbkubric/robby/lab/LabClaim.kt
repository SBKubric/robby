package com.sbkubric.robby.lab

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Keeps the bridge away from the module while anyone (the stand's screen, a series) needs it. In memory only. */
internal class LabClaim(
    scope: CoroutineScope, hold: suspend () -> Boolean, resume: suspend () -> Unit,
    /** Once for every time the bridge is held. */
    onHeld: () -> Unit = {},
) {
    private val owners = MutableStateFlow(emptySet<Any>())
    private val answer = MutableStateFlow<Boolean?>(null)

    /** True: the bridge has closed its channel and will not open another one. False: it could not. Null: not known yet. */
    val granted: StateFlow<Boolean?> = answer.asStateFlow()

    init {
        scope.launch {
            owners.map { it.isNotEmpty() }.distinctUntilChanged().dropWhile { !it }.collect { needed ->
                if (needed) {
                    onHeld()
                    answer.value = hold()
                } else {
                    answer.value = null
                    resume()
                }
            }
        }
    }

    fun take(owner: Any) = owners.update { it + owner }
    fun release(owner: Any) = owners.update { it - owner }
    suspend fun await(): Boolean = answer.filterNotNull().first()
}

/**
 * The stand's screen. Without it the bridge gets the module back, and a series is stopped first. [covered]: the screen is
 * gone although nobody has left it, being dark or behind the very call that the series waits for.
 */
internal class LabPresence(private val claim: LabClaim, private val covered: () -> Boolean, private val stopSeries: () -> Unit) {
    fun enter(screen: Any) = claim.take(screen)
    fun leave(screen: Any) {
        claim.release(screen)
        if (!covered()) stopSeries()
    }
}
