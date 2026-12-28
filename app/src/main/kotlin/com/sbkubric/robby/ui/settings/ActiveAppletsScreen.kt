package com.sbkubric.robby.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sbkubric.robby.R
import com.sbkubric.robby.applets.bridge.callSetup
import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.SetupState
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.applets.SipApplet
import com.sbkubric.robby.core.applets.TelegramApplet
import com.sbkubric.robby.ui.BackTopBar
import com.sbkubric.robby.ui.BadgeTone
import com.sbkubric.robby.ui.StatusBadge
import com.sbkubric.robby.ui.appContainer
import com.sbkubric.robby.ui.setupStateLabel
import kotlinx.coroutines.launch

/** Local entry point for applets that require configuration. */
@Composable
fun ActiveAppletsScreen(onBack: () -> Unit, onSetupTelegram: () -> Unit) {
    val container = appContainer()
    val calls by container.callSettings.state.collectAsState()
    val callStatus by container.callStatus.collectAsState()
    var settingUpCalls by remember { mutableStateOf(false) }
    var disablingCalls by remember { mutableStateOf(false) }
    var callError by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    if (settingUpCalls) {
        val firmware by container.firmware.view.collectAsState()
        CallSettingsScreen(container.callSettings, callStatus, firmware.running) { settingUpCalls = false }
        return
    }
    val state by container.telegram.state.collectAsState(initial = SetupState.NOT_CONFIGURED)
    val settings by container.telegram.settings.collectAsState()
    val broken by container.telegram.brokenReason.collectAsState()
    val callSetup = callSetup(calls, callStatus)
    val mayOpenCalls = calls.loaded && !disablingCalls
    val openCalls = {
        callError = null
        settingUpCalls = true
    }

    Scaffold(topBar = { BackTopBar(stringResource(R.string.settings_applets), onBack) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.applets_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            appletsToSetUp(container.catalog).forEach { applet ->
                when (applet.id) {
                    TelegramApplet.ID -> SetupCard(
                        applet = applet,
                        state = state,
                        details = settings?.let { stringResource(R.string.applets_telegram_details, it.botUsername, it.groupTitle) },
                        problem = broken?.takeIf { state == SetupState.BROKEN }?.let { stringResource(R.string.applets_broken_reason, it) },
                        onSetup = onSetupTelegram,
                    )
                    SipApplet.ID -> SetupCard(applet, callSetup.sip, onSetup = openCalls, enabled = mayOpenCalls)
                    ExternalModuleApplet.ID -> SetupCard(applet, callSetup.module, onSetup = openCalls, enabled = mayOpenCalls)
                }
            }
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.calls_title), style = MaterialTheme.typography.titleMedium)
                    val configuration = calls.settings
                    val enabled = configuration?.enabled == true
                    Text(stringResource(when {
                        !calls.loaded -> R.string.calls_loading
                        enabled -> R.string.calls_on
                        else -> R.string.calls_off
                    }))
                    CallReadiness(callStatus, calls)
                    if (calls.storageError) CallError(R.string.calls_error_storage) else callError?.let { CallError(it) }
                    Button(onClick = openCalls, enabled = mayOpenCalls) { Text(stringResource(R.string.calls_setup)) }
                    if (configuration != null && enabled) {
                        TextButton(onClick = {
                            val revision = calls.revision
                            disablingCalls = true
                            scope.launch {
                                callError = container.callSettings.save(revision, configuration.copy(enabled = false)).messageId()
                                disablingCalls = false
                            }
                        }, enabled = !disablingCalls) { Text(stringResource(R.string.calls_disable)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupCard(
    applet: Applet, state: SetupState, details: String? = null, problem: String? = null, onSetup: () -> Unit, enabled: Boolean = true,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(applet.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (applet.isConnector) Text(stringResource(R.string.applets_connector), style = MaterialTheme.typography.labelMedium)
                StatusBadge(setupStateLabel(state), if (state == SetupState.WORKING) BadgeTone.GOOD else BadgeTone.BAD)
            }
            // SIP only starts scenarios.
            if (applet.actions.isNotEmpty()) Text(
                stringResource(R.string.applets_actions, applet.actions.joinToString(", ") { it.label }),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (details != null) Text(details, style = MaterialTheme.typography.bodyMedium)
            if (problem != null) Text(problem, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Button(onClick = onSetup, enabled = enabled) {
                Text(stringResource(if (state == SetupState.NOT_CONFIGURED) R.string.applets_setup else R.string.applets_setup_again))
            }
        }
    }
}
