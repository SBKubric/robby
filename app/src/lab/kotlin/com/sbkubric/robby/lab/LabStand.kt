package com.sbkubric.robby.lab

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.sbkubric.robby.R
import com.sbkubric.robby.appContainer
import com.sbkubric.robby.applets.call.TelephonyCallState
import com.sbkubric.robby.checks.ServerPhoneChecks
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.concurrent.thread

/** [saved]: when the report on disk was last written; it also survives the process. */
internal data class LabUi(
    val running: Boolean = false, val progress: LabProgress? = null, val saved: Instant? = null, val firmware: LabFirmwareUi = LabFirmwareUi(),
)

/** The check of the firmware update. [problem]: the string that tells why there are no results. */
internal data class LabFirmwareUi(val running: Boolean = false, val results: List<LabFaultResult> = emptyList(), val problem: Int? = null)

/**
 * Owns the series, so it outlives the screen. The process is kept alive by the app's own always-on foreground service,
 * the processor by a wake lock for the length of the series.
 */
internal class LabStand private constructor(private val app: Context) {
    private val container = app.appContainer
    private val claim = LabClaim(container.appScope, { container.calls.hold(pausedText()) }, container.calls::resume, ::logPause)
    private val power = app.getSystemService(PowerManager::class.java)
    private val phone = TelephonyCallState(app)
    private val presence = LabPresence(claim, covered = {
        !power.isInteractive || phone.callState().let { it == CallState.RINGING || it == CallState.OFFHOOK }
    }, ::stop)
    private var shown = false
    private val bluetooth = LabBluetooth(app)
    private val file = File(app.noBackupFilesDir, "rfcomm-lab.csv")
    private val state = MutableStateFlow(LabUi(saved = savedAt()))
    private var lab: RfcommLab? = null
    private var firmwareCheck: FirmwareCheck? = null

    /** Before its [lab] exists it can only be told not to begin. */
    private class FirmwareCheck {
        var stopped = false
        var lab: FirmwareLab? = null
    }

    val ui: StateFlow<LabUi> = state.asStateFlow()

    val tuning: LabTuning = (app as LabApplication).moduleTuning

    /** Whether the bridge has let the module go; null while it is closing. */
    val bridgeHeld: StateFlow<Boolean?> = claim.granted

    @Synchronized
    fun enter(screen: Any) {
        shown = true
        presence.enter(screen)
    }

    @Synchronized
    fun leave(screen: Any) {
        shown = false
        presence.leave(screen)
        if (lab == null && firmwareCheck == null) bluetooth.close()
    }

    suspend fun device(): LabDevice = withContext(Dispatchers.IO) { bluetooth.look(address()) }

    fun batteryProblem(): ServerPhoneChecks.Result? =
        container.phoneChecks.evaluate(emptyList()).firstOrNull { it.check == ServerPhoneChecks.Check.BATTERY_OPTIMIZATION && !it.ok }

    /** Call from the visible screen: that is when Android lets the foreground service start. */
    @Synchronized
    fun start(series: LabSeries, holdActive: Boolean) {
        if (lab != null || firmwareCheck != null) return
        container.serviceLauncher.start()
        val started = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val address = address()
        val port = LabStreams(SystemClock::elapsedRealtime, { bluetooth.socket(address) }, ::raisePriority)
        var written = 0
        val next = RfcommLab(port, series, holdActive) { progress ->
            // Every finished run is on disk before the next one starts.
            if (progress.runs.size > written || (progress.report != null && written > 0)) {
                written = progress.runs.size
                write(progress.report ?: LabReport(series, holdActive, progress.runs, end = null, reopened = null, badRecord = false), started)
            }
            state.update { it.copy(progress = progress) }
        }
        lab = next
        claim.take(next)
        state.update { it.copy(running = true, progress = null) }
        val awake = power
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Robby:rfcomm-lab")
            .apply { setReferenceCounted(false) }
        awake.acquire(limitMs(series))
        thread(name = "Robby lab engine") {
            try {
                raisePriority()
                if (runBlocking { claim.await() }) {
                    bluetooth.look(address)
                    next.run()
                    port.awaitClosed() // The bridge needs the module's only channel.
                }
            } finally {
                finished(next)
                if (awake.isHeld) awake.release()
            }
        }
    }

