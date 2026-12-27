package com.sbkubric.robby.core.scenario

import kotlinx.coroutines.flow.Flow

/** Port: where scenarios are stored. */
interface ScenarioRepository {
    fun observeAll(): Flow<List<Scenario>>
    suspend fun all(): List<Scenario>
    suspend fun snapshot(): ScenarioSnapshot = ScenarioSnapshot(all())
    suspend fun get(id: String): Scenario?

    /** Inserts a new scenario or replaces the one with the same id. */
    suspend fun save(scenario: Scenario)
    suspend fun delete(id: String)

    /** Replaces every stored scenario with [scenarios] at once: no one sees a mix of the old and the new. */
    suspend fun replaceAll(scenarios: List<Scenario>)
}

/** A read for one engine decision. A mutable live repository also checks versions at handoff. */
open class ScenarioSnapshot(val items: List<Scenario>) {
    open suspend fun <T : Any> ifCurrent(id: String, offer: () -> T): T? = offer()
}
