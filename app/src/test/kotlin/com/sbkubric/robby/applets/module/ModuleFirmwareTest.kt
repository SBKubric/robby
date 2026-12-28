package com.sbkubric.robby.applets.module

import com.sbkubric.robby.applets.bridge.CallStatus
import com.sbkubric.robby.applets.bridge.LineWait
import com.sbkubric.robby.applets.bridge.callStatus
import com.sbkubric.robby.applets.bridge.notServed
import com.sbkubric.robby.applets.call.phoneCalm
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.log.ActivityLog
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareRefusal
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Entry
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModuleFirmwareTest {
    private class Log(vararg initial: Run) : ActivityLog {
        val rows = MutableStateFlow(initial.toList())
        var broken = false
        override suspend fun add(run: Run): Run {
            if (broken) throw IOException("Synthetic")
            return run.copy(id = rows.value.size + 1L).also { rows.value += it }
        }
        override suspend fun update(run: Run) { rows.value = rows.value.map { if (it.id == run.id) run else it } }
        override suspend fun pending(): List<Run> = emptyList()
        override fun observeRecent(): Flow<List<Run>> = rows
        override fun observeLastRuns(): Flow<Map<String, Run>> = error("Not asked for")
        override suspend fun lastExecuted(scenarioId: String): Run? = rows.value.lastOrNull { it.scenarioId == scenarioId && it.status != RunStatus.SKIPPED }
        override suspend fun prune(olderThan: Instant, keepNewest: Int) = Unit
        suspend fun until(condition: (List<Run>) -> Boolean): List<Run> = withTimeout(2_000) { rows.first(condition) }
    }

    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val time = AtomicLong(1_000)
    private val opened = ConcurrentLinkedQueue<String>()
    private val files = FirmwareFiles()
    private val old = FirmwareFiles("0.2.0-rc1")

    @AfterTest
    fun stop() = scope.cancel()

    private fun firmware(log: ActivityLog, assets: Map<String, ByteArray?>) = ModuleFirmware(
        scope, log, { Instant.ofEpochSecond(5) }, time::get,
        assets = { name -> opened += name; assets[name]?.let(::ByteArrayInputStream) }, calm = { true }, maxWaitMillis = 5,
    )

    private fun complete() = mapOf(
        "module/robby_module.bin" to files.file, "module/firmware.json" to files.manifest, "module/compatibility.json" to FirmwareFiles.compatibility,
    )

    private fun run(text: String?, status: RunStatus = RunStatus.DONE, id: Long = 1) =
        Run("module-firmware-update", "Обновление прошивки модуля", Instant.EPOCH, status, text, id = id)

    // --- The log -----------------------------------------------------------------------------------------------------

    @Test
    fun `one attempt keeps one row, whatever comes between`() = runBlocking {
        val log = Log()
        val journal = FirmwareJournal(scope, log) { Instant.ofEpochSecond(5) }
        journal.add(Entry(1, RunStatus.DONE, "Начато"))
        journal.add(Entry(null, RunStatus.SKIPPED, FirmwareUpdate.SUPPRESSED))
        journal.add(Entry(1, RunStatus.DONE, "Передача"))
        journal.add(Entry(1, RunStatus.FAILED, "Прервано"))
        journal.add(Entry(2, RunStatus.FAILED, "Ещё раз"))
        val rows = log.until { it.size == 3 }
        assertEquals(listOf("Прервано" to RunStatus.FAILED, FirmwareUpdate.SUPPRESSED to RunStatus.SKIPPED, "Ещё раз" to RunStatus.FAILED), rows.map { it.message to it.status })
        assertEquals(listOf("module-firmware-update", "bridge", "module-firmware-update"), rows.map { it.scenarioId })
        assertEquals(setOf(Instant.ofEpochSecond(5)), rows.map { it.time }.toSet())
    }

    @Test
    fun `a new process ends the row that the last one has left`() = runBlocking {
        for (text in listOf("Начато обновление прошивки модуля: 0.2.0-rc1 → 0.2.0-rc2.", "Передача прошивки модуля: 40 %.", "Образ прошивки модуля принят. Ожидается перезапуск модуля.")) {
            val log = Log(run(text))
            FirmwareJournal(scope, log) { Instant.now() }
            val row = log.until { it.single().message != text }.single()
            assertEquals("Обновление прошивки модуля прервано перезапуском Robby" to RunStatus.FAILED, row.message to row.status)
        }
        for (finished in listOf(run("Прошивка модуля обновлена: 0.2.0-rc2."), run("Не удалось обновить прошивку модуля", RunStatus.FAILED))) {
            val log = Log(finished)
            FirmwareJournal(scope, log) { Instant.now() }.add(Entry(1, RunStatus.DONE, "Начато"))
            assertEquals(finished, log.until { it.size == 2 }.first())
        }
    }

    @Test
    fun `a log that fails once does not silence the next row`() = runBlocking {
        val log = Log().apply { broken = true }
        val journal = FirmwareJournal(scope, log) { Instant.now() }
        journal.add(Entry(1, RunStatus.DONE, "Начато"))
        Thread.sleep(50)
        log.broken = false
        journal.add(Entry(1, RunStatus.DONE, "Передача"))
        assertEquals("Передача", log.until { it.isNotEmpty() }.single().message)
    }

    // --- The files ---------------------------------------------------------------------------------------------------

    private fun FirmwareUpdate.Channel.mayBegin(calm: Boolean) = mayBegin(calm) { true }
    private fun ModuleFirmware.discovered(): FirmwareUpdate.Channel = updates.open("module", extended = true, time.get()).apply {
        ready(time.get())
        assertEquals(ModuleControlType.FW_QUERY, next(time.get(), { true })?.type)
        assertTrue(info(FirmwareWire.info(old.info), time.get()))
    }

    private fun await(condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + 2_000_000_000
        while (!condition()) if (System.nanoTime() > end) return false else Thread.sleep(2)
        return true
    }

    @Test
    fun `the image is read once, only when a bridge asks for it`() = runBlocking {
        val log = Log()
        val firmware = firmware(log, complete())
        assertEquals(emptyList(), opened.toList(), "Robby without calls reads nothing")
        repeat(3) { firmware.prepare() }
        val channel = firmware.discovered()
        assertTrue(await { channel.next(time.get(), { true }) != null })
        assertEquals(complete().keys, opened.toSet())
        assertEquals(3, opened.size)
        assertEquals(emptyList(), log.rows.value)
    }

    @Test
    fun `a build without the image says nothing and updates nothing`() = runBlocking {
        val log = Log()
        val firmware = firmware(log, mapOf("module/compatibility.json" to FirmwareFiles.compatibility))
        firmware.prepare()
        assertTrue(await { opened.size == 3 })
        Thread.sleep(50)
        val channel = firmware.discovered()
        assertNull(channel.next(time.get(), { true }))
        assertNull(firmware.updates.bridgeRefusal())
        assertEquals(emptyList(), log.rows.value)
    }

    @Test
    fun `half of the files or a damaged one is told once`() = runBlocking {
        val damaged = files.file.copyOf().also { it[900]++ }
        for (bad in listOf(complete() - "module/firmware.json", complete() - "module/robby_module.bin", complete() + ("module/robby_module.bin" to damaged))) {
            val log = Log()
            val firmware = firmware(log, bad)
            repeat(2) { firmware.prepare() }
            log.until { it.isNotEmpty() }
            assertNull(firmware.discovered().next(time.get(), { true }))
            assertEquals(listOf("Не удалось прочитать образ прошивки модуля из Robby." to RunStatus.FAILED), log.rows.value.map { it.message to it.status })
        }
    }

    @Test
    fun `a file that is too long is not read to its end`() = runBlocking {
        val log = Log()
        val endless = object : InputStream() {
            var count = 0L
            override fun read(): Int = 0.also { count++ }
        }
        val firmware = ModuleFirmware(scope, log, { Instant.now() }, time::get, assets = { if (it.endsWith(".bin")) endless else ByteArrayInputStream(files.manifest) }, calm = { true })
        firmware.prepare()
        log.until { it.isNotEmpty() }
        assertTrue(endless.count <= 0x1e0000 + 1L, "${endless.count}")
    }

    @Test
    fun `the outcome is decided in time without any channel`() = runBlocking {
        val log = Log()
        val firmware = firmware(log, complete())
        firmware.prepare()
        val channel = firmware.discovered()
        assertTrue(await { channel.next(time.get(), { true }) != null })
        assertTrue(channel.mayBegin(true))
        fun say(phase: FirmwareStatus.Phase, next: Long) = assertTrue(channel.status(FirmwareStatus(1, phase, null, next), time.get()))
        say(FirmwareStatus.Phase.READY, 0)
        for (written in listOf(512L, 1_024L, 1_300L)) {
            assertNotNull(channel.next(time.get(), { true }))
            say(FirmwareStatus.Phase.WRITTEN, written)
        }
        assertEquals(ModuleControlType.FW_END, channel.next(time.get(), { true })?.type)
        channel.closed(time.get())
        time.addAndGet(399_999)
        Thread.sleep(50)
        assertTrue(firmware.view.value.updating, "Not yet")
        time.addAndGet(1)
        val row = log.until { it.lastOrNull()?.status == RunStatus.FAILED }.single()
        assertEquals("Не удалось подтвердить запуск новой прошивки модуля.", row.message)
        assertFalse(firmware.view.value.updating)
    }

    // --- The phone and the bridge -----------------------------------------------------------------------------------

    @Test
    fun `only a phone that certainly has no call is calm`() {
        assertTrue(phoneCalm({ CallState.IDLE }, { false }))
        assertFalse(phoneCalm({ CallState.IDLE }, { true }), "A call of another app")
        for (state in listOf(CallState.RINGING, CallState.OFFHOOK, null)) assertFalse(phoneCalm({ state }, { false }), "$state")
        assertFalse(phoneCalm({ CallState.IDLE }, { throw SecurityException() }))
        assertFalse(phoneCalm({ throw IllegalStateException() }, { false }))
    }

    @Test
    fun `a call waits for the module's answer without losing its own time`() {
        val updates = FirmwareUpdate({ ModuleCompatibility.parse(FirmwareFiles.compatibility) }, {}).apply { offer(files.image) }
        val channel = updates.open("module", true, 0).apply {
            ready(0)
            next(0) { true }
            info(FirmwareWire.info(old.info), 0)
            next(0) { true }
            mayBegin(true)
        }
        updates.phone(CallState.RINGING)
        val wait = LineWait(updates, run = 7, now = 100)
        assertEquals(Turn.WAIT, wait.turn(9_000))
        assertFalse(wait.over(10_499))
        assertTrue(channel.status(FirmwareStatus(1, FirmwareStatus.Phase.REFUSED, FirmwareRefusal.CALL_BUSY, 0), 9_000))
        assertEquals(Turn.GRANTED, wait.turn(9_010))
        assertFalse(wait.over(10_499))
        assertTrue(wait.over(10_500), "And then the module's ring has its usual 1.5 s")
        assertTrue(LineWait(updates, run = 8, now = 100).over(1_600))
    }

    @Test
    fun `the row of the scenario itself tells why its call was not served`() {
        val row = Run("home", "Дом", Instant.EPOCH, RunStatus.FAILED, "Выполнение действия прервано.", id = 19)
        assertEquals(row.copy(status = RunStatus.SKIPPED, message = "Входящий звонок не обслужен мостом: обновляется прошивка модуля."), notServed(row))
        assertEquals("Входящий GSM-вызов не обслужен: идёт обратный мост.", notServed(row, FirmwareUpdate.REVERSED).message)
    }

    @Test
    fun `the restart of the module is not shown as a fault`() {
        val busy = FirmwareUpdate.View(updating = true)
        assertEquals(CallStatus(sipReady = true, updating = true), callStatus(true, false, ModuleClosure.CLOSED, busy))
        assertEquals(CallStatus(moduleProblem = ModuleClosure.NOT_RELEASED, updating = true), callStatus(false, false, ModuleClosure.NOT_RELEASED, busy))
        val missing = listOf(FirmwareUpdate.Unavailable("Мост", "Недоступно"))
        assertEquals(CallStatus(moduleReady = true, unavailable = missing), callStatus(false, true, null, FirmwareUpdate.View(unavailable = missing)))
        assertEquals(CallStatus(moduleProblem = ModuleClosure.CLOSED), callStatus(false, false, ModuleClosure.CLOSED, FirmwareUpdate.View()))
    }

    // --- The bit in SETUP --------------------------------------------------------------------------------------------

    @Test
    fun `a module that refuses the bit leaves no complaint, no lost window and no count`() {
        val health = ModuleHealth()
        repeat(4) { assertTrue(health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, window = 9, extended = true, headsetKept = true)) }
        assertNull(health.problem)
        assertEquals(9, health.window(9))
        assertFalse(health.mayOpen(999), "The usual second between two channels")
        assertFalse(health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, window = 9), "Now the window is in question")
        assertEquals(ModuleClosure.CLOSED, health.problem)
        assertEquals(6, health.window(9))
    }

    @Test
    fun `any other loss of a channel with the bit is an ordinary one`() {
        for (reason in ModuleClosure.entries - ModuleClosure.CLOSED) {
            val health = ModuleHealth()
            assertFalse(health.closed(reason, greeted = false, now = 0, window = 9, extended = true, headsetKept = true), "$reason")
            assertEquals(reason, health.problem)
            assertEquals(9, health.window(9))
        }
        val health = ModuleHealth()
        assertFalse(health.closed(ModuleClosure.CLOSED, greeted = true, now = 0, window = 9, extended = true, headsetKept = true))
        assertFalse(health.closed(ModuleClosure.CLOSED, greeted = false, now = 0, window = 9, extended = true, headsetKept = false))
        assertEquals(ModuleClosure.CLOSED, health.problem)
        assertEquals(9, health.window(9), "It may have been the bit")
    }
}
