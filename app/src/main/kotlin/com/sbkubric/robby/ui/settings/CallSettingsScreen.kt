package com.sbkubric.robby.ui.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.sbkubric.robby.R
import com.sbkubric.robby.applets.bridge.CallSettings
import com.sbkubric.robby.applets.bridge.CallSettingsStore
import com.sbkubric.robby.applets.bridge.CallStatus
import com.sbkubric.robby.applets.bridge.DialPreview
import com.sbkubric.robby.applets.bridge.ModuleAccess
import com.sbkubric.robby.applets.bridge.listing
import com.sbkubric.robby.applets.bridge.preview
import com.sbkubric.robby.applets.bridge.unlisting
import com.sbkubric.robby.checks.ServerPhoneChecks
import com.sbkubric.robby.core.bridge.DialRules
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.module.RunningFirmware
import com.sbkubric.robby.core.module.line
import com.sbkubric.robby.ui.BackTopBar
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
internal fun CallSettingsScreen(store: CallSettingsStore, status: CallStatus, moduleFirmware: RunningFirmware, onBack: () -> Unit) {
    val snapshot by store.state.collectAsState()
    val opened = remember { snapshot }
    val initial = remember { opened.settings ?: CallSettings() }
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(initial.enabled) }
    var address by remember { mutableStateOf(initial.address) }
    var accounts by remember { mutableStateOf(initial.accounts) }
    var timeout by remember { mutableStateOf(initial.timeoutSeconds.toString()) }
    // Numbers are private as well: like the directory, the rules are never part of Android's saved UI state.
    var rules by remember { mutableStateOf(initial.dialRules) }
    // Never preload the saved password; its draft is not part of Android's saved UI state.
    val sipPassword = remember { TextFieldState() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    val stale = snapshot.revision != opened.revision
    /** What «Сохранить» would save: every field of the settings, so that none is lost by an edit of another. */
    fun edited() = CallSettings(
        enabled = enabled,
        address = address,
        sipPassword = sipPassword.text.toString().ifEmpty { initial.sipPassword },
        accounts = accounts,
        timeoutSeconds = timeout.toIntOrNull() ?: 0,
        dialRules = rules,
    )

    BackHandler { if (!busy) onBack() }
    Scaffold(topBar = { BackTopBar(stringResource(R.string.calls_title), { if (!busy) onBack() }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.calls_description))
            CallReadiness(status, snapshot)
            Text(moduleFirmware.line())
            if (snapshot.storageError) CallError(R.string.calls_error_storage)
            if (stale && !snapshot.storageError) CallError(R.string.calls_error_stale)
            val editable = !busy && !stale && !snapshot.storageError
            Row(
                Modifier.fillMaxWidth().toggleable(enabled, enabled = editable, role = Role.Switch) { enabled = it },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(enabled, onCheckedChange = null, enabled = editable)
                Text(stringResource(R.string.calls_enabled_label))
            }
            HorizontalDivider()
            Text(stringResource(R.string.calls_sip_account, CallSettings.SIP_IDENTITY), style = MaterialTheme.typography.titleMedium)
            SecretField(sipPassword, R.string.calls_sip_password, initial.sipPassword.isNotEmpty(), editable)
            DirectoryEditor(accounts, editable) { accounts = it }
            HorizontalDivider()
            ReverseBridge(accounts, rules, editable) { rules = it }
            // The scenario is offered for what is in force, not for a draft: leaving this screen drops the draft.
            LocalReverseBridgeScenario.current?.takeIf { snapshot.settings?.accounts?.any { it.canCallViaSim } == true }?.let { open ->
                Text(stringResource(R.string.calls_reverse_scenario_hint))
                if (edited() != initial) {
                    Text(stringResource(R.string.calls_reverse_scenario_save_first), style = MaterialTheme.typography.bodySmall)
                } else {
                    TextButton(onClick = open, enabled = !busy) { Text(stringResource(R.string.calls_reverse_scenario_create)) }
                }
            }
            HorizontalDivider()
            ModuleSelector(address, editable) { address = it }
            if (enabled) BatteryExemption(editable)
            OutlinedTextField(
                timeout, { timeout = it }, label = { Text(stringResource(R.string.calls_timeout)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            error?.takeUnless { snapshot.storageError || (stale && it == R.string.calls_error_stale) }?.let { CallError(it) }
            Button(enabled = editable, onClick = {
                val update = edited()
                val issue = update.validationError()
                if (issue != null) {
                    error = issue.messageId()
                } else {
                    busy = true
                    scope.launch {
                        val result = store.save(opened.revision, update)
                        busy = false
                        if (result == CallSettingsStore.SaveResult.SAVED) onBack() else error = result.messageId()
                    }
                }
            }) { Text(stringResource(R.string.calls_save)) }
            if (snapshot.settings != null || snapshot.storageError) {
                TextButton(onClick = { confirmReset = true }, enabled = !busy) {
                    Text(stringResource(R.string.calls_reset), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.calls_reset_confirm)) },
            text = { Text(stringResource(R.string.calls_reset_description)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    busy = true
                    scope.launch {
                        try {
                            store.reset()
                            onBack()
                        } catch (_: IOException) {
                            error = R.string.calls_error_storage
                        } finally {
                            busy = false
                        }
                    }
                }) { Text(stringResource(R.string.calls_reset_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.editor_cancel)) }
            },
        )
    }
}

@Composable
internal fun CallReadiness(status: CallStatus, calls: CallSettingsStore.Snapshot) {
    val active = calls.settings?.enabled == true
    if (active) status.paused?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Text(stringResource(if (active && status.sipReady) R.string.calls_sip_ready else R.string.calls_sip_waiting))
    Text(stringResource(if (active && status.moduleReady) R.string.calls_module_ready else R.string.calls_module_waiting))
    if (active && status.updating) Text(stringResource(R.string.calls_module_updating))
    if (active) for (feature in status.unavailable) {
        Text(feature.name)
        Text(feature.reason, color = MaterialTheme.colorScheme.error)
    }
    // Never expose arbitrary diagnostics from the adapters in the settings UI; the module's reasons are a fixed list.
    if (active && status.problem != null) CallError(R.string.calls_connection_problem)
    if (active && !status.moduleReady) status.moduleProblem?.let { Text(it.sentence, color = MaterialTheme.colorScheme.error) }
    // The status is as old as the bridge's last report; the owner may have just come back from granting the exemption.
    if (active && status.batteryRestricted && !batteryExemption().ok) CallError(R.string.calls_battery_restricted)
    if (calls.migrationPending) CallError(R.string.calls_migration_pending)
}

@Composable
internal fun CallError(message: Int) {
    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun SecretField(state: TextFieldState, label: Int, stored: Boolean, enabled: Boolean) {
    OutlinedSecureTextField(
        state = state,
        enabled = enabled,
        label = { Text(stringResource(label)) },
        textObfuscationMode = TextObfuscationMode.Hidden,
        supportingText = if (stored) ({ Text(stringResource(R.string.calls_password_saved)) }) else null,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Read again on return from the system dialog. */
@Composable
private fun batteryExemption() = rememberPhoneChecks().first { it.check == ServerPhoneChecks.Check.BATTERY_OPTIMIZATION }

@Composable
private fun BatteryExemption(editable: Boolean) {
    val context = LocalContext.current
    val check = batteryExemption()
    if (check.ok) return
    CallError(check.check.problem)
    (check.fix as? ServerPhoneChecks.Fix.Open)?.let { fix ->
        TextButton(onClick = { context.startActivity(fix.intent) }, enabled = editable) { Text(stringResource(R.string.check_fix)) }
    }
}

@Composable
private fun ModuleSelector(address: String, editable: Boolean, onSelect: (String) -> Unit) {
    val context = LocalContext.current
    val access = remember(context) { ModuleAccess(context.applicationContext) }
    var refresh by remember { mutableIntStateOf(0) }
    var devices by remember { mutableStateOf<List<ModuleAccess.Device>?>(null) }
    val bluetoothGranted = remember(refresh) { access.bluetoothGranted() }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { devices = null }
    }
    LaunchedEffect(refresh) { devices = access.devices() }

    Text(stringResource(R.string.calls_module_choose), style = MaterialTheme.typography.titleMedium)
    if (!bluetoothGranted) {
        Text(stringResource(R.string.calls_no_bluetooth_permission))
        TextButton(onClick = { requestPermission.launch(Manifest.permission.BLUETOOTH_CONNECT) }, enabled = editable) {
            Text(stringResource(R.string.calls_request_bluetooth))
        }
    } else {
        Column(Modifier.selectableGroup()) {
            devices.orEmpty().forEach { device ->
                val label = device.name?.let { stringResource(R.string.calls_device_label, it, device.address) } ?: device.address
                ChoiceRow(label, address == device.address, editable) { onSelect(device.address) }
            }
        }
        if (devices?.isEmpty() == true) Text(stringResource(R.string.calls_modules_empty))
        TextButton(onClick = { refresh++ }, enabled = editable) { Text(stringResource(R.string.calls_refresh_devices)) }
        TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }, enabled = editable) {
            Text(stringResource(R.string.calls_bluetooth_settings))
        }
    }
    if (address.isEmpty()) Text(stringResource(R.string.calls_module_not_selected))
    if (address.isNotEmpty() && (!bluetoothGranted || devices?.none { it.address == address } == true)) {
        Text(stringResource(R.string.calls_module_selected_missing, address), color = MaterialTheme.colorScheme.error)
    }
    if (!bluetoothGranted) {
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        }, enabled = editable) { Text(stringResource(R.string.permission_open_settings)) }
    }
}