    /** Against the ordinary firmware, over the bridge's own channel. Call from the visible screen, like [start]. */
    @Synchronized
    fun checkFirmware(faults: List<LabFault>) {
        if (lab != null || firmwareCheck != null) return
        container.serviceLauncher.start()
        val check = FirmwareCheck().also { firmwareCheck = it }
        claim.take(check)
        state.update { it.copy(firmware = LabFirmwareUi(running = true)) }
        val awake = power
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Robby:firmware-lab")
            .apply { setReferenceCounted(false) }
        awake.acquire(FirmwareLab.LIMIT_MS)
        thread(name = "Robby lab firmware") {
            var problem: Int? = null
            try {
                problem = runBlocking { container.firmware.image() }?.let { runCheck(check, it, faults) } ?: R.string.lab_firmware_no_image
            } finally {
                checked(check, problem.takeIf { it != 0 })
                if (awake.isHeld) awake.release()
            }
        }
    }

    /** The string of the problem, or 0. */
    private fun runCheck(check: FirmwareCheck, image: FirmwareImage, faults: List<LabFault>): Int {
        if (!runBlocking { claim.await() }) return R.string.lab_bridge_stuck
        val address = address()
        bluetooth.look(address)
        val next = FirmwareLab({ bluetooth.socket(address) }, image, SystemClock::elapsedRealtime, Thread::sleep) { results ->
            state.update { it.copy(firmware = it.firmware.copy(results = results)) }
        }
        synchronized(this) {
            if (check.stopped) return 0
            check.lab = next
        }
        val named = next.run(faults) != null
        next.awaitClosed() // The bridge needs the module's only channel.
        return if (named || synchronized(this) { check.stopped }) 0 else R.string.lab_firmware_no_module
    }

    @Synchronized
    private fun checked(done: FirmwareCheck, problem: Int?) {
        firmwareCheck = null
        if (!shown) bluetooth.close()
        claim.release(done)
        state.update { it.copy(firmware = it.firmware.copy(running = false, problem = problem)) }
    }

    @Synchronized
    fun stop() {
        lab?.stop()
        firmwareCheck?.let {
            it.stopped = true
            it.lab?.stop()
        }
    }

    @Synchronized
    private fun finished(done: RfcommLab) {
        lab = null
        if (!shown) bluetooth.close()
        claim.release(done)
        state.update { it.copy(running = false) }
    }

    /** False when the chosen place cannot be written. */
    suspend fun save(target: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val output = app.contentResolver.openOutputStream(target, "wt") ?: return@withContext false
            output.use { to -> file.inputStream().use { it.copyTo(to) } }
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun write(report: LabReport, started: Instant) {
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        try {
            val draft = File(file.path + ".new")
            draft.writeText(report.csv(started, version))
            if (draft.renameTo(file)) state.update { it.copy(saved = savedAt()) }
        } catch (_: IOException) {
            // No room: the table stays on the screen and the measurement goes on.
        }
    }

    private fun savedAt(): Instant? = file.lastModified().takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    /** The module chosen in the call settings; they are only read here. */
    private fun address(): String = container.callSettings.settings.value?.address.orEmpty()

    private fun pausedText(): String = app.getString(R.string.lab_bridge_paused)

    private fun logPause() {
        val time = container.clock.instant()
        container.appScope.launch {
            if (container.callSettings.state.first { it.loaded }.settings?.enabled != true) return@launch
            container.activityLog.add(
                Run(scenarioId = "bridge", scenarioName = "Мост внешнего модуля", time = time, status = RunStatus.DONE, message = pausedText() + "."),
            )
        }
    }

    private fun raisePriority() = Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

    companion object {
        @SuppressLint("StaticFieldLeak") // It holds the application context, which lives as long as the process.
        @Volatile private var instance: LabStand? = null

        fun of(context: Context): LabStand =
            instance ?: synchronized(this) { instance ?: LabStand(context.applicationContext).also { instance = it } }

        /** The planned length with room for every answer the engine may wait for. */
        internal fun limitMs(series: LabSeries): Long = series.waitMs + series.runs.sumOf { it.seconds * 1000L + 20_000L } + 60_000L
    }
}
