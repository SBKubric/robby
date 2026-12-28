package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/** A call that waits for the module's ring. The time in which the module decides about an update is not its own. */
internal class LineWait(private val updates: FirmwareUpdate, private val run: Long, now: Long) {
    private var until = now + RING_MS

    fun turn(now: Long): Turn = updates.bridge(run).also { if (it == Turn.WAIT) until = now + RING_MS }
    fun over(now: Long): Boolean = now >= until

    private companion object {
        const val RING_MS = 1_500L
    }
}

/** One bridge's part in the module's updates: they begin only while it serves, and it sees the last one off. */
internal class BridgeUpdates(
    private val updates: FirmwareUpdate, private val view: StateFlow<FirmwareUpdate.View>, private val configured: () -> Boolean,
) {
    @Volatile private var serving = false
    @Volatile private var retired = false

    /** Not before the owner can [retire] it. */
    @Synchronized
    fun start() {
        if (serving || retired) return
        serving = true
        updates.serving(true)
    }

    /** For the writer's last question. Neither waits nor takes a lock. */
    fun mayBegin(): Boolean = serving && !retired && configured()

    /** From the return on no update begins. One that the module may already have accepted goes on: see [awaitTransfer]. */
    fun retire() {
        retired = true
        synchronized(this) {
            if (serving) updates.serving(false)
            serving = false
        }
    }

    /** After [retire]: until the module needs the channel no longer. The update's own deadlines limit it. */
    suspend fun awaitTransfer() {
        if (updates.transferring()) view.first { !it.transferring }
    }
}

/** The scenario's own row for a call that an update or a call from the phone has kept from the bridge; there is no second one. */
internal fun notServed(run: Run, why: String = FirmwareUpdate.SUPPRESSED): Run = run.copy(status = RunStatus.SKIPPED, message = why)

/** The module goes away and comes back during an update: that is no problem to report. A channel that does not close is. */
internal fun callStatus(sipReady: Boolean, moduleReady: Boolean, problem: ModuleClosure?, firmware: FirmwareUpdate.View) = CallStatus(
    sipReady = sipReady, moduleReady = moduleReady,
    moduleProblem = problem?.takeUnless { firmware.updating && it != ModuleClosure.NOT_RELEASED },
    updating = firmware.updating, unavailable = firmware.unavailable,
)
