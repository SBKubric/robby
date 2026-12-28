package com.sbkubric.robby.core.engine

import com.sbkubric.robby.core.FakeActivityLog
import com.sbkubric.robby.core.FakeConnectorHealth
import com.sbkubric.robby.core.FakeScenarioRepository
import com.sbkubric.robby.core.MutableClock
import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.BuiltInApplets
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.applets.SipApplet
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.log.ActivityLog
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunReason
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.scenario.Action
import com.sbkubric.robby.core.scenario.Condition
import com.sbkubric.robby.core.scenario.SaveScenario
import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.ScenarioDraft
import com.sbkubric.robby.core.scenario.ScenarioProblem
import com.sbkubric.robby.core.scenario.ScenarioRepository
import com.sbkubric.robby.core.scenario.ScenarioValidator
import com.sbkubric.robby.core.scenario.Trigger
import com.sbkubric.robby.core.settings.ExportSettings
import com.sbkubric.robby.core.settings.ImportSettings
import com.sbkubric.robby.core.settings.ServerPhoneNameSetting
import com.sbkubric.robby.core.texts
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * «Входящий SIP-вызов → Позвонить с SIM» in the engine: the scenario decides, the owner of the line performs.
 * The number is a fixture nobody can own.
 */
class ReverseBridgeScenarioTest {
    private val catalog = AppletCatalog(BuiltInApplets.catalog.applets + SipApplet.applet + ExternalModuleApplet.applet)
    private val validator = ScenarioValidator(catalog)
    private val clock = MutableClock(Instant.parse("2026-12-01T10:00:00Z"))
    private val log = FakeActivityLog()

    private val number = "+73000000000"
    private val dial = Action("module.dial", mapOf("number" to "{sip.number}"))
    private val scenario = Scenario("reverse", "Обратный мост", trigger = Trigger("sip.incoming"), actions = listOf(dial))
    private val notify = Scenario(
        "tell", "Сказать", trigger = Trigger("sip.incoming"),
        actions = listOf(Action("telegram.send", mapOf("text" to "{sip.caller} звонит на {sip.number}"))),
    )

    /** What the owner of the line was offered, and what it says to the next offer. */
    private val offers = mutableListOf<Pair<Event, Run>>()
    private var answer: LiveStart = LiveStart.Accepted
    private var call: CallState? = CallState.IDLE

    private fun engine(vararg scenarios: Scenario, repository: ScenarioRepository = FakeScenarioRepository(*scenarios), log: ActivityLog = this.log) =
        HandleEvent(repository, catalog, log, { "Pixel" }, { null }, { call }, clock) { event, run ->
            offers += event to run
            answer
        }

    /** The call as the SIP adapter reports it once it has checked who calls and what number is asked for. */
    private fun sip(id: Long = 1) = Event(
        "sip.incoming", mapOf("sip.caller" to "office", "sip.number" to number), clock.now,
        liveSip = LiveSip(SipDialog("office", "rx:$id"), receivedAtMs = 5_000 + id, caller = "office", number = number),
    )

    private val interrupted = "Выполнение действия прервано."

    @Test
    fun `the call's own dialog and the rendered number go to the owner of the line, and the run is a guard, not a queued one`() = runBlocking {
        val event = sip()

        val run = engine(scenario)(event).single()

        val (offered, guard) = offers.single()
        assertSame(event, offered)
        assertSame(event.liveSip, offered.liveSip)
        assertEquals(run, guard)
        assertTrue(guard.id > 0)
        assertEquals(RunStatus.FAILED to interrupted, guard.status to guard.message, "Until the owner writes the outcome")
        assertEquals(listOf(RunAction("module.dial", mapOf("number" to number))), guard.actions)
        assertEquals(listOf(guard), log.runs.value)
        assertTrue(log.pending().isEmpty(), "Delivery never performs a call")
    }

    @Test
    fun `the number is what the scenario's template says, not always the one asked for`() = runBlocking {
        val fixed = scenario.copy(actions = listOf(Action("module.dial", mapOf("number" to "8 (800) 000-00-00"))))

        engine(fixed)(sip())

        // As written: the owner of the line normalizes and checks it by the rules before it dials.
        assertEquals(mapOf("number" to "8 (800) 000-00-00"), offers.single().second.actions.single().params)
        assertEquals(number, offers.single().first.values["sip.number"])
    }

