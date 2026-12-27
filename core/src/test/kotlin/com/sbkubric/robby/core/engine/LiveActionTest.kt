package com.sbkubric.robby.core.engine

import com.sbkubric.robby.core.FakeActivityLog
import com.sbkubric.robby.core.FakeConnectorHealth
import com.sbkubric.robby.core.FakeScenarioRepository
import com.sbkubric.robby.core.MutableClock
import com.sbkubric.robby.core.applet.ActionSpec
import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applet.ParamKind
import com.sbkubric.robby.core.applet.ParamSpec
import com.sbkubric.robby.core.applets.BuiltInApplets
import com.sbkubric.robby.core.log.ActivityLog
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunReason
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Condition
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.ScenarioDraft
import com.sbkubric.robby.core.scenario.ScenarioProblem
import com.sbkubric.robby.core.scenario.ScenarioValidator
import com.sbkubric.robby.core.scenario.Trigger
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LiveActionTest {
    private val spec = ActionSpec(
        "example.live", "Сразу", listOf(ParamSpec("text", "Текст", ParamKind.TEMPLATE)), liveTriggerId = "sms.in",
    )
    private val catalog = AppletCatalog(BuiltInApplets.catalog.applets + Applet("example", "Пример", actions = listOf(spec)))
    private val validator = ScenarioValidator(catalog)
    private val live = Action(spec.id, mapOf("text" to "{device}"))
    private val ordinary = Action("telegram.send", mapOf("text" to "Сообщение"))
    private val scenario = Scenario("one", "Сразу", trigger = Trigger("sms.in"), actions = listOf(live))
    private val clock = MutableClock(Instant.parse("2026-12-01T10:00:00Z"))
    private val log = FakeActivityLog()
    private val event = Event("sms.in", mapOf("sms.sender" to "900"), clock.now)

    private fun engine(vararg scenarios: Scenario, port: LiveActionPort) = HandleEvent(
        FakeScenarioRepository(*scenarios), catalog, log, { "Pixel" }, { null }, { null }, clock, port,
    )

    @Test
    fun `disable or delete even with immediate recreation invalidates an offer already read by the engine`() = runBlocking {
        val repository = LiveScenarios(FakeScenarioRepository(scenario)) { }
        var offers = 0
        var mutation: suspend () -> Unit = {}
        val interrupted = object : ActivityLog by log {
            override suspend fun add(run: Run): Run = log.add(run).also { mutation() }
        }
        val handle = HandleEvent(repository, catalog, interrupted, { "Pixel" }, { null }, { null }, clock,
            LiveActionPort { _, _ -> offers++; LiveStart.Accepted })
        mutation = { repository.save(scenario.copy(enabled = false)); repository.save(scenario) }
        assertEquals(RunStatus.CANCELLED, handle(event).single().status)
        mutation = { repository.delete(scenario.id); repository.save(scenario) }
        assertEquals(RunStatus.CANCELLED, handle(event).single().status)
        mutation = { repository.replaceAll(listOf(scenario)) }
        assertEquals(RunStatus.CANCELLED, handle(event).single().status)
        assertEquals(0, offers)
        mutation = {}
        handle(event)
        assertEquals(1, offers)
    }

    @Test
    fun `acceptance hands off the original event and stored guard without claiming success`() = runBlocking {
        val offered = mutableListOf<Run>()
        val handle = engine(scenario) { original, run ->
            assertSame(event, original)
            assertTrue(run.id > 0)
            assertEquals(run, log.get(run.id))
            assertEquals(RunStatus.FAILED, run.status)
            assertTrue(run.message.orEmpty().contains("прерван"))
            assertEquals(listOf(RunAction(spec.id, mapOf("text" to "Pixel"))), run.actions)
            offered += run
            LiveStart.Accepted
        }

        val recorded = handle(event).single()
        assertEquals(recorded, offered.single())
        assertEquals(recorded, log.runs.value.single())
        assertTrue(log.pending().isEmpty())
    }

    @Test
    fun `only the lowest eligible id gets one offer even on refusal and losers do not start a pause`() = runBlocking {
        val offered = mutableListOf<Run>()
        val queued = scenario.copy(actions = listOf(ordinary))
        val handle = engine(
            queued.copy(id = "z"),
            scenario.copy(id = "e", cooldownMinutes = 15, actions = listOf(Action(spec.id, mapOf("text" to "Другой")))),
            scenario.copy(id = "a", trigger = Trigger("sms.in", mapOf("sender" to "901"))),
            scenario.copy(id = "b", conditions = listOf(Condition("battery.charging"))),
            queued.copy(id = "x"),
            scenario.copy(id = "d", cooldownMinutes = 15),
            scenario.copy(id = "c", cooldownMinutes = 15),
        ) { _, run ->
            offered += run
            LiveStart.Rejected("Занято")
        }
        log.add(Run("c", "Ранее", clock.now.minusSeconds(30), RunStatus.DONE, null))

        val runs = handle(event).associateBy { it.scenarioId }
        assertEquals("d", offered.single().scenarioId)
        assertEquals(listOf(RunAction(spec.id, mapOf("text" to "Pixel"))), offered.single().actions)
        assertEquals(offered.single().copy(message = "Занято"), log.lastExecuted("d"))
        assertNull(runs["a"])
        assertEquals(RunReason.CONDITION_NOT_MET, runs.getValue("b").reason)
        assertEquals(RunReason.COOLDOWN, runs.getValue("c").reason)
        assertEquals(RunStatus.SKIPPED, runs.getValue("e").status)
        assertNull(log.lastExecuted("e"))
        assertEquals(listOf("z", "x"), log.pending().map { it.scenarioId })
    }

    @Test
    fun `invalid enabled live scenarios bypassing save are neither offered nor queued`() = runBlocking {
        val handle = engine(
            scenario.copy(id = "a", actions = listOf(ordinary, live)),
            scenario.copy(id = "b", trigger = Trigger("battery.plugged")),
        ) { _, _ -> throw AssertionError("Unexpected handoff") }

        assertEquals(RunStatus.SKIPPED, handle(event).single().status)
        assertEquals(RunStatus.SKIPPED, handle(event.copy(triggerId = "battery.plugged")).single().status)
        assertTrue(log.pending().isEmpty())
    }

    @Test
    fun `a throwing port leaves the guard in place and does not block ordinary actions`() = runBlocking {
        val handle = engine(scenario, scenario.copy(id = "other", actions = listOf(ordinary))) { _, _ ->
            error("private details")
        }

        val runs = handle(event).associateBy { it.scenarioId }
        val failed = runs.getValue(scenario.id)
        assertEquals(RunStatus.FAILED, failed.status)
        assertEquals("Выполнение действия прервано.", log.get(failed.id).message)
        assertEquals("other", log.pending().single().scenarioId)
    }

    @Test
    fun `missing live port records its refusal instead of queueing or leaving the interruption message`() = runBlocking {
        val handle = HandleEvent(FakeScenarioRepository(scenario), catalog, log, { "Pixel" }, { null }, { null }, clock)

        val run = handle(event).single()
        assertEquals(RunStatus.FAILED, run.status)
        assertEquals("Действие недоступно.", run.message)
        assertEquals(run, log.runs.value.single())
    }

    @Test
    fun `old live snapshots are failed before queueing even on retry or test`() = runBlocking {
        val calls = mutableListOf<String>()
        val performer = ActionPerformer { _, key -> calls += key; ActionResult.Done() }
        val delivery = DeliverRuns(
            log, FakeScenarioRepository(scenario.copy(actions = listOf(ordinary))), catalog,
            mapOf(live.id to performer, ordinary.id to performer), FakeConnectorHealth(), clock,
        )
        val old = Run(
            scenario.id, scenario.name, clock.now.minusSeconds(600), RunStatus.PENDING, null, actions = listOf(RunAction(live.id)),
        )
        val retry = clock.now.plusSeconds(60)
        log.add(old)
        log.add(old.copy(test = true, actions = listOf(RunAction(ordinary.id), RunAction(live.id))))
        log.add(old.copy(attempts = 2, nextAttemptAt = retry, notBefore = retry))

        assertNull(delivery(networkReturned = true))
        assertNull(delivery())
        assertTrue(calls.isEmpty())
        assertEquals(3, log.runs.value.size)
        for (run in log.runs.value) {
            assertEquals(RunStatus.FAILED, run.status)
            assertNull(run.nextAttemptAt)
            assertNull(run.notBefore)
        }
    }

    @Test
    fun `a performer alone cannot revive a snapshot after the live spec disappears`() = runBlocking {
        val delivery = DeliverRuns(
            log, FakeScenarioRepository(scenario), AppletCatalog(catalog.applets.filterNot { it.id == "example" }),
            mapOf(live.id to ActionPerformer { _, _ -> throw AssertionError("Unexpected replay") }), FakeConnectorHealth(), clock,
        )
        val old = log.add(Run(scenario.id, scenario.name, clock.now, RunStatus.PENDING, null, actions = listOf(RunAction(live.id))))

        assertNull(delivery())
        assertEquals(RunStatus.FAILED, log.get(old.id).status)
    }

    @Test
    fun `test refuses even a valid live draft without recording anything`() = runBlocking {
        val test = TestScenario(validator, catalog, log, { "Pixel" }, clock)

        val invalid = assertIs<TestScenario.Result.Invalid>(test(ScenarioDraft.of(scenario)))
        assertEquals(ScenarioProblem.LiveActionNotTestable, invalid.problems.single())
        assertTrue(log.runs.value.isEmpty())
    }

    @Test
    fun `only the declared trigger is valid for a stored live action`() {
        assertTrue(validator.validate(scenario).isEmpty())
        val problems = validator.validate(scenario.copy(trigger = Trigger("battery.plugged")))
        assertEquals(ScenarioProblem.LiveActionRequires("sms.in"), problems.single())
    }

    @Test
    fun `a live action must be the only step even when it comes last`() {
        for (actions in listOf(listOf(ordinary, live), listOf(live, ordinary), listOf(live, live))) {
            val problems = validator.validate(scenario.copy(actions = actions))
            assertEquals(ScenarioProblem.LiveActionRequires("sms.in"), problems.singleOrNull())
        }
    }
}
