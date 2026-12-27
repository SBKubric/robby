package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.log.ActivityLog
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareBundle
import com.sbkubric.robby.core.module.FirmwareImage
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant

/** The process's one [FirmwareUpdate] with its files, its rows in the activity log and its timer. It outlives every bridge. */
internal class ModuleFirmware(
    private val scope: CoroutineScope, log: ActivityLog, now: () -> Instant,
    /** Monotonic, the same as the link's. */
    private val elapsed: () -> Long,
    /** A file of the build, or null if there is none. */
    private val assets: (String) -> InputStream?,
    /** Whether the phone certainly has no call. */
    val calm: () -> Boolean,
    /** How long the timer may sleep without looking at [elapsed]. */
    private val maxWaitMillis: Long = 10_000,
) {
    private val journal = FirmwareJournal(scope, log, now)
    private val compatibility by lazy { ModuleCompatibility.parse(read("compatibility.json", ModuleCompatibility.MAX_BYTES)) }
    private val state = MutableStateFlow(FirmwareUpdate.View())
    val view: StateFlow<FirmwareUpdate.View> = state.asStateFlow()
    val updates = FirmwareUpdate({ compatibility }, journal::add, { state.value = it }, ::tickAt)
    private val bundled = scope.async(Dispatchers.IO, CoroutineStart.LAZY) {
        val bundle = FirmwareBundle.of(
            read("firmware.json", FirmwareBundle.MAX_MANIFEST_BYTES), read("robby_module.bin", FirmwareBundle.MAX_IMAGE_BYTES),
        )
        if (bundle == FirmwareBundle.Broken) journal.add(FirmwareUpdate.Entry(null, RunStatus.FAILED, FirmwareUpdate.BROKEN_IMAGE))
        (bundle as? FirmwareBundle.Ready)?.image.also(updates::offer)
    }

    /** For a bridge that is about to open, off the main thread. The image is read in the background, once per process. */
    fun prepare() {
        compatibility
        bundled.start()
    }

    /** The build's image, or null if there is none to use. */
    suspend fun image(): FirmwareImage? = bundled.await()

    /** One byte more than [limit] is enough to tell that a file is too long; an unreadable one is as good as an empty one. */
    private fun read(name: String, limit: Int): ByteArray? = try {
        assets("module/$name")?.use { source ->
            val bytes = ByteArrayOutputStream()
            val part = ByteArray(16_384)
            while (bytes.size() <= limit) {
                val count = source.read(part, 0, minOf(part.size, limit + 1 - bytes.size()))
                if (count < 0) break
                bytes.write(part, 0, count)
            }
            bytes.toByteArray()
        }
    } catch (_: IOException) {
        byteArrayOf()
    }

    private fun tickAt(time: Long) {
        scope.launch {
            // Android's clock goes on while the processor sleeps and delay() does not.
            while (true) delay((time - elapsed()).takeIf { it > 0 }?.coerceAtMost(maxWaitMillis) ?: break)
            updates.tick(elapsed())
        }
    }
}

/** Writes the update's entries in their order: one row for each attempt, changed in place. */
internal class FirmwareJournal(scope: CoroutineScope, private val log: ActivityLog, private val now: () -> Instant) {
    private val entries = Channel<FirmwareUpdate.Entry>(Channel.UNLIMITED)
    private var row: Pair<Long, Run>? = null

    init {
        scope.launch {
            guarded { closeInterrupted() }
            for (entry in entries) guarded { write(entry) }
        }
    }

    /** Any thread, without waiting. */
    fun add(entry: FirmwareUpdate.Entry) {
        entries.trySend(entry)
    }

    /** The attempt of a process that is gone will not end by itself, and nobody continues it. */
    private suspend fun closeInterrupted() {
        val last = log.lastExecuted(ID)?.takeIf { it.status == RunStatus.DONE && FirmwareUpdate.unfinished(it.message) } ?: return
        log.update(last.copy(status = RunStatus.FAILED, message = FirmwareUpdate.RESTARTED))
    }

    private suspend fun write(entry: FirmwareUpdate.Entry) {
        val known = row?.takeIf { it.first == entry.attempt }?.second
        if (known != null) return log.update(known.copy(status = entry.status, message = entry.text))
        val missedCall = entry.status == RunStatus.SKIPPED
        val added = log.add(Run(
            scenarioId = if (missedCall) "bridge" else ID, scenarioName = if (missedCall) "Мост внешнего модуля" else "Обновление прошивки модуля",
            time = now(), status = entry.status, message = entry.text,
        ))
        entry.attempt?.let { row = it to added }
    }

    /** A database error costs one entry, not the ones after it. */
    private suspend fun guarded(work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The update itself does not depend on the log.
        }
    }

    private companion object {
        const val ID = "module-firmware-update"
    }
}