    @Test
    fun `a refusal of the owner is written once, by the engine, into the run it offered`() = runBlocking {
        answer = LiveStart.Rejected("Линия занята.")

        val run = engine(scenario)(sip()).single()

        assertEquals(RunStatus.FAILED to "Линия занята.", run.status to run.message)
        assertEquals(offers.single().second.id, run.id)
        assertEquals(listOf(run), log.runs.value, "One line for the call, and nobody else writes it")
        assertTrue(log.pending().isEmpty())
    }

    @Test
    fun `the pause skips the next call without an offer and without a dial action in its run`() = runBlocking {
        val handle = engine(scenario.copy(cooldownMinutes = 15))
        handle(sip(1))
        clock.now = clock.now.plusSeconds(14 * 60)

        val skipped = handle(sip(2)).single()

        assertEquals(RunStatus.SKIPPED to RunReason.COOLDOWN, skipped.status to skipped.reason)
        assertEquals(emptyList(), skipped.actions, "Nothing the owner of the line could take for a permission")
        assertEquals(1, offers.size)

        clock.now = clock.now.plusSeconds(60)
        handle(sip(3))
        assertEquals(listOf("rx:1", "rx:3"), offers.map { it.first.liveSip?.dialog?.id })
    }

    @Test
    fun `a refused call starts the pause too - the offer was spent`() = runBlocking {
        answer = LiveStart.Rejected("Линия занята.")
        val handle = engine(scenario.copy(cooldownMinutes = 15))
        handle(sip(1))
        clock.now = clock.now.plusSeconds(60)

        assertEquals(RunReason.COOLDOWN, handle(sip(2)).single().reason)
        assertEquals(1, offers.size)
    }

    @Test
    fun `a condition that is not met, a scenario switched off or none at all leave no offer`() = runBlocking {
        val busyOnly = scenario.copy(conditions = listOf(Condition("call.active")))

        val skipped = engine(busyOnly)(sip()).single()
        assertEquals(RunStatus.SKIPPED to RunReason.CONDITION_NOT_MET, skipped.status to skipped.reason)
        assertEquals(emptyList(), skipped.actions)

        assertEquals(emptyList(), engine(scenario.copy(enabled = false))(sip()))
        assertEquals(emptyList(), engine()(sip()))
        assertEquals(emptyList(), engine(notify.copy(trigger = Trigger("call.incoming")))(sip()))
        assertTrue(offers.isEmpty())
        assertEquals(listOf(skipped), log.runs.value)
    }

    @Test
    fun `the first live scenario by id takes the call even if refused, the others are skipped, ordinary ones are queued`() = runBlocking {
        answer = LiveStart.Rejected("Линия занята.")
        val other = scenario.copy(id = "b", actions = listOf(Action("module.dial", mapOf("number" to "+78000000000"))))

        val runs = engine(other, notify, scenario.copy(id = "a"))(sip()).associateBy { it.scenarioId }

        assertEquals("a", offers.single().second.scenarioId)
        assertEquals(RunStatus.FAILED to "Линия занята.", runs.getValue("a").let { it.status to it.message })
        val loser = runs.getValue("b")
        assertEquals(RunStatus.SKIPPED to "Для этого события выбран другой сценарий.", loser.status to loser.message)
        assertEquals(emptyList(), loser.actions)
        val told = log.pending().single()
        assertEquals("tell", told.scenarioId)
        assertEquals(listOf("office звонит на $number"), told.texts())
    }

    @Test
    fun `a scenario with an error that got past saving is neither offered nor queued`() = runBlocking {
        val broken = scenario.copy(actions = listOf(dial, Action("telegram.send", mapOf("text" to "x"))))

        val run = engine(broken)(sip()).single()

        assertEquals(RunStatus.SKIPPED to "Исправьте ошибки в сценарии.", run.status to run.message)
        assertEquals(emptyList(), run.actions)
        assertTrue(offers.isEmpty() && log.pending().isEmpty())
    }

