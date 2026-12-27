package com.sbkubric.robby.core.applets

import com.sbkubric.robby.core.FakeCallWatchStore
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applet.CallState.IDLE
import com.sbkubric.robby.core.applet.CallState.OFFHOOK
import com.sbkubric.robby.core.applet.CallState.RINGING
import com.sbkubric.robby.core.engine.ContactNames
import com.sbkubric.robby.core.engine.Event
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallWatchTest {

    private val start = Instant.parse("2026-11-26T11:02:00Z")
    private val store = FakeCallWatchStore()
    private val contacts = ContactNames { number -> mapOf("+79161234567" to "Мама")[number] }

    private fun watch() = CallWatch(store, contacts)

    private var elapsed = 1200L

    private fun CallWatch.receive(state: CallState, number: String? = null) =
        receive(state, number, start, numberExpected = true) { elapsed }

    @Test
    fun `live incoming dates from the first ringing even when the number and processing are delayed`() = runBlocking {
        val watch = watch()
        val first = watch.receive(RINGING)
        elapsed += 500
        val withNumber = watch.receive(RINGING, "900")
        elapsed += 700
        assertTrue(first().isEmpty())
        val event = withNumber().single()
        assertEquals(CallApplet.INCOMING, event.triggerId)
        val call = assertNotNull(event.liveCall)
        assertEquals(1L, call.id)
        assertEquals(1200L, call.sinceMillis)
        assertTrue(watch.isCurrent(call))
    }

    @Test
    fun `hangup or local answer revokes at receipt and the same caller cannot revive the marker`() = runBlocking {
        val watch = watch()
        for (end in listOf(IDLE, OFFHOOK)) {
            val call = assertNotNull(watch.receive(RINGING, "900")().single().liveCall)
            val finish = watch.receive(end)
            assertFalse(watch.isCurrent(call))
            val events = finish()
            if (end == IDLE) {
                assertEquals(CallApplet.MISSED, events.single().triggerId)
                assertNull(events.single().liveCall)
            } else {
                assertTrue(events.isEmpty())
                watch.receive(IDLE)()
            }
            val next = assertNotNull(watch.receive(RINGING, "900")().single().liveCall)
            assertTrue(next.id > call.id)
            assertFalse(watch.isCurrent(call))
            assertTrue(watch.isCurrent(next))
            watch.receive(IDLE)()
        }
    }

    @Test
    fun `an answer and a new ring during contact lookup leave the delayed incoming without a marker`() = runBlocking {
        val lookup = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val watch = CallWatch(store) {
            lookup.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            "Мама"
        }
        val first = watch.receive(RINGING, "900")
        val delayed = async(Dispatchers.IO) { first().single() }
        assertTrue(lookup.await(5, TimeUnit.SECONDS))
        val answer = watch.receive(OFFHOOK)
        val idle = watch.receive(IDLE)
        elapsed += 1000
        val next = watch.receive(RINGING, "900")
        resume.countDown()
        val event = delayed.await()
        assertEquals(CallApplet.INCOMING, event.triggerId)
        assertEquals("Мама", event.values[CallApplet.CONTACT])
        assertNull(event.liveCall)
        assertTrue(answer().isEmpty())
        assertTrue(idle().isEmpty())
        val call = assertNotNull(next().single().liveCall)
        assertEquals(elapsed, call.sinceMillis)
        assertTrue(watch.isCurrent(call))
    }

    @Test
    fun `only ringing from idle is live, not call waiting or incoming reported at the end`() = runBlocking {
        val watch = watch()
        watch.receive(OFFHOOK)()
        watch.receive(RINGING)()
        val waiting = watch.receive(RINGING, "900")().single()
        assertEquals(CallApplet.INCOMING, waiting.triggerId)
        assertNull(waiting.liveCall)
        watch.receive(IDLE)()
        for (end in listOf(IDLE, OFFHOOK)) {
            watch.receive(RINGING)()
            val late = watch.receive(end)()
            assertEquals(CallApplet.INCOMING, late.first().triggerId)
            assertTrue(late.all { it.liveCall == null })
        }
    }

    @Test
    fun `neither a restored nor a stale ringing record grants a live marker when the number arrives`() = runBlocking {
        for (age in listOf(1L, CallWatch.RINGING_LIMIT.seconds + 1)) {
            watch().onReading(RINGING, null, start.minusSeconds(age), numberExpected = true)
            val restarted = watch()
            restarted.receive(RINGING)()
            val event = restarted.receive(RINGING, "900")().single()
            assertEquals(CallApplet.INCOMING, event.triggerId)
            assertNull(event.liveCall)
            assertEquals(CallApplet.MISSED, restarted.receive(IDLE)().single().triggerId)
            assertNotNull(restarted.receive(RINGING, "900")().single().liveCall)
            restarted.receive(IDLE)()
        }
    }

    @Test
    fun `a lost end broadcast cannot keep a marker live past the monotonic ringing limit`() = runBlocking {
        val watch = watch()
        val call = assertNotNull(watch.receive(RINGING, "900")().single().liveCall)
        elapsed += CallWatch.RINGING_LIMIT.toMillis() + 1
        assertFalse(watch.isCurrent(call))
        watch.receive(IDLE)()
        watch.receive(RINGING)()
        val delayed = watch.receive(RINGING, "900")
        elapsed += CallWatch.RINGING_LIMIT.toMillis() + 1
        val event = delayed().single()
        assertEquals(CallApplet.INCOMING, event.triggerId)
        assertNull(event.liveCall)
    }

    @Test
    fun `hangup while saving the ringing keeps both events but neither is live`() = runBlocking {
        lateinit var watch: CallWatch
        lateinit var finish: suspend () -> List<Event>
        val slowStore = object : CallWatchStore by store {
            override fun save(ringing: CallWatch.Ringing?) {
                if (ringing != null) finish = watch.receive(IDLE)
                store.save(ringing)
            }
        }
        watch = CallWatch(slowStore, contacts)
        val events = watch.receive(RINGING, "900")() + finish()
        assertEquals(listOf(CallApplet.INCOMING, CallApplet.MISSED), events.map { it.triggerId })
        assertTrue(events.all { it.liveCall == null })
    }

    /** A broadcast: the state, the number it carries (`null`: none) and its time in seconds after [start]. */
    private data class Reading(val state: CallState, val number: String? = null, val second: Long = 0)

    /**
     * Feeds the readings in order and returns what each one reported, as `trigger number contact` (`-` for an empty value).
     * [numberExpected]: Robby may read numbers, so a broadcast with the number follows the one without.
     */
    private fun CallWatch.feed(vararg readings: Reading, numberExpected: Boolean = true): List<List<String>> = runBlocking {
        readings.map { reading ->
            onReading(reading.state, reading.number, start.plusSeconds(reading.second), numberExpected).map { event ->
                assertEquals(start.plusSeconds(reading.second), event.time)
                listOf(event.triggerId, event.values.getValue(CallApplet.NUMBER), event.values.getValue(CallApplet.CONTACT))
                    .joinToString(" ") { it.ifEmpty { "-" } }
            }
        }
    }

    @Test
    fun `ringing that ends without an answer is reported as incoming and then as missed, with the number and the contact`() {
        assertEquals(
            listOf(listOf("call.incoming +79161234567 Мама"), listOf("call.missed +79161234567 Мама")),
            watch().feed(Reading(RINGING, "+79161234567"), Reading(IDLE, second = 20)),
        )
    }

    @Test
    fun `answered call is reported only as incoming`() {
        assertEquals(
            listOf(listOf("call.incoming +79161234567 Мама"), emptyList(), emptyList()),
            watch().feed(Reading(RINGING, "+79161234567"), Reading(OFFHOOK, second = 5), Reading(IDLE, second = 300)),
        )
    }

    @Test
    fun `when Robby may read numbers, incoming waits for the broadcast with the number and duplicates are ignored`() {
        assertEquals(
            listOf(emptyList(), listOf("call.incoming +79161234567 Мама"), listOf("call.missed +79161234567 Мама"), emptyList()),
            watch().feed(Reading(RINGING), Reading(RINGING, "+79161234567"), Reading(IDLE, second = 20), Reading(IDLE, second = 20)),
        )
    }

    @Test
    fun `when Robby may not read numbers, the broadcast without a number is reported at once`() {
        assertEquals(
            listOf(listOf("call.incoming - -"), listOf("call.missed - -")),
            watch().feed(Reading(RINGING), Reading(IDLE, second = 20), numberExpected = false),
        )
    }

    @Test
    fun `when the number never comes, incoming is reported without it as the ringing ends, answered or not`() {
        assertEquals(
            listOf(emptyList(), emptyList(), listOf("call.incoming - -", "call.missed - -"), emptyList()),
            watch().feed(Reading(RINGING), Reading(RINGING), Reading(IDLE, second = 20), Reading(IDLE, second = 20)),
        )
        assertEquals(
            listOf(emptyList(), listOf("call.incoming - -"), emptyList()),
            watch().feed(Reading(RINGING), Reading(OFFHOOK, second = 5), Reading(IDLE, second = 60)),
        )
    }

    @Test
    fun `after a restart the ringing remembered from before is still missed`() {
        watch().feed(Reading(RINGING), Reading(RINGING, "+79161234567"))

        // The process died while it rang; the system started it again for the end of the call.
        assertEquals(listOf(listOf("call.missed +79161234567 Мама")), watch().feed(Reading(IDLE, second = 4 * 60)))
    }

    @Test
    fun `ringing remembered for longer than the limit is stale, e g from before a reboot, and is forgotten`() {
        val limit = CallWatch.RINGING_LIMIT.seconds
        watch().feed(Reading(RINGING, "+79161234567"))
        assertEquals(listOf(emptyList<String>()), watch().feed(Reading(IDLE, second = limit + 1)))

        watch().feed(Reading(RINGING, "+79161234567"))
        assertEquals(
            listOf(listOf("call.incoming 900 -"), listOf("call.missed 900 -")),
            watch().feed(Reading(RINGING, "900", second = limit + 1), Reading(IDLE, second = limit + 30)),
        )
    }

    @Test
    fun `broadcast with the number may come first, the one without it is then a duplicate`() {
        assertEquals(
            listOf(listOf("call.incoming +79161234567 Мама"), emptyList(), listOf("call.missed +79161234567 Мама"), emptyList()),
            watch().feed(Reading(RINGING, "+79161234567"), Reading(RINGING), Reading(IDLE, second = 20), Reading(IDLE, second = 20)),
        )
    }

    @Test
    fun `withheld number comes as an empty number and is not waited for`() {
        assertEquals(
            listOf(emptyList(), listOf("call.incoming - -"), listOf("call.missed - -")),
            watch().feed(Reading(RINGING), Reading(RINGING, ""), Reading(IDLE, second = 20)),
        )
    }

    @Test
    fun `stale ringing is cleared from the store`() {
        watch().feed(Reading(RINGING, "+79161234567"))
        watch().feed(Reading(IDLE, second = CallWatch.RINGING_LIMIT.seconds + 1))

        assertEquals(null, store.ringing)
    }

    @Test
    fun `outgoing call reports nothing`() {
        assertEquals(listOf(emptyList<String>(), emptyList()), watch().feed(Reading(OFFHOOK), Reading(IDLE, second = 60)))
    }

    @Test
    fun `call waiting during a call is incoming, and missed only if the phone goes idle without taking it`() {
        // Answered or rejected while the first call goes on: Android tells neither apart, so it is not missed.
        assertEquals(
            listOf(emptyList(), listOf("call.incoming 900 -"), emptyList(), emptyList()),
            watch().feed(Reading(OFFHOOK), Reading(RINGING, "900", second = 30), Reading(OFFHOOK, second = 40), Reading(IDLE, second = 90)),
        )
        // The first call ended and the waiting one stopped ringing unanswered.
        assertEquals(
            listOf(emptyList(), listOf("call.incoming 900 -"), listOf("call.missed 900 -")),
            watch().feed(Reading(OFFHOOK), Reading(RINGING, "900", second = 30), Reading(IDLE, second = 50)),
        )
    }
}
