package com.sbkubric.robby.applets

import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applets.BuiltInApplets
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.applets.SipApplet
import com.sbkubric.robby.core.engine.ActionPerformer
import com.sbkubric.robby.core.engine.ActionResult
import com.sbkubric.robby.core.engine.ConnectorHealth
import com.sbkubric.robby.core.engine.DeliverRuns
import com.sbkubric.robby.core.engine.Event
import com.sbkubric.robby.core.engine.HandleEvent
import com.sbkubric.robby.core.log.ActivityLog
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.ScenarioRepository
import com.sbkubric.robby.core.scenario.Trigger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a source of events hands them to the engine: the runs are recorded, and delivery, which sleeps until somebody
 * wakes it, is woken if any of them is to be performed. The number is a fixture nobody can own.
 */
class EventBroadcastsTest {
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneId.of("Europe/Moscow"))
    private val catalog = AppletCatalog(BuiltInApplets.catalog.applets + SipApplet.applet + ExternalModuleApplet.applet)

    private class Log : ActivityLog {
        val rows = MutableStateFlow(emptyList<Run>())
        override suspend fun add(run: Run): Run = run.copy(id = rows.value.size + 1L).also { rows.value += it }
        override suspend fun update(run: Run) { rows.value = rows.value.map { if (it.id == run.id) run else it } }
        override suspend fun pending(): List<Run> = rows.value.filter { it.status == RunStatus.PENDING }
        override fun observeRecent(): Flow<List<Run>> = rows
        override fun observeLastRuns(): Flow<Map<String, Run>> = error("Not asked for")
        override suspend fun lastExecuted(scenarioId: String): Run? = null
        override suspend fun prune(olderThan: Instant, keepNewest: Int) = Unit
    }

    private class Scenarios(vararg items: Scenario) : ScenarioRepository {
        private val items = MutableStateFlow(items.toList())
        override fun observeAll(): Flow<List<Scenario>> = items
        override suspend fun all(): List<Scenario> = items.value
        override suspend fun get(id: String): Scenario? = items.value.firstOrNull { it.id == id }
        override suspend fun save(scenario: Scenario) = error("Not asked for")
        override suspend fun delete(id: String) = error("Not asked for")
        override suspend fun replaceAll(scenarios: List<Scenario>) = error("Not asked for")
    }

    private val health = object : ConnectorHealth {
        override fun brokenReason(connectorId: String): String? = null
        override suspend fun markBroken(connectorId: String, reason: String) = Unit
    }

    private val sip = Event("sip.incoming", mapOf("sip.caller" to "office", "sip.number" to "+73000000000"), now)
    private val tell = Scenario(
        "tell", "Сказать", trigger = Trigger("sip.incoming"),
        actions = listOf(Action("system.notify", mapOf("title" to "Звонок", "text" to "{sip.caller} звонит"))),
    )

    @Test
    fun `an ordinary scenario of an incoming SIP call is delivered with no other signal`() = runBlocking {
        val log = Log()
        val scenarios = Scenarios(tell)
        val shown = Channel<Map<String, String>>(Channel.UNLIMITED)
        val notify = ActionPerformer { params, _ -> ActionResult.Done().also { shown.trySend(params) } }
        val deliver = DeliverRuns(log, scenarios, catalog, mapOf("system.notify" to notify), health, clock)
        val handle = HandleEvent(scenarios, catalog, log, { "Pixel" }, { null }, { null }, clock)
        // Delivery as the service runs it: it sleeps until it is woken, and nobody but the source of the event is here to wake it.
        val signals = Channel<Unit>(Channel.CONFLATED)
        val loop = launch { for (signal in signals) deliver() }
        try {
            val runs = runEvents(listOf(sip), handle::invoke) { signals.trySend(Unit) }

            assertEquals(listOf("tell" to RunStatus.PENDING), runs.map { it.scenarioId to it.status }, "The bridge is given the runs")
            assertEquals("office звонит", withTimeoutOrNull(3_000) { shown.receive() }?.get("text"))
            val settled = withTimeout(3_000) { log.rows.first { it.single().status != RunStatus.PENDING } }
            assertEquals(RunStatus.DONE, settled.single().status)
        } finally {
            loop.cancel()
        }
    }

    @Test
    fun `runs that need no delivery wake nobody`() = runBlocking {
        var woken = 0
        val log = Log()
        val nobody = HandleEvent(Scenarios(), catalog, log, { "Pixel" }, { null }, { null }, clock)
        assertEquals(emptyList(), runEvents(listOf(sip), nobody::invoke) { woken++ })

        val dial = tell.copy(id = "reverse", actions = listOf(Action("module.dial", mapOf("number" to "{sip.number}"))))
        val live = HandleEvent(Scenarios(dial), catalog, log, { "Pixel" }, { null }, { null }, clock)
        val guard = runEvents(listOf(sip), live::invoke) { woken++ }.single()
        assertTrue(guard.status != RunStatus.PENDING, "A call is never left for delivery")
        assertEquals(0, woken)

        val both = runEvents(listOf(sip, sip), HandleEvent(Scenarios(tell), catalog, log, { "Pixel" }, { null }, { null }, clock)::invoke) { woken++ }
        assertEquals(2, both.size)
        assertEquals(1, woken, "Once for all the events of one broadcast")
    }

    @Test
    fun `the incoming SIP call goes to the engine the way every other event does`() {
        val container = File("src/main/kotlin/com/sbkubric/robby/AppContainer.kt").readText()
        assertTrue("handleSipEvent = { event: Event -> runEvents(listOf(event)) }" in container)
        assertNull(Regex("""handleSipEvent = \{[^}]*handleEvent\(""").find(container), "Not past the waking of delivery")
    }
}
