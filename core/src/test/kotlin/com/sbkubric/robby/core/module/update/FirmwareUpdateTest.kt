package com.sbkubric.robby.core.module.update

import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareIdentity
import com.sbkubric.robby.core.module.FirmwareImage
import com.sbkubric.robby.core.module.FirmwareRefusal
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareStatus.Phase
import com.sbkubric.robby.core.module.FirmwareVersion
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.RunningFirmware
import com.sbkubric.robby.core.module.firmwareImage
import com.sbkubric.robby.core.module.line
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Entry
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The update as the link, the bridge and the phone's call states drive it. No clock but [now], no threads. */
class FirmwareUpdateTest {
    private var now = 1_000L
    private var calm = true
    private val entries = mutableListOf<Entry>()
    private val wakes = mutableListOf<Long>()
    private var view = FirmwareUpdate.View()
    private val table = checkNotNull(javaClass.getResource("/module/compatibility.json")).readText()
    private var compatibility = ModuleCompatibility.parse(table.toByteArray())
    private val image = firmwareImage("0.2.0-rc2", size = 5_120)
    private val old = identity("0.2.0-rc1", "a")
    private var updates = create()

    private fun create(offered: FirmwareImage? = image) =
        FirmwareUpdate({ compatibility }, entries::add, { view = it }, wakes::add).apply { offer(offered); serving(true) }

    private fun identity(version: String, digit: String) = FirmwareIdentity(assertNotNull(FirmwareVersion.parse(version)), 5_000, digit.repeat(64))
    private fun entry(attempt: Long?, status: RunStatus, text: String) = Entry(attempt, status, text)

    // --- One side of a channel ---------------------------------------------------------------------------------------

    private var closes = 0
    private fun FirmwareUpdate.open(module: String, extended: Boolean) = open(module, extended, now) { closes++ }
    private fun FirmwareUpdate.Channel.next() = next(now) { calm }
    private fun FirmwareUpdate.Channel.mayBegin(calm: Boolean) = mayBegin(calm) { true }

    /** Up to the module's identity. */
    private fun open(running: FirmwareIdentity = old, module: String = A): FirmwareUpdate.Channel = updates.open(module, extended = true).apply {
        ready(now)
        assertEquals(ModuleControlType.FW_QUERY, next()?.type)
        assertTrue(info(running, now))
    }

    private fun FirmwareUpdate.Channel.begin(id: Long = 1): FirmwareUpdate.Channel = apply {
        val request = assertNotNull(next(), "No fw_begin")
        assertEquals(ModuleControlType.FW_BEGIN, request.type)
        assertContentEquals(FirmwareWire.begin(id, image.identity), request.body)
        assertTrue(mayBegin(calm = true))
    }

    private fun FirmwareUpdate.Channel.say(phase: Phase, next: Long = 0, id: Long = 1, at: Long = now) = status(FirmwareStatus(id, phase, null, next), at)
    private fun FirmwareUpdate.Channel.refuse(refusal: FirmwareRefusal, id: Long = 1) = status(FirmwareStatus(id, Phase.REFUSED, refusal, 0), now)

    private fun FirmwareUpdate.Channel.start(id: Long = 1) = begin(id).apply { assertTrue(say(Phase.READY, id = id)) }

    /** Blocks up to [until] bytes. */
    private fun FirmwareUpdate.Channel.send(from: Int = 0, until: Int = 5_120, id: Long = 1) = apply {
        for (offset in from until until step 512) {
            val request = assertNotNull(next())
            assertEquals(ModuleControlType.FW_DATA, request.type)
            assertContentEquals(FirmwareWire.data(id, offset.toLong(), image.block(offset)), request.body)
            assertNull(next(), "One request at a time")
            assertTrue(say(Phase.WRITTEN, offset + 512L, id))
        }
    }

    private fun FirmwareUpdate.Channel.end(id: Long = 1) = apply {
        val request = assertNotNull(next())
        assertEquals(ModuleControlType.FW_END, request.type)
        assertContentEquals(FirmwareWire.end(id), request.body)
    }

    private fun fail(channel: FirmwareUpdate.Channel = open()) {
        channel.start()
        channel.closed(now)
    }

    // --- Discovery ---------------------------------------------------------------------------------------------------

    @Test
    fun `the module is asked once per channel and only on an extended one`() {
        val plain = updates.open(A, extended = false)
        plain.ready(now)
        assertNull(plain.next())
        assertFalse(plain.info(old, now), "Nobody has asked")
        val channel = updates.open(A, extended = true)
        assertNull(channel.next(), "Not before hfp and call")
        assertFalse(channel.info(old, now))
        channel.ready(now)
        assertEquals(ModuleControlType.FW_QUERY, channel.next()?.type)
        assertNull(channel.next())
        assertTrue(channel.info(old, now))
        assertFalse(channel.info(old, now), "The second answer to one question")
    }

