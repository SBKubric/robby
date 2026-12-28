package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.applet.SetupState
import com.sbkubric.robby.core.applet.SetupState.BROKEN
import com.sbkubric.robby.core.applet.SetupState.NOT_CONFIGURED
import com.sbkubric.robby.core.applet.SetupState.WORKING
import kotlin.test.Test
import kotlin.test.assertEquals

class CallSetupTest {
    private val on = CallSettingsStore.Snapshot(CallSettings(enabled = true), revision = 1, loaded = true)
    private val off = on.copy(settings = CallSettings(enabled = false))
    private val ready = CallStatus(sipReady = true, moduleReady = true)

    private fun assertSetup(sip: SetupState, module: SetupState, calls: CallSettingsStore.Snapshot, status: CallStatus, case: String) =
        assertEquals(CallSetup(sip, module), callSetup(calls, status), case)

    @Test
    fun `without a bridge that is switched on neither is set up`() {
        // Even if the status still tells of the bridge that has just been switched off.
        for (status in listOf(CallStatus(), ready, CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED))) {
            assertSetup(NOT_CONFIGURED, NOT_CONFIGURED, CallSettingsStore.Snapshot(), status, "Not loaded yet")
            assertSetup(NOT_CONFIGURED, NOT_CONFIGURED, on.copy(loaded = false), status, "Not loaded yet, whatever is there")
            assertSetup(NOT_CONFIGURED, NOT_CONFIGURED, on.copy(settings = null), status, "No settings")
            assertSetup(NOT_CONFIGURED, NOT_CONFIGURED, off, status, "Switched off")
            assertSetup(NOT_CONFIGURED, NOT_CONFIGURED, off.copy(migrationPending = true), status, "Switched off, old file left")
        }
    }

    @Test
    fun `settings that cannot be read break both, although nothing is left of them`() {
        // The store publishes a storage error without the settings: nobody knows whether the bridge was on.
        assertSetup(BROKEN, BROKEN, on.copy(settings = null, storageError = true), CallStatus(), "As the store publishes it")
        assertSetup(BROKEN, BROKEN, on.copy(storageError = true), ready, "With settings")
    }

    @Test
    fun `an unfinished migration breaks both while the bridge is on`() =
        assertSetup(BROKEN, BROKEN, on.copy(migrationPending = true), ready, "The old file is left")

    @Test
    fun `a bridge that is on works, whatever passes by itself`() {
        val passing = mapOf(
            "Ready" to ready,
            "Starting" to CallStatus(),
            "No network or registering" to ready.copy(sipReady = false),
            "Module out of reach" to ready.copy(moduleReady = false),
            "Paused" to CallStatus(paused = "Открыт стенд"),
            "Updating" to CallStatus(sipReady = true, updating = true),
            "Battery" to ready.copy(batteryRestricted = true),
            "A call has failed" to CallStatus(problem = "Ошибка обработки звонка."),
        )
        for ((case, status) in passing) assertSetup(WORKING, WORKING, on, status, case)
    }

    @Test
    fun `only a reason that needs the owner breaks the module, and never SIP`() {
        val owner = setOf(ModuleClosure.OUTDATED, ModuleClosure.NOT_RELEASED)
        for (reason in ModuleClosure.entries) {
            val module = if (reason in owner) BROKEN else WORKING
            assertSetup(WORKING, module, on, CallStatus(sipReady = true, moduleProblem = reason), reason.name)
            assertSetup(WORKING, module, on, CallStatus(moduleProblem = reason), "$reason without SIP")
        }
    }

    @Test
    fun `a channel that is not released breaks the module during an update too`() =
        assertSetup(WORKING, BROKEN, on, CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED, updating = true), "Updating")

    @Test
    fun `a module that is ready has no problem`() =
        assertSetup(WORKING, WORKING, on, ready.copy(moduleProblem = ModuleClosure.OUTDATED), "Ready again")
}
