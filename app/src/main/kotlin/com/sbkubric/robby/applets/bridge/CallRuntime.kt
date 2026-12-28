package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.bridge.ReverseOutcome
import com.sbkubric.robby.core.bridge.ReverseSession
import com.sbkubric.robby.core.engine.Event
import com.sbkubric.robby.core.engine.LiveActionPort
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

internal interface RunningBridge : LiveActionPort {
    fun cancel(scenarioId: String?)
    fun phoneIdle(atMillis: Long) = Unit
    /** Once, as soon as [retire] reaches the bridge, and never after it. Until then the bridge begins no update. */
    fun serve() = Unit
    /** At once and without waiting: the bridge begins nothing new. [close] follows. */
    fun retire() = Unit
    suspend fun close()
    /** After [close]: false while the module's only channel is still not free. */
    val released: StateFlow<Boolean> get() = alwaysReleased
}

private val alwaysReleased = MutableStateFlow(true)

/** A service lifetime owns at most one pair of adapters. Settings changes retire the entire pair. */
internal class CallRuntime(
    private val scope: CoroutineScope,
    private val settings: StateFlow<CallSettings?>,
    private val status: MutableStateFlow<CallStatus>,
    private val awakeAllowed: () -> Boolean = { true },
    /** The bridge starts although Android may put it to sleep. */
    private val onRestricted: () -> Unit = {},
    /** There will be no bridge until the app is restarted or the old channel closes after all. */
    private val onStuck: () -> Unit = {},
    private val open: suspend (CallSettings, (CallStatus) -> Unit) -> RunningBridge,
) : LiveActionPort {
    private var worker: Job? = null
    // A cancelled restart must not let the next worker bypass the original worker's drain.
    private val lifetime = Mutex()
    private val unreleased = mutableListOf<RunningBridge>() // Closed, but their channel is not free yet. Under [lifetime].
    // hold() and resume() take turns: neither may act on a bridge that the other one has only half dealt with.
    private val transitions = Mutex()
    private var generation = 0L
    @Volatile private var active: Pair<CallSettings, RunningBridge>? = null
    private val lastPhoneIdle = AtomicLong(Long.MIN_VALUE)

    /** A receiver updates the boundary without a service lock or any module I/O. */
    fun phoneIdle(atMillis: Long) {
        val latest = lastPhoneIdle.accumulateAndGet(atMillis, ::maxOf)
        active?.second?.phoneIdle(latest)
    }

    // The service wants the bridge / something else needs the module's only channel. Not persisted.
    private var wanted = false
    private var heldBy: String? = null
    private var stuckTold = false // Until a module is ready again.

    /**
     * Takes the module away from the bridge until [resume], whatever the service or the settings do meanwhile; the
     * status gives the [reason].
     * Returns once the running pair is closed. False: the module's channel is still not free, so it must not be used;
     * [resume] is due all the same. The saved settings stay as they are.
     */
    suspend fun hold(reason: String): Boolean = transitions.withLock {
        synchronized(this) {
            heldBy = reason
            retire()
        }
        lifetime.withLock {
            unreleased.removeAll { it.released.value }
            unreleased.isEmpty()
        }
    }

    suspend fun resume() = transitions.withLock {
        synchronized(this) {
            heldBy = null
            status.value = CallStatus()
            if (wanted) start()
        }
    }

    @Synchronized
    fun start() {
        wanted = true
        if (heldBy != null || worker?.isActive == true) return
        val token = ++generation
        worker = scope.launch { lifetime.withLock { observeSettings(token) } }
    }

    private suspend fun observeSettings(token: Long) {
        settings.collectLatest { config ->
            synchronized(this@CallRuntime) { if (token == generation) status.value = CallStatus() }
            if (config?.enabled != true) return@collectLatest
            val publish = { next: CallStatus ->
                val tell = synchronized(this@CallRuntime) {
                    if (token == generation && settings.value === config) {
                        status.value = next.copy(batteryRestricted = !awakeAllowed())
                        val stuck = next.moduleProblem == ModuleClosure.NOT_RELEASED
                        (stuck && !stuckTold).also { stuckTold = stuck || stuckTold && !next.moduleReady }
                    } else false
                }
                if (tell) onStuck()
            }
            if (unreleased.any { !it.released.value }) {
                publish(CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED))
                // New settings, hold() and stop() cancel this wait and with it, if need be, the worker and its lock.
                unreleased.forEach { bridge -> bridge.released.first { it } }
            }
            unreleased.clear()
            publish(CallStatus())
            if (!awakeAllowed()) onRestricted()
            val connection = try {
                open(config, publish)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                publish(CallStatus(problem = "Не удалось запустить мост звонка. Проверьте настройки."))
                return@collectLatest
            }
            try {
                synchronized(this@CallRuntime) {
                    if (token == generation && settings.value === config) {
                        active = config to connection
                        connection.phoneIdle(lastPhoneIdle.get())
                        connection.serve()
                    }
                }
                awaitCancellation()
            } finally {
                synchronized(this@CallRuntime) {
                    if (active?.second === connection) active = null
                    if (token == generation) status.value = CallStatus()
                }
                withContext(NonCancellable) {
                    try {
                        connection.close()
                    } finally {
                        if (!connection.released.value) unreleased += connection
                    }
                }
            }
        }
    }

    @Synchronized
    override fun tryStart(event: Event, run: Run): LiveStart {
        val pair = active?.takeIf { it.first === settings.value } ?: return LiveStart.Rejected(
            event.liveSip?.let { ReverseSession.refusal(it, settings.value?.dialRules?.normalize(it.number), ReverseOutcome.OFF) }
                ?: "Мост звонка выключен или ещё не готов.",
        )
        return pair.second.tryStart(event, run)
    }

    @Synchronized
    fun cancel(scenarioId: String? = null) { active?.second?.cancel(scenarioId) }

    @Synchronized
    fun stop() {
        wanted = false
        retire()
    }

    private fun retire() {
        ++generation
        active?.second?.retire()
        active?.second?.cancel(null)
        active = null
        status.value = CallStatus(paused = heldBy)
        worker?.cancel()
    }
}