    @Test
    fun `a scenario switched off, deleted or replaced by an import while the call is decided is not offered, and its right is revoked`() = runBlocking {
        val revoked = mutableListOf<String?>()
        val repository = LiveScenarios(FakeScenarioRepository(scenario)) { revoked += it }
        var change: suspend () -> Unit = {}
        val changing = object : ActivityLog by log {
            override suspend fun add(run: Run): Run = log.add(run).also { change() }
        }
        val handle = engine(repository = repository, log = changing)

        change = { repository.save(scenario.copy(enabled = false)); repository.save(scenario) }
        val edited = handle(sip(1)).single()
        change = { repository.delete(scenario.id); repository.save(scenario) }
        val deleted = handle(sip(2)).single()
        change = { repository.replaceAll(listOf(scenario)) }
        val imported = handle(sip(3)).single()

        for (run in listOf(edited, deleted, imported)) {
            assertEquals(RunStatus.CANCELLED to "Сценарий изменён.", run.status to run.message)
            assertEquals(run, log.get(run.id))
        }
        assertTrue(offers.isEmpty())
        assertEquals(listOf("reverse", "reverse", "reverse", "reverse", null), revoked)

        change = {}
        handle(sip(4))
        assertEquals("rx:4", offers.single().first.liveSip?.dialog?.id)
    }

    @Test
    fun `the engine alone never leaves a call for later - an owner that throws keeps the guard`() = runBlocking {
        val handle = HandleEvent(FakeScenarioRepository(scenario, notify), catalog, log, { "Pixel" }, { null }, { null }, clock) { _, _ ->
            error("private details")
        }

        val run = handle(sip()).first { it.scenarioId == "reverse" }

        assertEquals(RunStatus.FAILED to interrupted, log.get(run.id).let { it.status to it.message })
        assertEquals(listOf("tell"), log.pending().map { it.scenarioId })
    }

    @Test
    fun `test never calls - a dial draft is refused and nothing is recorded, an ordinary scenario of the call is tested with samples`() = runBlocking {
        val test = TestScenario(validator, catalog, log, { "Pixel" }, clock)

        val refused = assertIs<TestScenario.Result.Invalid>(test(ScenarioDraft.of(scenario)))
        assertEquals(listOf(ScenarioProblem.LiveActionNotTestable), refused.problems)
        assertTrue(log.runs.value.isEmpty() && offers.isEmpty())

        val recorded = assertIs<TestScenario.Result.Recorded>(test(ScenarioDraft.of(notify))).run
        assertTrue(recorded.test)
        assertEquals(listOf("office звонит на +73000000000"), recorded.texts())
        assertTrue(offers.isEmpty())
    }

    @Test
    fun `an old snapshot with a dial action is failed by delivery, never dialled`() = runBlocking {
        val delivery = DeliverRuns(
            log, FakeScenarioRepository(scenario), catalog,
            mapOf("module.dial" to ActionPerformer { _, _ -> throw AssertionError("Delivery must not dial") }), FakeConnectorHealth(), clock,
        )
        val old = log.add(Run("reverse", "Обратный мост", clock.now, RunStatus.PENDING, null, actions = listOf(RunAction("module.dial", mapOf("number" to number)))))

        assertNull(delivery())

        assertEquals(RunStatus.FAILED, log.get(old.id).status)
    }

