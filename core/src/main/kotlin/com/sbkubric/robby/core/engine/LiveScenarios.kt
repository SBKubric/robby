package com.sbkubric.robby.core.engine

import com.sbkubric.robby.core.scenario.Scenario
import com.sbkubric.robby.core.scenario.ScenarioRepository
import com.sbkubric.robby.core.scenario.ScenarioSnapshot
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes scenario changes with the instant a live offer is handed off, not the whole decision.
 * A new version is required even if a deleted or disabled scenario returns with identical content.
 * Every writer on the phone uses this same repository. Null revokes all attempts on import.
 */
class LiveScenarios(
    private val store: ScenarioRepository,
    private val revoke: (String?) -> Unit,
) : ScenarioRepository by store {
    private val changes = Mutex()
    private val versions = mutableMapOf<String, Any>()

    override suspend fun snapshot(): ScenarioSnapshot = changes.withLock {
        val items = store.all()
        val captured = items.associate { it.id to versions.getOrPut(it.id) { Any() } }
        object : ScenarioSnapshot(items) {
            override suspend fun <T : Any> ifCurrent(id: String, offer: () -> T): T? = changes.withLock {
                val version = captured[id] ?: return@withLock null
                if (version === versions[id]) offer() else null
            }
        }
    }

    override suspend fun save(scenario: Scenario) = change(scenario.id) { store.save(scenario) }
    override suspend fun delete(id: String) = change(id) { store.delete(id) }
    override suspend fun replaceAll(scenarios: List<Scenario>) = change(null) { store.replaceAll(scenarios) }

    private suspend fun change(id: String?, write: suspend () -> Unit) = changes.withLock {
        if (id == null) versions.clear() else versions.remove(id)
        revoke(id)
        write()
    }
}
