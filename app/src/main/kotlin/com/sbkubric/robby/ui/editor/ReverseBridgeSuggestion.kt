package com.sbkubric.robby.ui.editor

import com.sbkubric.robby.core.applet.AppletCatalog
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.scenario.ScenarioDraft
import com.sbkubric.robby.core.scenario.ScenarioValidator

/**
 * «Входящий SIP-вызов → Позвонить с SIM» as the editor may suggest it, or `null` if this Robby has no such trigger
 * or action. A suggestion is only a filled form: the owner saves it, and it is saved switched off.
 */
internal fun reverseBridgeSuggestion(catalog: AppletCatalog): ScenarioDraft? =
    ExternalModuleApplet.reverseBridgeDraft().takeIf { ScenarioValidator(catalog).validate(it).isEmpty() }

/** [suggestion] in place of a new form that the owner has not touched; any other form stays as it is. */
internal fun ScenarioDraft.filledWith(suggestion: ScenarioDraft, isNew: Boolean): ScenarioDraft =
    if (isNew && this == ScenarioDraft()) suggestion else this
