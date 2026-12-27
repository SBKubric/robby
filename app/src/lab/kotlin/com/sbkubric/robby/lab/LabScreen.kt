package com.sbkubric.robby.lab

import android.Manifest
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.sbkubric.robby.R
import com.sbkubric.robby.checks.ServerPhoneChecks
import com.sbkubric.robby.ui.BadgeTone
import com.sbkubric.robby.ui.StatusBadge
import com.sbkubric.robby.ui.formatRunTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun LabScreen(stand: LabStand) {
    val ui by stand.ui.collectAsStateWithLifecycle()
    val held by stand.bridgeHeld.collectAsStateWithLifecycle()
    var device by remember { mutableStateOf<LabDevice?>(null) }
    var battery by remember { mutableStateOf<ServerPhoneChecks.Result?>(null) }
    var holdActive by rememberSaveable { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            battery = stand.batteryProblem()
            while (true) {
                device = stand.device()
                delay(1_000)
            }
        }
    }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val chooseFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { target ->
        if (target != null) scope.launch { saveMessage = if (stand.save(target)) R.string.lab_save_done else R.string.lab_save_failed }
    }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.lab_title)) }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.lab_intro), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (held == false) {
                    Text(stringResource(R.string.lab_bridge_stuck), color = MaterialTheme.colorScheme.error)
                } else {
                    Text(stringResource(if (held == true) R.string.lab_bridge_held else R.string.lab_bridge_releasing))
                }
                device?.let { DeviceState(it) { askPermission.launch(Manifest.permission.BLUETOOTH_CONNECT) } }
            }
            battery?.let { BatteryWarning(it) }

            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(holdActive, enabled = !ui.running, role = Role.Checkbox) { holdActive = it },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(holdActive, onCheckedChange = null, enabled = !ui.running)
                Text(stringResource(R.string.lab_hold_acl))
            }
            val ready = !ui.running && !ui.firmware.running && held != false && device?.let { it.permitted && it.selected } == true
            fun start(series: LabSeries) {
                saveMessage = null
                stand.start(series, holdActive)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { start(LabSeries.FULL) }, enabled = ready) { Text(stringResource(R.string.lab_full)) }
                OutlinedButton(onClick = { start(LabSeries.BASE) }, enabled = ready) { Text(stringResource(R.string.lab_base)) }
                OutlinedButton(onClick = stand::stop, enabled = ui.running) { Text(stringResource(R.string.lab_stop)) }
            }

            val progress = ui.progress
            if (progress?.report != null) SeriesEnd(progress.report) else if (ui.running) Phase(progress)
            if (progress != null && progress.runs.isNotEmpty()) {
                RunTable(progress.runs, progress.series.sco)
            }
            progress?.report?.takeIf { it.runs.isNotEmpty() }?.let { SeriesVerdict(it) }

            HorizontalDivider()
            FirmwareCheck(ui.firmware, ready, stand::checkFirmware, stand::stop)

            HorizontalDivider()
            BridgeSound(stand.tuning)

            ui.saved?.let { saved ->
                HorizontalDivider()
                Text(stringResource(R.string.lab_saved_at, formatRunTime(saved)))
                // Choosing a file covers the screen, and that would stop the series.
                Button(enabled = !ui.running, onClick = {
                    saveMessage = null
                    chooseFile.launch("robby-rfcomm-" + FILE_TIME.format(LocalDateTime.now()) + ".csv")
                }) { Text(stringResource(R.string.lab_save)) }
            }
            saveMessage?.let { Text(stringResource(it)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FirmwareCheck(ui: LabFirmwareUi, ready: Boolean, onStart: (List<LabFault>) -> Unit, onStop: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.lab_firmware_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.lab_firmware_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onStart(LabFault.entries - LabFault.LOST) }, enabled = ready) { Text(stringResource(R.string.lab_firmware_faults)) }
            OutlinedButton(onClick = { onStart(listOf(LabFault.LOST)) }, enabled = ready) { Text(stringResource(R.string.lab_firmware_lost)) }
            OutlinedButton(onClick = onStop, enabled = ui.running) { Text(stringResource(R.string.lab_stop)) }
        }
        if (ui.running) Text(stringResource(R.string.lab_firmware_running))
        ui.problem?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        for (result in ui.results) {
            Text(stringResource(result.fault.label), style = MaterialTheme.typography.labelLarge)
            val verdict = when (result.passed) {
                true -> R.string.lab_firmware_passed
                false -> R.string.lab_firmware_failed
                null -> R.string.lab_firmware_skipped
            }
            Text(
                stringResource(verdict, result.seen), style = MaterialTheme.typography.bodySmall,
                color = if (result.passed == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            result.rtt.sorted().takeIf { it.isNotEmpty() }?.let { times ->
                fun share(percent: Int) = times[(times.size - 1) * percent / 100]
                Text(stringResource(R.string.lab_firmware_rtt, share(50), share(95), times.last()), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun BridgeSound(tuning: LabTuning) {
    val chosen by tuning.chosen.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.lab_sound_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.lab_sound_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.lab_window))
        Choice(LabTuning.WINDOWS.toList(), chosen.window, tuning::setWindow) { "$it" }
        Text(stringResource(R.string.lab_boost))
        Choice(LabTuning.BOOSTS, chosen.boost, tuning::setBoost) { stringResource(R.string.lab_boost_value, if (it > 0) "+$it" else "$it") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choice(values: List<Int>, chosen: Int, onChoose: (Int) -> Unit, label: @Composable (Int) -> String) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (value in values) FilterChip(selected = value == chosen, onClick = { onChoose(value) }, label = { Text(label(value)) })
    }
}

@Composable
private fun DeviceState(device: LabDevice, onAskPermission: () -> Unit) {
    if (!device.permitted) {
        Text(stringResource(R.string.lab_no_permission), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = onAskPermission) { Text(stringResource(R.string.calls_request_bluetooth)) }
    } else if (!device.selected) {
        Text(stringResource(R.string.lab_no_module), color = MaterialTheme.colorScheme.error)
    } else {
        Text(stringResource(if (device.hfp) R.string.lab_hfp_on else R.string.lab_hfp_off))
        Text(stringResource(if (device.sco) R.string.lab_sco_on else R.string.lab_sco_off))
    }
}

@Composable
private fun BatteryWarning(problem: ServerPhoneChecks.Result) {
    val context = LocalContext.current
    Column {
        Text(stringResource(problem.check.problem), color = MaterialTheme.colorScheme.error)
        val fix = problem.fix
        if (fix is ServerPhoneChecks.Fix.Open) {
            TextButton(onClick = {
                try {
                    context.startActivity(fix.intent)
                } catch (_: ActivityNotFoundException) {
                    // The same setting is in the app's page of Android's settings.
                }
            }) { Text(stringResource(R.string.check_fix)) }
        }
    }
}

@Composable
private fun Phase(progress: LabProgress?) {
    val current = progress?.current
    val text = when (progress?.phase) {
        null -> stringResource(R.string.lab_phase_starting)
        LabPhase.WAITING -> stringResource(
            when {
                !progress.connected -> R.string.lab_phase_connecting
                progress.series.sco -> R.string.lab_phase_waiting
                else -> R.string.lab_phase_waiting_base
            },
        )
        LabPhase.RUNNING -> if (current == null) "" else stringResource(
            R.string.lab_phase_running, progress.runs.size + 1, progress.series.runs.size, current.spec.mode,
            (current.app?.elapsedMs ?: 0) / 1000, current.spec.seconds,
        )
        LabPhase.PAUSE, LabPhase.FINISHED -> stringResource(R.string.lab_phase_pause)
        LabPhase.REOPENING -> stringResource(R.string.lab_phase_reopening)
    }
    Text(text, style = MaterialTheme.typography.titleMedium)
    current?.app?.let {
        Text(stringResource(R.string.lab_live, it.sent, it.records, percent(it.skipShare(current.spec.periodMs)), it.depth, it.rttP95))
    }
}

@Composable
private fun SeriesEnd(report: LabReport) {
    val message = when (report.end) {
        LabSeriesEnd.DONE, null -> R.string.lab_end_done
        LabSeriesEnd.STOPPED -> R.string.lab_end_stopped
        LabSeriesEnd.SCO_CHANGED -> if (report.series.sco) R.string.lab_end_sco_lost else R.string.lab_end_sco_up
        LabSeriesEnd.LINK_LOST -> R.string.lab_end_link
        LabSeriesEnd.NO_CALL -> if (report.series.sco) R.string.lab_end_no_call else R.string.lab_end_silent
        LabSeriesEnd.NO_LINK -> R.string.lab_end_no_link
        LabSeriesEnd.NO_STATE -> R.string.lab_end_no_state
    }
    Text(stringResource(message), style = MaterialTheme.typography.titleMedium)
    report.reopened?.let { Text(stringResource(if (it) R.string.lab_end_link_reopened else R.string.lab_end_link_failed)) }
    if (report.badRecord) Text(stringResource(R.string.lab_bad_record), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun RunTable(runs: List<LabRunResult>, sco: Boolean) {
    Text(stringResource(R.string.lab_table), style = MaterialTheme.typography.titleMedium)
    Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TableRow(HEADERS.map { stringResource(it) }, header = true)
        runs.forEach { result ->
            val worst = result.worst()
            TableRow(
                listOf(
                    result.spec.mode.toString(),
                    stringResource(R.string.lab_cell_pair, result.app.elapsedMs / 1000, result.spec.seconds),
                    stringResource(R.string.lab_cell_pair, result.app.sent, result.app.records),
                    percent(worst.skipShare),
                    stringResource(R.string.lab_cell_rtt, worst.rttP50, worst.rttP95, worst.rttP99, worst.rttMax),
                    worst.gapMax.toString(),
                    result.app.depthMax.toString(),
                ),
            ) { RunGrade(result, sco) }
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, header: Boolean = false, last: (@Composable () -> Unit)? = null) {
    val style = if (header) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        cells.forEachIndexed { index, text -> Text(text, Modifier.width(WIDTHS[index].dp), style = style) }
        last?.invoke()
    }
}

@Composable
private fun RunGrade(result: LabRunResult, sco: Boolean) {
    val grade = result.grade(sco)
    val label = when (result.end) {
        LabRunEnd.LINK_LOST -> R.string.lab_run_lost
        LabRunEnd.STOPPED, LabRunEnd.SCO_CHANGED -> R.string.lab_run_aborted
        LabRunEnd.NO_ACK -> R.string.lab_run_no_ack
        LabRunEnd.REJECTED -> R.string.lab_run_rejected
        LabRunEnd.NO_STATS, LabRunEnd.DONE -> when (grade) {
            LabGrade.A -> R.string.lab_grade_a
            LabGrade.B -> R.string.lab_grade_b
            LabGrade.FAIL -> R.string.lab_grade_fail
            null -> if (result.end == LabRunEnd.NO_STATS) R.string.lab_run_no_stats else R.string.lab_grade_none
        }
    }
    StatusBadge(stringResource(label), when (grade) {
        LabGrade.A -> BadgeTone.GOOD
        LabGrade.FAIL -> BadgeTone.BAD
        LabGrade.B, null -> BadgeTone.NEUTRAL
    })
}

@Composable
private fun SeriesVerdict(report: LabReport) {
    val verdict = stringResource(
        when (report.verdict()) {
            LabVerdict.FIT -> R.string.lab_verdict_fit
            LabVerdict.COMPRESSED -> R.string.lab_verdict_compressed
            LabVerdict.UNFIT -> R.string.lab_verdict_unfit
            LabVerdict.INSUFFICIENT -> R.string.lab_verdict_insufficient
            LabVerdict.BASE -> R.string.lab_verdict_base
        },
    )
    Text(stringResource(R.string.lab_verdict, verdict), style = MaterialTheme.typography.titleMedium)
    // Mode 6 is meant to sleep; sniff matters only where audio would flow.
    if (report.runs.any { it.sniffSeen && it.spec.mode != 6 }) Text(stringResource(R.string.lab_note_sniff))
    Text(stringResource(R.string.lab_note_trace), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun percent(share: Double): String = String.format(Locale.getDefault(), "%.2f %%", share * 100)

private val HEADERS = listOf(
    R.string.lab_col_mode, R.string.lab_col_time, R.string.lab_col_records, R.string.lab_col_skipped, R.string.lab_col_rtt,
    R.string.lab_col_gap, R.string.lab_col_depth, R.string.lab_col_verdict,
)
private val WIDTHS = listOf(44, 72, 108, 64, 148, 84, 60, 84)
private val FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.ROOT)