@Composable
internal fun ChoiceRow(label: String, selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(label)
    }
}

@Composable
private fun DirectoryEditor(accounts: List<SipAccount>, enabled: Boolean, onChange: (List<SipAccount>) -> Unit) {
    var editing by remember { mutableStateOf<Int?>(null) }
    Text(stringResource(R.string.calls_directory), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.calls_directory_hint))
    accounts.forEachIndexed { index, account ->
        Column(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.calls_device_label, account.name, account.login))
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(account.canCallViaSim, enabled = enabled, role = Role.Checkbox) { allowed ->
                    onChange(accounts.mapIndexed { i, other -> if (i == index) other.copy(canCallViaSim = allowed) else other })
                },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(account.canCallViaSim, onCheckedChange = null, enabled = enabled)
                Text(stringResource(R.string.calls_account_can_call))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { editing = index }, enabled = enabled) { Text(stringResource(R.string.calls_account_edit)) }
                TextButton(onClick = { onChange(accounts.filterIndexed { i, _ -> i != index }) }, enabled = enabled) {
                    Text(stringResource(R.string.calls_account_remove))
                }
            }
        }
    }
    TextButton(onClick = { editing = accounts.size }, enabled = enabled && accounts.size < CallSettings.MAX_ACCOUNTS) {
        Text(stringResource(R.string.calls_account_add))
    }
    if (accounts.size == CallSettings.MAX_ACCOUNTS) Text(stringResource(R.string.calls_accounts_full))
    editing?.takeIf { enabled }?.let { index ->
        AccountDialog(initial = accounts.getOrNull(index), onDismiss = { editing = null }, onApply = { account ->
            val updated = accounts.toMutableList().apply { if (index == size) add(account) else set(index, account) }
            if (CallSettings(accounts = updated).validationError() != null) {
                false
            } else {
                onChange(updated)
                editing = null
                true
            }
        })
    }
}