    @Test
    fun `another sum starts an update whatever the versions say, the same sum never does`() {
        for ((version, digit) in listOf("0.2.0-rc1" to "a", "0.2.0-rc2" to "b", "9.0.0" to "c")) {
            updates = create()
            assertEquals(ModuleControlType.FW_BEGIN, open(identity(version, digit)).next()?.type, version)
        }
        updates = create()
        val same = open(image.identity)
        repeat(3) { assertNull(same.next()) }
        val renamed = open(image.identity.copy(version = assertNotNull(FirmwareVersion.parse("0.2.0"))))
        assertNull(renamed.next(), "Only the sum counts")
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `without an image nothing begins and nothing is said`() {
        updates = create(offered = null)
        val channel = open()
        assertNull(channel.next())
        assertEquals(emptyList(), entries)
        updates.offer(image) // Read from the build a little later than the channel has opened.
        assertEquals(ModuleControlType.FW_BEGIN, channel.next()?.type)
    }

    @Test
    fun `a module that does not name its firmware in five seconds is an error told once and costs the bridge nothing`() {
        val error = entry(null, RunStatus.FAILED, "Модуль не сообщил правильные данные о своей прошивке. На этом подключении она не обновляется.")
        val tooOld = identity("0.1.9", "a") // If it were applied, the reason would be shown.
        val silent = asked()
        now += 4_999
        assertFalse(silent.expired(now))
        assertEquals(emptyList(), entries, "Not yet")
        now += 1
        repeat(2) { assertFalse(silent.expired(now), "The bridge keeps its channel") }
        assertEquals(listOf(error), entries)
        assertTrue(silent.info(tooOld, now))
        assertEquals(emptyList(), view.unavailable, "Too late to be believed")
        assertFalse(silent.info(tooOld, now), "The second answer to one question")
        assertNull(silent.next())
        assertNull(updates.bridgeRefusal())
        assertEquals(Turn.GRANTED, updates.bridge(7))
        updates.bridgeOver(7)

        val late = asked()
        assertTrue(late.info(tooOld, now + 5_000), "Seen before anyone has looked at the clock")
        assertNull(late.next())
        assertEquals(emptyList(), view.unavailable)
        assertEquals(listOf(error), entries, "Not again on every channel")
        open(image.identity)
        asked().expired(now + 5_000)
        assertEquals(listOf(error, error), entries, "It had answered meanwhile")
    }

    @Test
    fun `a missing answer is told once although the image is still being read`() {
        updates = create(offered = null)
        val channel = asked()
        now += 5_000
        assertFalse(channel.expired(now))
        assertEquals(1, entries.size)
        updates.offer(image)
        assertFalse(channel.expired(now + 1))
        assertTrue(channel.info(old, now + 1))
        asked().expired(now + 5_000)
        assertEquals(listOf(entry(null, RunStatus.FAILED, "Модуль не сообщил правильные данные о своей прошивке. На этом подключении она не обновляется.")), entries)
    }

    @Test
    fun `an identity that no image can have is no identity`() {
        val bad = listOf(
            old.copy(size = 287), old.copy(size = 0x1e0001), identity("0.0.0", "a"), identity("0.0.0-rc5", "a"),
        )
        for (running in bad) {
            updates = create()
            entries.clear()
            val channel = asked()
            assertTrue(channel.info(running, now), "$running")
            assertNull(channel.next(), "$running")
            assertEquals(listOf<Long?>(null) to RunStatus.FAILED, entries.map { it.attempt } to entries.first().status, "$running")
            assertEquals(Turn.GRANTED, updates.bridge(7), "$running")

            updates = create()
            open().start().send().end().closed(now)
            assertFalse(asked().info(running, now), "It proves nothing about the update, so ask on another channel")
            assertTrue(view.updating)
        }
        for (size in listOf(288L, 0x1e0000L)) {
            updates = create()
            assertEquals(ModuleControlType.FW_BEGIN, open(old.copy(size = size)).next()?.type)
        }
    }

    private fun asked() = updates.open(A, extended = true).apply {
        ready(now)
        next()
    }

    // --- The firmware for the owner ----------------------------------------------------------------------------------

    private val none = "Прошивка модуля: нет данных"
    private val oldLine = "Прошивка модуля: 0.2.0-rc1 · aaaaaaaa"
    private val newLine get() = "Прошивка модуля: 0.2.0-rc2 · ${image.identity.sha256.take(8)}"
    private fun line() = view.running.line()

    @Test
    fun `the owner sees what the module has named on its current or last connection`() {
        updates.chosen(A)
        assertEquals(none, line(), "The image of the build is not what the module runs")
        val channel = asked()
        assertEquals(none, line(), "Not answered yet")
        channel.info(old, now)
        assertEquals(oldLine, line())
        channel.closed(now)
        updates.open(A, extended = true).closed(now) // An attempt that has not come to a connection.
        assertEquals(oldLine, line())
        asked()
        assertEquals(none, line(), "It may have been flashed by wire meanwhile")
        open(image.identity)
        assertEquals(newLine, line())
        updates.chosen(A)
        assertEquals(newLine, line(), "The bridge has been restarted")
        updates.chosen(B)
        assertEquals(none, line(), "Another module, which has not been connected yet")
        val first = asked()
        open(image.identity)
        first.info(old, now)
        assertEquals(newLine, line(), "An answer of an earlier connection comes too late")
    }

    @Test
    fun `the line follows an update and a return to the old image`() {
        for ((running, expected) in listOf(image.identity to newLine, old to oldLine)) {
            updates = create()
            open().start().send().end().closed(now)
            assertEquals(oldLine, line())
            open(running)
            assertEquals(expected, line())
        }
    }

    @Test
    fun `an error takes the last value away`() {
        val errors = mapOf<String, (FirmwareUpdate.Channel) -> Unit>(
            "silence" to { it.expired(now + 5_000) }, "a late answer" to { it.info(old, now + 5_000) },
            "an impossible size" to { it.info(old.copy(size = 287), now) }, "an impossible version" to { it.info(identity("0.0.0", "a"), now) },
        )
        for ((case, error) in errors) {
            updates = create()
            open().closed(now)
            assertEquals(oldLine, line(), case)
            error(asked())
            assertEquals(none, line(), case)
        }
    }

    @Test
    fun `only a module that has refused the question does not name its version`() {
        open().closed(now)
        updates.open(A, extended = false).ready(now) // A call was going on, so nobody has asked.
        assertEquals(none, line())
        updates.refused(A)
        updates.open(A, extended = false).ready(now)
        assertEquals("Прошивка модуля: не сообщает версию", line())
        updates.headsetLost(A)
        open()
        assertEquals(oldLine, line(), "It has been flashed since")
    }

    // --- Compatibility -----------------------------------------------------------------------------------------------

    @Test
    fun `a firmware below the threshold is not updated and the reason is shown`() {
        val channel = open(identity("0.1.9", "a"))
        assertNull(channel.next())
        assertEquals(listOf(FirmwareUpdate.Unavailable("Обновление прошивки из Robby", "Недоступно: нужна прошивка модуля не ниже 0.2.0-rc1.")), view.unavailable)
        assertNull(updates.bridgeRefusal())
        channel.closed(now)
        assertEquals(FirmwareUpdate.View(), view.copy(running = RunningFirmware.Unknown))
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `a module without a number works at the lowest one and nobody is told to update it`() {
        updates.open(A, extended = false).ready(now)
        assertEquals(FirmwareUpdate.View(), view)
        assertNull(updates.bridgeRefusal())
    }

    @Test
    fun `a bridge that needs a newer firmware is off and says why`() {
        compatibility = ModuleCompatibility.parse(table.replace("0.0.0", "0.3.0").toByteArray())
        val reason = "Недоступно: нужна прошивка модуля не ниже 0.3.0."
        updates.open(A, extended = false).ready(now)
        assertEquals(reason, updates.bridgeRefusal())
        assertEquals(listOf(FirmwareUpdate.Unavailable("Мост входящих звонков", reason)), view.unavailable)
        open(identity("0.3.0", "a"))
        assertNull(updates.bridgeRefusal())
        assertEquals(emptyList(), view.unavailable)
    }

    @Test
    fun `a table that cannot be read turns both features off`() {
        compatibility = null
        val channel = open()
        assertNull(channel.next())
        assertNotNull(updates.bridgeRefusal())
        assertEquals(1, view.unavailable.size)
    }

    // --- The transfer ------------------------------------------------------------------------------------------------

    @Test
    fun `one attempt is one row from READY to the proof by a new channel`() {
        val channel = open().start()
        assertTrue(view.updating)
        channel.send()
        channel.end()
        assertTrue(view.transferring)
        now += 20_000
        assertTrue(channel.say(Phase.SWITCHING, 5_120))
        assertFalse(view.transferring, "The module needs this channel no longer")
        channel.closed(now)
        assertTrue(view.updating)
        assertTrue(updates.offers(A) { false }, "Whatever the calls are, the module is asked who it is")
        now += 30_000
        open(image.identity)
        val expected = listOf("Начато обновление прошивки модуля: 0.2.0-rc1 → 0.2.0-rc2.") +
            (10..100 step 10).map { "Передача прошивки модуля: $it %." } +
            "Образ прошивки модуля принят. Ожидается перезапуск модуля." + "Прошивка модуля обновлена: 0.2.0-rc2."
        assertEquals(expected.map { entry(1, RunStatus.DONE, it) }, entries)
        assertFalse(view.updating)
        assertEquals(Turn.GRANTED, updates.bridge(1))
    }

    @Test
    fun `progress is told at tens only, and a short tail is sent once`() {
        updates = create(firmwareImage("0.2.0-rc2", size = 1_300))
        val channel = open()
        channel.next()
        assertTrue(channel.mayBegin(true))
        channel.say(Phase.READY)
        for (written in listOf(512L, 1_024L, 1_300L)) {
            assertEquals(ModuleControlType.FW_DATA, channel.next()?.type)
            assertTrue(channel.say(Phase.WRITTEN, written))
        }
        assertEquals(ModuleControlType.FW_END, channel.next()?.type)
        assertEquals(listOf("30", "70", "100"), entries.drop(1).map { it.text.filter(Char::isDigit) })
    }

    @Test
    fun `every refusal ends the attempt once and says why, and the phone or the module closes`() {
        val phoneCloses = mapOf(
            FirmwareRefusal.UPDATE_BUSY to "модуль не готов к обновлению", FirmwareRefusal.SIZE to "размер образа недопустим",
            FirmwareRefusal.IMAGE to "образ недопустим", FirmwareRefusal.WRITE to "ошибка доступа к флеш-памяти",
            FirmwareRefusal.SHA to "не совпала контрольная сумма", FirmwareRefusal.BOOT_SELECT to "не выбран новый образ для загрузки",
        )
        val moduleCloses = mapOf(FirmwareRefusal.ORDER to "нарушен порядок передачи", FirmwareRefusal.TIMEOUT to "истёк срок передачи")
        val stages = mapOf<String, (FirmwareUpdate.Channel) -> Unit>(
            "begin" to { it.begin() }, "data" to { it.start(); it.next() }, "end" to { it.start().send().end() },
        )
        for ((refusal, reason) in phoneCloses + moduleCloses) for ((stage, reach) in stages) {
            val case = "$refusal at $stage"
            updates = create()
            entries.clear()
            val channel = open().also(reach)
            assertEquals(refusal in moduleCloses, channel.refuse(refusal), case)
            val last = entry(entries.last().attempt, RunStatus.FAILED, "Обновление прошивки модуля прервано: $reason.")
            assertEquals(last, entries.last(), case)
            assertNull(channel.next(), case)
            assertEquals(refusal !in moduleCloses, channel.expired(now + 1_999), case)
            assertTrue(channel.expired(now + 2_000), "$case: the module has two seconds")
            val told = entries.size
            channel.closed(now)
            assertEquals(told, entries.size, "$case: the closing is not a second failure")
            assertEquals(1, entries.map { it.attempt }.toSet().size, case)
            assertEquals(Turn.GRANTED, updates.bridge(1), case)
        }
    }

    @Test
    fun `a module that runs out of time says so without being asked`() {
        val channel = open().start()
        assertTrue(channel.refuse(FirmwareRefusal.TIMEOUT))
        assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.last().text)
        updates = create()
        assertFalse(open().start().refuse(FirmwareRefusal.TIMEOUT, id = 2), "Of another attempt")
    }

    @Test
    fun `an answer that does not fit the question ends the attempt and the channel`() {
        val wrong = mapOf<String, (FirmwareUpdate.Channel) -> Boolean>(
            "WRITTEN for begin" to { it.begin().say(Phase.WRITTEN, 512) }, "another id" to { it.begin().say(Phase.READY, id = 2) },
            "READY twice" to { it.start().say(Phase.READY) }, "a wrong offset" to { it.start().also { c -> c.next() }.say(Phase.WRITTEN, 1_024) },
            "WRITTEN twice" to { it.start().send(until = 512).say(Phase.WRITTEN, 512) },
            "SWITCHING before end" to { it.start().also { c -> c.next() }.say(Phase.SWITCHING, 5_120) },
            "CALL_BUSY for data" to { it.start().also { c -> c.next() }.refuse(FirmwareRefusal.CALL_BUSY) },
        )
        for ((case, act) in wrong) {
            updates = create()
            val channel = open()
            assertFalse(act(channel), case)
            assertEquals("Обновление прошивки модуля прервано: нарушен порядок передачи." to RunStatus.FAILED, entries.last().let { it.text to it.status }, case)
        }
        assertFalse(open().say(Phase.READY), "Nobody has asked")
    }

    @Test
    fun `begin and data have ten seconds each, by the time the answer came`() {
        for (stage in listOf("begin", "data")) {
            updates = create()
            val channel = open().begin()
            if (stage == "data") channel.apply { say(Phase.READY); next() }
            fun answer(at: Long) = if (stage == "data") channel.say(Phase.WRITTEN, 512, at = at) else channel.say(Phase.READY, at = at)
            assertFalse(channel.expired(now + 9_999), stage)
            assertFalse(answer(now + 10_000), stage)
            assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.last().text)

            updates = create()
            val punctual = open().begin()
            assertTrue(punctual.say(Phase.READY, at = now + 9_999))
            val silent = create().also { updates = it }.let { open().begin() }
            assertTrue(silent.expired(now + 10_000))
            assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.last().text)
        }
    }

    @Test
    fun `an answer that came a millisecond before its deadline counts however late it is applied`() {
        val ready = open().begin()
        val readyAt = ready.received { now + 9_999 }
        for (late in listOf(10_000L, 15_000L)) {
            updates.tick(now + late)
            assertFalse(ready.expired(now + late))
        }
        assertEquals(emptyList(), entries)
        assertTrue(ready.say(Phase.READY, at = readyAt))
        ready.applied()
        assertFalse(ready.expired(now + 15_000), "The next deadline counts from this answer")

        updates = create()
        open().start().send().end().closed(now)
        now += 399_000
        val next = asked()
        val infoAt = next.received { now + 999 }
        updates.tick(now + 7_000)
        assertFalse(next.expired(now + 7_000))
        assertTrue(next.info(image.identity, infoAt))
        next.applied()
        assertEquals("Прошивка модуля обновлена: 0.2.0-rc2.", entries.last().text)

        updates = create()
        entries.clear()
        val first = asked()
        val firstAt = first.received { now + 4_999 }
        assertFalse(first.expired(now + 9_000))
        assertTrue(first.info(old, firstAt))
        first.applied()
        assertFalse(first.expired(now + 9_000))
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `an answer that came at its deadline is no answer`() {
        for (timerFirst in listOf(true, false)) {
            updates = create()
            entries.clear()
            val channel = open().begin()
            if (timerFirst) updates.tick(now + 10_000)
            val at = channel.received { now + 10_000 }
            if (!timerFirst) updates.tick(now + 10_000)
            assertFalse(channel.say(Phase.READY, at = at))
            channel.applied()
            assertEquals(listOf(entry(1, RunStatus.FAILED, "Обновление прошивки модуля прервано: истёк срок передачи.")), entries)
        }
    }

    @Test
    fun `a deadline that has waited for something else to be applied is taken right after it`() {
        val channel = open().begin()
        channel.received { now + 9_999 } // A ping, for example.
        wakes.clear()
        updates.tick(now + 12_000)
        assertEquals(emptyList(), wakes, "No use in looking before that")
        channel.applied()
        assertEquals(listOf(now + 10_000), wakes)
        updates.tick(now + 12_000)
        assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.single().text)
    }

    @Test
    fun `an answer that came before the end of the channel is applied before it`() {
        val channel = open().start().send().end()
        val at = channel.received { now }
        channel.closed(now + 3_000)
        assertTrue(channel.say(Phase.SWITCHING, 5_120, at = at))
        channel.applied()
        assertFalse(updates.transferring())
        open(old)
        assertEquals("Модуль вернулся к прежней прошивке: 0.2.0-rc1.", entries.last().text)
    }

    /** Neither the link's worker nor its reader says anything any more: [FirmwareUpdate.tick] comes when it was asked for. */
    @Test
    fun `whatever has become of the channel's threads the line is free in time`() {
        val stages = mapOf<String, Pair<Long, (FirmwareUpdate.Channel) -> Unit>>(
            "begin" to (20_000L to { it.begin() }), "data" to (20_000L to { it.start(); it.next() }),
            "between two blocks" to (20_000L to { it.start().send(until = 512) }), "end" to (401_000L to { it.start().send().end() }),
            "a refusal" to (20_000L to { it.start(); it.refuse(FirmwareRefusal.ORDER) }),
        )
        for ((stage, case) in stages) {
            val (limit, reach) = case
            updates = create()
            entries.clear()
            wakes.clear()
            closes = 0
            val channel = open().also(reach)
            val from = now
            assertTrue(updates.bridge(7) != Turn.GRANTED, stage)
            while (wakes.isNotEmpty()) {
                now = maxOf(now, wakes.removeAt(0))
                updates.tick(now)
            }
            assertEquals(1, closes, "$stage: the timer closes the transport, since nobody else does")
            assertTrue(now - from in 1..limit, "$stage: ${now - from}")
            assertEquals(Turn.GRANTED, updates.bridge(8), stage)
            assertEquals(FirmwareUpdate.View(), view.copy(running = RunningFirmware.Unknown), stage)
            assertEquals(1, entries.count { it.status == RunStatus.FAILED }, stage)
            updates.bridgeOver(8)
            now += 5_000
            assertNull(channel.next(), "$stage: only a new channel may begin again")
            assertTrue(channel.expired(now), "$stage: if its worker wakes up after all")
            channel.closed(now)
            assertEquals(1, entries.count { it.status == RunStatus.FAILED }, stage)
        }
    }

    @Test
    fun `the whole transfer has 900 seconds however brisk its blocks are`() {
        val long = firmwareImage("0.2.0-rc2", size = 100 * 512)
        updates = create(long)
        val channel = open()
        channel.next()
        assertTrue(channel.mayBegin(true))
        assertTrue(channel.say(Phase.READY))
        val begun = now
        for (block in 0 until 90) {
            channel.next()
            now += 9_900
            assertTrue(channel.say(Phase.WRITTEN, (block + 1) * 512L))
        }
        channel.next()
        assertFalse(channel.expired(begun + 899_999))
        assertTrue(channel.expired(begun + 900_000))
        assertEquals("Обновление прошивки модуля прервано: истёк срок передачи.", entries.last().text)
    }

    @Test
    fun `a lost channel before end is one failure with one reason`() {
        for (reach in listOf<(FirmwareUpdate.Channel) -> Unit>({ it.begin() }, { it.start() }, { it.start().send(until = 2_560) }, { it.start().send() })) {
            updates = create()
            entries.clear()
            val channel = open().also(reach)
            channel.closed(now)
            channel.closed(now)
            assertEquals(1, entries.count { it.status == RunStatus.FAILED })
            assertEquals(entry(entries.last().attempt, RunStatus.FAILED, "Обновление прошивки модуля прервано: связь прервана."), entries.last())
            assertFalse(view.updating)
            assertFalse(updates.offers(A) { false }, "Nothing to find out")
        }
    }

    // --- After end ---------------------------------------------------------------------------------------------------

    @Test
    fun `the old image on a new channel means a return after SWITCHING and an unfinished update without it`() {
        for ((switched, text) in listOf(true to "Модуль вернулся к прежней прошивке: 0.2.0-rc1.", false to "Обновление не завершилось; работает прежняя прошивка модуля: 0.2.0-rc1.")) {
            for (late in listOf(333_000L, 363_000L, 399_999L)) {
                updates = create()
                val channel = open().start().send().end()
                if (switched) channel.say(Phase.SWITCHING, 5_120)
                channel.closed(now)
                now += late
                updates.tick(now)
                open(old)
                assertEquals(text to RunStatus.FAILED, entries.last().let { it.text to it.status }, "$late")
            }
        }
    }

    @Test
    fun `without an identity in 400 seconds nothing is claimed`() {
        for (switched in listOf(true, false)) {
            updates = create()
            val channel = open().start().send().end()
            if (switched) {
                now += 29_999
                channel.say(Phase.SWITCHING, 5_120)
            }
            channel.closed(now)
            val told = entries.size
            updates.tick(now + 399_999)
            assertEquals(told, entries.size)
            now += 400_000
            updates.tick(now)
            updates.tick(now)
            assertEquals(told + 1, entries.size)
            assertEquals("Не удалось подтвердить запуск новой прошивки модуля." to RunStatus.FAILED, entries.last().let { it.text to it.status })
            assertFalse(view.updating)
            open(image.identity)
            assertEquals(told + 1, entries.size, "What is running now is simply up to date")
        }
    }

    @Test
    fun `an identity that comes with the last millisecond gone is too late`() {
        open().start().send().end().closed(now)
        now += 400_000
        open(image.identity)
        assertEquals("Не удалось подтвердить запуск новой прошивки модуля.", entries.last().text)
    }

    @Test
    fun `a third image is an error and is updated in its turn`() {
        open().start().send().end().closed(now)
        val channel = open(identity("0.3.0", "c"))
        assertEquals("Модуль загрузил другую прошивку; результат обновления не подтверждён." to RunStatus.FAILED, entries.last().let { it.text to it.status })
        assertNull(channel.next(), "Not at once")
        now += 5_000
        channel.start()
        assertEquals("Начато обновление прошивки модуля: 0.3.0 → 0.2.0-rc2.", entries.last().text)
    }

    @Test
    fun `an unclear answer to end closes the channel and leaves the verdict to the next one`() {
        val unclear = mapOf<String, (FirmwareUpdate.Channel) -> Boolean>(
            "WRITTEN" to { it.say(Phase.WRITTEN, 5_120) }, "a wrong size" to { it.say(Phase.SWITCHING, 5_119) }, "CALL_BUSY" to { it.refuse(FirmwareRefusal.CALL_BUSY) },
            "too late" to { it.say(Phase.SWITCHING, 5_120, at = now + 30_000) }, "silence" to { !it.expired(now + 30_000) },
        )
        for ((case, act) in unclear) {
            updates = create()
            val channel = open().start().send().end()
            assertFalse(channel.expired(now + 29_999), case)
            val told = entries.size
            assertFalse(act(channel), case)
            channel.closed(now)
            assertEquals(told, entries.size, case)
            assertTrue(view.updating, case)
            open(image.identity)
            assertEquals("Прошивка модуля обновлена: 0.2.0-rc2.", entries.last().text, case)
        }
    }

    @Test
    fun `a new channel that does not name its image in time is closed to ask again`() {
        open().start().send().end().closed(now)
        val channel = updates.open(A, extended = true)
        channel.ready(now)
        channel.next()
        assertFalse(channel.info(image.identity, now + 5_000))
        val silent = updates.open(A, extended = true)
        silent.ready(now)
        silent.next()
        assertTrue(silent.expired(now + 5_000))
        assertEquals("Передача прошивки модуля: 100 %.", entries.last().text)
    }

    @Test
    fun `another module chosen meanwhile proves nothing about the first`() {
        open().start().send().end().closed(now)
        val other = open(image.identity, module = B)
        assertEquals("Не удалось подтвердить запуск новой прошивки модуля.", entries.last().text)
        assertNull(other.next())
        assertFalse(view.updating)
    }

    @Test
    fun `the rest after a failure counts from the outcome and not from the start of the attempt`() {
        open().start().send().end().closed(now)
        now += 100_000
        val other = open(module = B)
        assertEquals("Не удалось подтвердить запуск новой прошивки модуля.", entries.last().text)
        assertNull(other.next())
        now += 4_999
        assertNull(other.next())
        now += 1
        assertEquals(ModuleControlType.FW_BEGIN, other.next()?.type)
    }

    // --- Failures in a row -------------------------------------------------------------------------------------------

    @Test
    fun `three failures in a row are the end for this module until the process ends`() {
        repeat(3) { attempt ->
            val channel = open()
            if (attempt > 0) {
                assertNull(channel.next(), "Five seconds of rest")
                now += 5_000
            }
            fail(channel)
        }
        assertEquals("Обновление прошивки модуля прервано: связь прервана.", entries.last { it.attempt == 2L }.text)
        assertEquals(entry(3, RunStatus.FAILED, "Не удалось обновить прошивку модуля"), entries.last())
        now += 600_000
        repeat(3) { assertNull(open().next()) }
        assertEquals(3, entries.count { it.status == RunStatus.FAILED })
        assertEquals(Turn.GRANTED, updates.bridge(1), "The bridge works on")
        updates.bridgeOver(1)

        assertEquals(ModuleControlType.FW_BEGIN, open(module = B).next()?.type, "Another module has a count of its own")
        updates = create()
        open().start() // Another process.
    }

    @Test
    fun `the way back to a module does not forgive its failures, a success does`() {
        repeat(2) { fail().also { now += 5_000 } }
        open(image.identity, module = B)
        open().start().send().end().closed(now)
        open(image.identity) // The third one has worked.
        repeat(2) { fail().also { now += 5_000 } }
        assertTrue(entries.none { it.text == "Не удалось обновить прошивку модуля" })
        fail()
        assertEquals("Не удалось обновить прошивку модуля", entries.last().text)
    }

    // --- Calls -------------------------------------------------------------------------------------------------------

    @Test
    fun `an update waits for the phone, the module and the bridge`() {
        val channel = open()
        calm = false
        assertNull(channel.next())
        calm = true
        for (state in listOf(CallState.RINGING, CallState.OFFHOOK)) {
            updates.phone(state)
            assertNull(channel.next(), "$state")
            updates.phone(CallState.IDLE)
        }
        assertEquals(Turn.GRANTED, updates.bridge(7))
        assertNull(channel.next())
        updates.bridgeOver(8) // The late verdict on an earlier call.
        assertNull(channel.next())
        updates.bridgeOver(7)
        assertEquals(ModuleControlType.FW_BEGIN, channel.next()?.type)
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `a call that comes before the last check takes the line and nothing has begun`() {
        val takes = mapOf<String, () -> Unit>(
            "ringing" to { updates.phone(CallState.RINGING) }, "an outgoing call" to { updates.phone(CallState.OFFHOOK) },
            "the bridge" to { assertEquals(Turn.GRANTED, updates.bridge(7)) },
        )
        for ((case, take) in takes) {
            updates = create()
            val channel = open()
            assertNotNull(channel.next())
            take()
            assertFalse(channel.mayBegin(calm = true), case)
            assertEquals(Turn.GRANTED, updates.bridge(7), case)
            updates.bridgeOver(7)
            updates.phone(CallState.IDLE)
            channel.begin(id = 1) // The number has not been used.
        }
        val channel = create().also { updates = it }.let { open() }
        assertNotNull(channel.next())
        assertFalse(channel.mayBegin(calm = false))
        channel.closed(now)
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `a bridge that has been retired by the writer's last look begins nothing`() {
        val channel = open()
        assertNotNull(channel.next())
        assertFalse(channel.mayBegin(calm = true) { false })
        assertFalse(updates.transferring())
        assertEquals(Turn.GRANTED, updates.bridge(7))
        channel.closed(now)
        assertEquals(emptyList(), entries)
    }

    @Test
    fun `a call that is over before READY is told by READY and by nothing else`() {
        val missed = entry(null, RunStatus.SKIPPED, "Входящий звонок не обслужен мостом: обновляется прошивка модуля.")
        fun twoShortCalls(): FirmwareUpdate.Channel {
            updates = create()
            entries.clear()
            return open().begin().also {
                repeat(2) {
                    repeat(2) { updates.phone(CallState.RINGING) }
                    repeat(2) { updates.phone(CallState.IDLE) }
                }
                assertEquals(emptyList(), entries, "Nobody knows yet whether an update has kept them")
            }
        }
        val accepted = twoShortCalls()
        assertTrue(accepted.say(Phase.READY))
        accepted.closed(now)
        updates.phone(CallState.IDLE)
        assertEquals(listOf(missed, missed), entries.filter { it.status == RunStatus.SKIPPED })

        val busy = twoShortCalls()
        assertTrue(busy.refuse(FirmwareRefusal.CALL_BUSY))
        assertEquals(emptyList(), entries)
        busy.called(idle = true)
        busy.start(id = 2)
        assertEquals(1, entries.size, "Nor by the next attempt")

        twoShortCalls().closed(now)
        assertEquals(listOf(RunStatus.FAILED), entries.map { it.status })
    }

    @Test
    fun `CALL_BUSY gives the line back at once and is no attempt`() {
        val channel = open().begin()
        updates.phone(CallState.RINGING)
        assertEquals(Turn.WAIT, updates.bridge(7))
        assertTrue(channel.refuse(FirmwareRefusal.CALL_BUSY))
        assertEquals(Turn.GRANTED, updates.bridge(7))
        updates.bridgeOver(7)
        updates.phone(CallState.IDLE)
        assertEquals(emptyList(), entries)
        assertNull(channel.next(), "Only after the module has said that it is idle")
        channel.called(idle = false)
        assertNull(channel.next())
        channel.called(idle = true)
        channel.start(id = 2)
        assertEquals(1, entries.size)
        repeat(2) { // And it has not been counted.
            updates = updates.also { channel.closed(now) }
            now += 5_000
        }
        assertEquals("Обновление прошивки модуля прервано: связь прервана.", entries.last().text)
    }

    @Test
    fun `READY suppresses the call that came with it, once, until the phone is idle`() {
        val channel = open().begin()
        updates.phone(CallState.RINGING)
        assertEquals(Turn.WAIT, updates.bridge(7))
        channel.say(Phase.READY)
        repeat(2) { assertEquals(Turn.SUPPRESSED, updates.bridge(7)) }
        updates.phone(CallState.RINGING) // The same state with the number.
        channel.send(until = 512)
        channel.closed(now)
        assertEquals(Turn.SUPPRESSED, updates.bridge(8), "Not even after the update has ended")
        updates.phone(CallState.IDLE)
        assertEquals(0, entries.count { it.status == RunStatus.SKIPPED }, "The scenario's own row has said it")
        updates.phone(CallState.RINGING)
        assertEquals(Turn.GRANTED, updates.bridge(9), "The next call is served")
    }

    @Test
    fun `a call that no scenario has claimed is told once, however often its states come`() {
        open().start().send().end().closed(now) // The module restarts, there is no headset.
        repeat(2) { updates.phone(CallState.RINGING) }
        repeat(2) { updates.phone(CallState.OFFHOOK) }
        repeat(2) { updates.phone(CallState.IDLE) }
        val missed = entry(null, RunStatus.SKIPPED, "Входящий звонок не обслужен мостом: обновляется прошивка модуля.")
        assertEquals(listOf(missed), entries.filter { it.status == RunStatus.SKIPPED })
        updates.phone(CallState.OFFHOOK) // Our own call out.
        updates.phone(CallState.IDLE)
        updates.serving(false)
        updates.phone(CallState.RINGING) // Nobody would have bridged it.
        updates.phone(CallState.IDLE)
        assertEquals(1, entries.count { it.status == RunStatus.SKIPPED })
    }

    @Test
    fun `ringing alone does not stop an update`() {
        val channel = open().start().send(until = 1_024)
        updates.phone(CallState.RINGING)
        channel.called(idle = false)
        calm = false
        channel.send(from = 1_024)
        channel.end()
        assertTrue(channel.say(Phase.SWITCHING, 5_120))
    }

    // --- Offering the bit --------------------------------------------------------------------------------------------

    @Test
    fun `the bit is offered at rest, once to a module that refuses it, and again after a new headset connection`() {
        assertFalse(updates.offers(A) { false })
        assertTrue(updates.offers(A) { true })
        updates.refused(A)
        repeat(2) { assertFalse(updates.offers(A) { true }) }
        updates.headsetLost(A)
        assertTrue(updates.offers(A) { true })
        updates.refused(A)
        assertTrue(updates.offers(B) { true }, "Another module")
        assertTrue(updates.offers(A) { true }, "Chosen anew")
    }

    @Test
    fun `while the outcome is awaited a refusal proves nothing`() {
        open().start().send().end().closed(now)
        updates.refused(A)
        assertTrue(updates.offers(A) { false })
        now += 400_000
        updates.tick(now)
        assertFalse(updates.offers(A) { false })
        assertTrue(updates.offers(A) { true })
    }

    private companion object {
        const val A = "module A"
        const val B = "module B"
    }
}
