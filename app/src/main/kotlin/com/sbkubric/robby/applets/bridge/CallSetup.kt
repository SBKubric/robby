package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.applet.SetupState

/** The setup state of the two applets that share the call settings. */
internal data class CallSetup(val sip: SetupState, val module: SetupState)

/**
 * «Сломан» is only what does not pass by itself and waits for the owner; whatever else keeps a bridge that is on from
 * working (no network, a module out of reach, an update) is told by the readiness lines of the call settings.
 */
internal fun callSetup(calls: CallSettingsStore.Snapshot, status: CallStatus): CallSetup = when {
    // First: the store publishes it without the settings, and that must not look like «Не настроен».
    calls.storageError -> both(SetupState.BROKEN)
    !calls.loaded || calls.settings?.enabled != true -> both(SetupState.NOT_CONFIGURED)
    calls.migrationPending -> both(SetupState.BROKEN)
    // The SIP adapter hears only that there is no registration, not that the server has rejected the password.
    else -> CallSetup(
        sip = SetupState.WORKING,
        module = if (!status.moduleReady && status.moduleProblem?.needsOwner() == true) SetupState.BROKEN else SetupState.WORKING,
    )
}

private fun both(state: SetupState) = CallSetup(state, state)

/** Without an `else`, so that a new reason has to be placed. */
private fun ModuleClosure.needsOwner(): Boolean = when (this) {
    ModuleClosure.OUTDATED, // The module needs other firmware.
    ModuleClosure.NOT_RELEASED, // Robby has to be restarted.
    -> true
    // Also a lost pairing, Bluetooth switched off or a revoked permission, but mostly a module that is out of reach.
    ModuleClosure.HEADSET_LOST,
    // The next attempt follows by itself; if the module keeps refusing them, the reason becomes OUTDATED.
    ModuleClosure.NOT_OPENED, ModuleClosure.CLOSED, ModuleClosure.NO_ANSWER, ModuleClosure.NO_CALL_STATE,
    ModuleClosure.SILENT, ModuleClosure.SILENT_IN_CALL, ModuleClosure.UNCONFIRMED,
    ModuleClosure.WRITE_STALLED, ModuleClosure.WRITE_FAILED,
    ModuleClosure.BAD_DATA, ModuleClosure.BAD_ORDER, ModuleClosure.BAD_TAG,
    ModuleClosure.QUEUE_FULL, ModuleClosure.REVOKED, ModuleClosure.UPDATE, ModuleClosure.FAULT,
    -> false
}