@Composable
private fun AccountDialog(initial: SipAccount?, onDismiss: () -> Unit, onApply: (SipAccount) -> Boolean) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var login by remember { mutableStateOf(initial?.login.orEmpty()) }
    var invalid by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (initial == null) R.string.calls_account_add else R.string.calls_account_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.calls_account_name)) }, singleLine = true)
                OutlinedTextField(login, { login = it }, label = { Text(stringResource(R.string.calls_account_login)) }, singleLine = true)
                if (invalid) CallError(R.string.calls_account_invalid)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val account = try {
                    // The right to call through the server phone belongs to the login: another login starts without it.
                    SipAccount(login = login, name = name.trim(), canCallViaSim = initial?.canCallViaSim == true && login == initial.login)
                } catch (_: IllegalArgumentException) {
                    null
                }
                invalid = account == null || !onApply(account)
            }) { Text(stringResource(R.string.calls_account_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.editor_cancel)) } },
    )
}

/**
 * Set where the screens are put together: opens the editor with the reverse bridge's scenario filled in, not saved.
 * `null` where there is no such way.
 */
internal val LocalReverseBridgeScenario = staticCompositionLocalOf<(() -> Unit)?> { null }

/** The reverse bridge: what it costs, what it cannot do, and which numbers a caller with the right may dial. */
@Composable
private fun ReverseBridge(accounts: List<SipAccount>, rules: DialRules, enabled: Boolean, onRules: (DialRules) -> Unit) {
    Text(stringResource(R.string.calls_reverse_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.calls_reverse_hint))
    if (accounts.none { it.canCallViaSim }) Text(stringResource(R.string.calls_reverse_nobody))
    Text(stringResource(R.string.calls_reverse_billing), color = MaterialTheme.colorScheme.error)
    Text(stringResource(R.string.calls_reverse_waiting))

    Text(stringResource(R.string.calls_rules_title), style = MaterialTheme.typography.titleSmall)
    Row(
        Modifier.fillMaxWidth().toggleable(rules.domesticDefault, enabled = enabled, role = Role.Switch) {
            onRules(DialRules(it, rules.allowExact, rules.denyExact))
        },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Switch(rules.domesticDefault, onCheckedChange = null, enabled = enabled)
        Text(stringResource(R.string.calls_rules_domestic))
    }
    Text(stringResource(R.string.calls_rules_domestic_hint), style = MaterialTheme.typography.bodySmall)

    // A number that is being typed: it shows what would be dialled before it is put on a list.
    var number by remember { mutableStateOf("") }
    val preview = rules.preview(number)
    OutlinedTextField(
        number, { number = it.take(DialRules.MAX_INPUT) }, label = { Text(stringResource(R.string.calls_rules_number)) },
        supportingText = {
            Text(
                when (preview) {
                    DialPreview.Empty -> stringResource(R.string.calls_rules_preview_empty)
                    DialPreview.NotANumber -> stringResource(R.string.calls_rules_preview_invalid)
                    is DialPreview.Allowed -> stringResource(R.string.calls_rules_preview_allowed, preview.number)
                    is DialPreview.Denied -> stringResource(R.string.calls_rules_preview_denied, preview.number)
                },
            )
        },
        isError = preview == DialPreview.NotANumber,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((allow, label) in listOf(true to R.string.calls_rules_add_allow, false to R.string.calls_rules_add_deny)) {
            val listed = rules.listing(number, allow)
            TextButton(onClick = {
                listed?.let(onRules)
                number = ""
            }, enabled = enabled && listed != null) { Text(stringResource(label)) }
        }
    }
    if (rules.allowExact.size + rules.denyExact.size >= DialRules.MAX_EXACT) Text(stringResource(R.string.calls_rules_full))
    ExactNumbers(R.string.calls_rules_allow, rules.allowExact, enabled) { onRules(rules.unlisting(it)) }
    ExactNumbers(R.string.calls_rules_deny, rules.denyExact, enabled) { onRules(rules.unlisting(it)) }
    Text(stringResource(R.string.calls_export_note), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ExactNumbers(title: Int, numbers: List<String>, enabled: Boolean, onRemove: (String) -> Unit) {
    if (numbers.isEmpty()) return
    Text(stringResource(title), style = MaterialTheme.typography.labelLarge)
    numbers.forEach { number ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(number, Modifier.weight(1f))
            TextButton(onClick = { onRemove(number) }, enabled = enabled) { Text(stringResource(R.string.calls_account_remove)) }
        }
    }
}

private fun CallSettings.Issue.messageId(): Int = when (this) {
    CallSettings.Issue.ADDRESS -> R.string.calls_error_address
    CallSettings.Issue.SIP_PASSWORD -> R.string.calls_error_sip_password
    CallSettings.Issue.ACCOUNTS -> R.string.calls_error_accounts
    CallSettings.Issue.TIMEOUT -> R.string.calls_error_timeout
}

internal fun CallSettingsStore.SaveResult.messageId(): Int? = when (this) {
    CallSettingsStore.SaveResult.SAVED -> null
    CallSettingsStore.SaveResult.INVALID -> R.string.calls_connection_problem
    CallSettingsStore.SaveResult.STALE -> R.string.calls_error_stale
    CallSettingsStore.SaveResult.MODULE_UNAVAILABLE -> R.string.calls_error_module
    CallSettingsStore.SaveResult.BATTERY_RESTRICTED -> R.string.calls_error_battery
    CallSettingsStore.SaveResult.NOT_SAVED -> R.string.calls_error_not_saved
    CallSettingsStore.SaveResult.STORAGE_ERROR -> R.string.calls_error_storage
}
