package com.sbkubric.robby.applets.call

import android.os.SystemClock
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.CallWatch
import com.sbkubric.robby.core.applets.LiveCall
import com.sbkubric.robby.core.engine.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Hands the call state broadcasts to the [CallWatch] strictly in the order they arrived: one queue, one consumer.
 * A short call hung up by the caller brings RINGING and IDLE almost together; handled the other way round,
 * the missed call would be lost. The scenarios of the events run separately, like the battery's.
 */
class CallReadings(private val watch: CallWatch, scope: CoroutineScope) {

    private class Reading(
        val process: suspend () -> List<Event>,
        val events: CompletableDeferred<List<Event>> = CompletableDeferred(),
    )

    private val queue = Channel<Reading>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (reading in queue) {
                try {
                    reading.events.complete(reading.process())
                } catch (e: Exception) {
                    reading.events.completeExceptionally(e) // fails this broadcast only; the queue goes on
                }
            }
        }
    }

    /** Update liveness in `onReceive`, before queuing any contact or preferences work. */
    fun add(state: CallState, number: String?, time: Instant, numberExpected: Boolean): Deferred<List<Event>> {
        val reading = Reading(watch.receive(state, number, time, numberExpected) { SystemClock.elapsedRealtime() })
        queue.trySend(reading)
        return reading.events
    }

    /** For the service: still ringing in this process, not proof of GSM state over HFP. */
    fun isCurrent(call: LiveCall): Boolean = watch.isCurrent(call)
}