    @Test
    fun `dialling needs the incoming SIP call as the trigger, one action and a number`() {
        fun problems(trigger: String = "sip.incoming", vararg actions: Action) =
            validator.validate(scenario.copy(trigger = Trigger(trigger), actions = actions.toList()))

        assertEquals(emptyList(), validator.validate(scenario))
        assertEquals(emptyList(), problems(actions = arrayOf(Action("module.dial", mapOf("number" to "+7 800 000-00-00")))))
        assertEquals(emptyList(), validator.validate(notify), "An ordinary action may use the call's variables")
        assertEquals(
            listOf(ScenarioProblem.LiveActionRequires("sip.incoming"), ScenarioProblem.UnavailableVariables(setOf("sip.number"))),
            problems("call.incoming", dial),
        )
        assertEquals(listOf(ScenarioProblem.LiveActionRequires("sip.incoming")), problems("sms.in", Action("module.dial", mapOf("number" to "+78000000000"))))
        assertEquals(
            listOf(ScenarioProblem.LiveActionRequires("sip.incoming")),
            problems(actions = arrayOf(dial, Action("telegram.send", mapOf("text" to "x")))),
        )
        assertEquals(listOf(ScenarioProblem.EmptyText), problems(actions = arrayOf(Action("module.dial", mapOf("number" to " ")))))
        assertEquals(listOf(ScenarioProblem.EmptyText), problems(actions = arrayOf(Action("module.dial"))))
        assertEquals(
            listOf(ScenarioProblem.UnavailableVariables(setOf("call.number"))),
            problems(actions = arrayOf(Action("module.dial", mapOf("number" to "{call.number}")))),
        )
        assertEquals(
            listOf(ScenarioProblem.LiveActionRequires("call.incoming")),
            problems(actions = arrayOf(Action("module.bridge", mapOf("recipients" to "all")))),
            "The incoming bridge is for a GSM call, not for a SIP one",
        )
    }

    @Test
    fun `the editor's suggestion is a valid draft that is neither saved nor switched on by itself`() = runBlocking {
        val draft = ExternalModuleApplet.reverseBridgeDraft()

        assertEquals(
            ScenarioDraft(name = "Обратный мост", enabled = false, trigger = Trigger("sip.incoming"), actions = listOf(dial)),
            draft,
        )
        assertNull(draft.id)
        assertEquals(emptyList(), validator.validate(draft))

        val repository = FakeScenarioRepository()
        val saved = assertIs<SaveScenario.Result.Saved>(SaveScenario(repository, validator) { "new" }(draft)).scenario
        assertFalse(saved.enabled)
        assertEquals(emptyList(), engine(repository = repository)(sip()), "Until the owner switches it on")
        assertTrue(offers.isEmpty())
    }

    private class PhoneName(var name: String?) : ServerPhoneNameSetting {
        override fun customName() = name
        override fun setCustomName(name: String?) { this.name = name }
    }

    @Test
    fun `the export file keeps the ids and the template only, and a Robby without these applets imports the scenario switched off`() = runBlocking {
        val repository = FakeScenarioRepository(scenario, notify)
        engine(repository = repository)(sip())

        val file = ExportSettings(repository, PhoneName("Pixel дома"))()

        assertTrue(file.startsWith("""{"format":"robby-settings","schemaVersion":1,"""), file)
        for (kept in listOf("sip.incoming", "module.dial", "{sip.number}")) assertTrue(kept in file, kept)
        for (secret in listOf(number, "office", "rx:1", "liveSip", "canCallViaSim", "dialRules", "allowExact")) assertFalse(secret in file, secret)

        fun import(catalog: AppletCatalog): ImportSettings.Plan {
            val delivery = DeliverRuns(FakeActivityLog(), FakeScenarioRepository(), catalog, emptyMap(), FakeConnectorHealth(), clock)
            val import = ImportSettings(FakeScenarioRepository(), PhoneName(null), ScenarioValidator(catalog), catalog, delivery) { }
            return assertIs<ImportSettings.Read.Ready>(import.read(file)).plan
        }
        val here = import(catalog)
        assertEquals(listOf(scenario, notify), here.scenarios)
        assertEquals(emptyList(), here.disabled)
        assertEquals(listOf("Telegram", "SIP"), here.connectors, "The owner is told that the calls are to be set up again")

        val older = import(BuiltInApplets.catalog)
        assertEquals(listOf(scenario.copy(enabled = false), notify.copy(enabled = false)), older.scenarios)
        assertEquals(
            listOf(ScenarioProblem.UnknownElements(setOf("sip.incoming", "module.dial"))),
            older.disabled.first().problems.filterIsInstance<ScenarioProblem.UnknownElements>(),
        )
        assertEquals("Pixel дома", older.serverPhoneName)
    }
}
