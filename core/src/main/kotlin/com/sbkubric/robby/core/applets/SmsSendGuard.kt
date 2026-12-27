package com.sbkubric.robby.core.applets

import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Duration

/** What SMS sending remembers across a restart of the app: action keys and times (epoch millis), no number or text. */
@Serializable
data class SmsSendMemory(
    /** Sendings begun and not known to have failed: the key of the action of its run to the time it began. */
    val started: Map<String, Long> = emptyMap(),
    /** When each SMS counted by the limit was begun. */
    val counted: List<Long> = emptyList(),
)

/** Port: keeps the [SmsSendMemory] where it outlives the process. */
interface SmsSendStore {
    fun load(): SmsSendMemory

    /** Returns only when the memory is written for good; throws if it cannot be. */
    fun save(memory: SmsSendMemory)
}

/**
 * Decides whether an SMS may be handed to the phone, by two rules that outlive the process:
 *
 * - **Once.** One action of one run sends its SMS at most once. A sending is marked as begun before the phone gets
 *   it; the mark is taken off only when the SMS certainly did not go out ([notSent]). An action that finds its own
 *   mark was interrupted between the handing and the result, and must not send again: the SMS may be on its way.
 * - **Limit.** The whole app begins at most [MAX_MESSAGES] SMS within any [WINDOW]: a scenario «Входящее SMS →
 *   Отправить SMS» can answer itself or another server phone, and Android asks the user before a mass sending.
 *   A time from the future (the clock was set back) is counted until its own window passes.
 *
 * Known weaknesses:
 * - A mark lives for [MARK_LIFETIME], so a run left unfinished by a process that stayed down longer than that may
 *   send its SMS again.
 * - The window is counted by the system clock, so setting the clock forward frees the places sooner.
 */
class SmsSendGuard(private val store: SmsSendStore, private val clock: Clock) {

    enum class Decision {
        /** Marked as begun and counted: hand the SMS to the phone. */
        SEND,

        /** The limit is reached: nothing is marked. */
        OVER_LIMIT,

        /** This action has begun a sending before and nobody knows how it ended. */
        OUTCOME_UNKNOWN,
    }

    /** Called before the SMS of the action with this [key] is handed to the phone. */
    @Synchronized
    fun begin(key: String): Decision {
        val now = clock.millis()
        val memory = store.load()
        val started = memory.started.filterValues { it > now - MARK_LIFETIME.toMillis() }
        val counted = memory.counted.filter { it > now - WINDOW.toMillis() }
        val decision = when {
            key in started -> Decision.OUTCOME_UNKNOWN
            counted.size >= MAX_MESSAGES -> Decision.OVER_LIMIT
            else -> Decision.SEND
        }
        val next = if (decision == Decision.SEND) SmsSendMemory(started + (key to now), counted + now) else SmsSendMemory(started, counted)
        if (next != memory) store.save(next)
        return decision
    }

    /** The SMS of the action with this [key] certainly did not go out: it may be sent again, and its place is free. */
    @Synchronized
    fun notSent(key: String) {
        val memory = store.load()
        val begun = memory.started[key] ?: return
        store.save(SmsSendMemory(memory.started - key, memory.counted - begun))
    }

    companion object {
        /** The limit counts SMS, not their parts: a long SMS takes one place, however many parts it goes out in. */
        const val MAX_MESSAGES = 10
        val WINDOW: Duration = Duration.ofMinutes(10)

        /** A mark is dropped this long after its sending began; a run lives for 24 hours at most. */
        val MARK_LIFETIME: Duration = Duration.ofHours(48)
    }
}
