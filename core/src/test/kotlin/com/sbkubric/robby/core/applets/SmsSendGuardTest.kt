package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.MutableClock
import com.sbkubric.robby.core.applets.SmsSendGuard.Decision
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What is left of SMS sending when the process dies: kept by the test as the phone would keep it. */
class FakeSmsSendStore : SmsSendStore {
    var memory = SmsSendMemory()

    /** The phone cannot write (e.g. no space left). */
    var broken = false

    override fun load(): SmsSendMemory = memory

    override fun save(memory: SmsSendMemory) {
        check(!broken) { "Не удалось сохранить отметку отправки SMS" }
        this.memory = memory
    }
}

/**
 * The whole app sends at most 10 SMS in any 10 minutes, and one action of one run sends its SMS at most once;
 * both outlive the process.
 */
class SmsSendGuardTest {

    private val clock = MutableClock(Instant.parse("2026-11-26T11:02:00Z"))
    private val store = FakeSmsSendStore()
    private var guard = SmsSendGuard(store, clock)
    private var runs = 0

    private fun pass(time: Duration) { clock.now = clock.now.plus(time) }

    /** The process dies and starts again: only the store is left. */
    private fun restart() { guard = SmsSendGuard(store, clock) }

    /** How many of [count] SMS in a row, each of a run of its own, may be sent. */
    private fun allowed(count: Int) = (1..count).count { guard.begin("run${++runs}.0") == Decision.SEND }

    @Test
    fun `limit is ten SMS in ten minutes, and a mark of a sending lives for 48 hours`() {
        assertEquals(10, SmsSendGuard.MAX_MESSAGES)
        assertEquals(Duration.ofMinutes(10), SmsSendGuard.WINDOW)
        assertEquals(Duration.ofHours(48), SmsSendGuard.MARK_LIFETIME)
    }

    @Test
    fun `ten SMS may be sent and the eleventh may not, however long it tries within the ten minutes`() {
        assertEquals(10, allowed(11))
        assertEquals(Decision.OVER_LIMIT, guard.begin("late.0"))

        pass(Duration.ofMinutes(9).plusSeconds(59))

        assertEquals(0, allowed(3))
    }

    @Test
    fun `place is free again ten minutes after its SMS, one by one`() {
        assertEquals(4, allowed(4))
        pass(Duration.ofMinutes(4))
        assertEquals(6, allowed(8))

        pass(Duration.ofMinutes(6))
        assertEquals(4, allowed(8), "only the first four are ten minutes old")

        pass(Duration.ofMinutes(4))
        assertEquals(6, allowed(8))
    }

    @Test
    fun `limit outlives a restart of the app`() {
        assertEquals(10, allowed(10))

        restart()
        assertEquals(0, allowed(1))

        pass(Duration.ofMinutes(10))
        restart()
        assertEquals(10, allowed(11))
    }

    @Test
    fun `clock set back does not open the limit - an SMS from the future is counted until its ten minutes pass`() {
        val sentAt = clock.now
        assertEquals(10, allowed(10))

        clock.now = sentAt.minus(Duration.ofDays(1))
        assertEquals(0, allowed(1))

        clock.now = sentAt.plus(Duration.ofMinutes(9).plusSeconds(59))
        assertEquals(0, allowed(1))

        pass(Duration.ofSeconds(1))
        assertEquals(10, allowed(11))
    }

    @Test
    fun `sending that was begun is not begun again, after a restart either, and takes no second place`() {
        assertEquals(Decision.SEND, guard.begin("7.0"))

        assertEquals(Decision.OUTCOME_UNKNOWN, guard.begin("7.0"))
        restart()
        assertEquals(Decision.OUTCOME_UNKNOWN, guard.begin("7.0"))

        assertEquals(Decision.SEND, guard.begin("7.1"), "another action of the same run sends its own SMS")
        assertEquals(8, allowed(9))
    }

    @Test
    fun `sending that certainly did not go out may be begun again, and its place is free meanwhile`() {
        assertEquals(9, allowed(9))
        assertEquals(Decision.SEND, guard.begin("7.0"))
        assertEquals(0, allowed(1))

        guard.notSent("7.0")
        restart()

        assertEquals(Decision.SEND, guard.begin("7.0"))
        assertEquals(0, allowed(1))
    }

    @Test
    fun `mark holds only the key and the time, and is dropped 48 hours later`() {
        val begun = clock.now.toEpochMilli()
        guard.begin("7.0")

        assertEquals(SmsSendMemory(started = mapOf("7.0" to begun), counted = listOf(begun)), store.memory)

        pass(Duration.ofHours(47).plusMinutes(59))
        guard.begin("8.0")
        assertEquals(setOf("7.0", "8.0"), store.memory.started.keys)
        assertEquals(Decision.OUTCOME_UNKNOWN, guard.begin("7.0"))

        pass(Duration.ofMinutes(1))
        guard.begin("9.0")
        assertEquals(setOf("8.0", "9.0"), store.memory.started.keys)
    }

    @Test
    fun `SMS over the limit leaves no mark`() {
        assertEquals(10, allowed(10))

        assertEquals(Decision.OVER_LIMIT, guard.begin("7.0"))

        assertEquals(false, "7.0" in store.memory.started)
        assertEquals(10, store.memory.counted.size)
    }

    @Test
    fun `sending is not begun when the mark cannot be saved`() {
        store.broken = true

        assertFailsWith<IllegalStateException> { guard.begin("7.0") }
    }
}
