package com.sbkubric.robby.core.scenario

import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applet.ParamSpec
import com.sbkubric.robby.core.template.CommonVariables
import com.sbkubric.robby.core.template.Template

/** Why a scenario cannot be saved or tested. */
sealed interface ScenarioProblem {
    data object NoName : ScenarioProblem
    data object NoTrigger : ScenarioProblem
    data object NoActions : ScenarioProblem

    /** A live action needs its own scenario with this trigger. */
    data class LiveActionRequires(val triggerId: String) : ScenarioProblem

    data object LiveActionNotTestable : ScenarioProblem

    /** An action's template text is empty. */
    data object EmptyText : ScenarioProblem

    /** The trigger, conditions or actions are not in the catalog (e.g. an applet this build does not have). */
    data class UnknownElements(val ids: Set<String>) : ScenarioProblem

    /** Template texts use variables the trigger does not provide. */
    data class UnavailableVariables(val variables: Set<String>) : ScenarioProblem

    /** Params whose text cannot be read as their kind, e.g. a time that is not `HH:MM` or no weekdays chosen. */
    data class InvalidParams(val params: Set<ParamRef>) : ScenarioProblem

    /** A param of the trigger, a condition or an action: its element id and key. */
    data class ParamRef(val elementId: String, val key: String)
}

/** Detect a live action anywhere, even in a malformed scenario with several steps. */
fun AppletCatalog.liveTriggerId(actions: List<Action>): String? =
    actions.firstNotNullOfOrNull { action(it.id)?.liveTriggerId }

/** The rules a scenario must pass before it is saved. */
class ScenarioValidator(private val catalog: AppletCatalog) {

    /**
     * A stored scenario is checked by the same rules: one with problems — e.g. imported with an applet this build lacks,
     * «апплет недоступен» — stays switched off until it is fixed.
     */
    fun validate(scenario: Scenario): List<ScenarioProblem> = validate(ScenarioDraft.of(scenario))

    fun validate(draft: ScenarioDraft): List<ScenarioProblem> {
        val problems = mutableListOf<ScenarioProblem>()
        if (draft.name.isBlank()) problems += ScenarioProblem.NoName
        if (draft.trigger == null) problems += ScenarioProblem.NoTrigger
        if (draft.actions.isEmpty()) problems += ScenarioProblem.NoActions

        val unknown = listOfNotNull(draft.trigger?.id?.takeIf { catalog.trigger(it) == null }) +
            draft.conditions.map { it.id }.filter { catalog.condition(it) == null } +
            draft.actions.map { it.id }.filter { catalog.action(it) == null }
        if (unknown.isNotEmpty()) problems += ScenarioProblem.UnknownElements(unknown.toSet())

        val liveTrigger = catalog.liveTriggerId(draft.actions)
        if (liveTrigger != null && (draft.trigger?.id != liveTrigger || draft.actions.size != 1)) {
            problems += ScenarioProblem.LiveActionRequires(liveTrigger)
        }

        val texts = templateTexts(draft)
        if (texts.any { it.isBlank() }) problems += ScenarioProblem.EmptyText

        val trigger = draft.trigger?.let { catalog.trigger(it.id) }
        val available = trigger?.variableNames.orEmpty().toSet() + CommonVariables.ALL
        val unavailable = texts.flatMap { Template.variablesIn(it) }.toSet() - available
        if (unavailable.isNotEmpty()) problems += ScenarioProblem.UnavailableVariables(unavailable)

        val invalid = invalidParams(draft)
        if (invalid.isNotEmpty()) problems += ScenarioProblem.InvalidParams(invalid)
        return problems
    }

    private fun templateTexts(draft: ScenarioDraft): List<String> =
        draft.actions.flatMap { action ->
            catalog.action(action.id)?.params.orEmpty().filter { it.isTemplate }.map { action.params[it.key].orEmpty() }
        }

    private fun invalidParams(draft: ScenarioDraft): Set<ScenarioProblem.ParamRef> {
        val elements: List<Triple<String, List<ParamSpec>, Map<String, String>>> =
            listOfNotNull(draft.trigger?.let { Triple(it.id, catalog.trigger(it.id)?.params.orEmpty(), it.params) }) +
                draft.conditions.map { Triple(it.id, catalog.condition(it.id)?.params.orEmpty(), it.params) } +
                draft.actions.map { Triple(it.id, catalog.action(it.id)?.params.orEmpty(), it.params) }
        return elements.flatMap { (id, specs, params) ->
            specs.filter { !it.isValid(params[it.key].orEmpty()) }.map { ScenarioProblem.ParamRef(id, it.key) }
        }.toSet()
    }
}
