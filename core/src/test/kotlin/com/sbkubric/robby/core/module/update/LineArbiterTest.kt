package com.sbkubric.robby.core.module.update

import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareIdentity
import com.sbkubric.robby.core.module.FirmwareRefusal
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareStatus.Phase
import com.sbkubric.robby.core.module.FirmwareVersion
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.firmwareImage
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Dialling
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Line
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One line for the bridge, the reverse bridge and the update, and what the reverse bridge asks of the channel. */
class LineArbiterTest {
    private var now = 1_000L
    private val table = """{"schema":1,"features":[{"id":"incoming_bridge","nameRu":"Мост","minFirmware":"0.0.0"},
        {"id":"firmware_update","nameRu":"Обновление","minFirmware":"0.2.0-rc1"},{"id":"reverse_bridge","nameRu":"Обратный мост","minFirmware":"0.2.0-rc1"}]}"""
    private var compatibility = ModuleCompatibility.parse(table.toByteArray())
    private var view = FirmwareUpdate.View()
    private val entries = mutableListOf<FirmwareUpdate.Entry>()
    private val wakes = mutableListOf<Long>()
    private val old = identity("0.2.0-rc1", "a")
    private var updates = create()

    private fun create() = FirmwareUpdate({ compatibility }, entries::add, { view = it }, wakes::add).apply { offer(firmwareImage("0.2.0-rc2", size = 1_024)); serving(true) }
    private fun identity(version: String, digit: String) = FirmwareIdentity(assertNotNull(FirmwareVersion.parse(version)), 5_000, digit.repeat(64))
    private fun open(running: FirmwareIdentity? = old) = updates.open(A, extended = true, now).apply {
        ready(now)
        next(now) { true }
        running?.let { assertTrue(info(it, now)) }
    }

    @Test
    fun `an update that has not begun gives way and one that has begun does not`() {
        val channel = open()
        assertEquals(ModuleControlType.FW_BEGIN, channel.next(now) { true }?.type)
        assertEquals(Line.GRANTED, updates.reserveReverse(-1))
        assertFalse(channel.mayBegin(calm = true) { true }, "The writer comes too late")
        assertNull(channel.next(now) { true }, "The line is taken")
        updates.bridgeOver(-1)
        assertEquals(ModuleControlType.FW_BEGIN, channel.next(now) { true }?.type)
        assertTrue(channel.mayBegin(calm = true) { true })
        assertEquals(Line.UPDATING, updates.reserveReverse(-2))
        channel.status(FirmwareStatus(1, Phase.READY, null, 0), now)
        assertEquals(Line.UPDATING, updates.reserveReverse(-2))
        channel.next(now) { true }
        channel.closed(now)
        assertEquals(Line.GRANTED, updates.reserveReverse(-2))
    }

    @Test
    fun `an update whose module is away to restart keeps the line`() {
        val channel = open()
        channel.next(now) { true }
        channel.mayBegin(calm = true) { true }
        channel.status(FirmwareStatus(1, Phase.READY, null, 0), now)
        for (sent in listOf(512L, 1_024L)) {
            channel.next(now) { true }
            channel.status(FirmwareStatus(1, Phase.WRITTEN, null, sent), now)
        }
        channel.next(now) { true }
        channel.closed(now)
        assertEquals(Line.UPDATING, updates.reserveReverse(-1))
        open()
        assertEquals(Line.GRANTED, updates.reserveReverse(-1))
    }

    @Test
    fun `CALL_BUSY frees the line for the reverse bridge at once`() {
        val channel = open()
        channel.next(now) { true }
        channel.mayBegin(calm = true) { true }
        channel.status(FirmwareStatus(1, Phase.REFUSED, FirmwareRefusal.CALL_BUSY, 0), now)
        assertEquals(Line.GRANTED, updates.reserveReverse(-1))
    }

    @Test
    fun `one bridge at a time, whichever way it goes`() {
        open()
        assertEquals(Turn.GRANTED, updates.bridge(7))
        assertEquals(Line.BUSY, updates.reserveReverse(-1))
        updates.bridgeOver(7)
        assertEquals(Line.GRANTED, updates.reserveReverse(-1))
        assertEquals(Line.BUSY, updates.reserveReverse(-2))
        updates.bridgeOver(-2) // It has got nothing, so it gives nothing back.
        assertEquals(Line.BUSY, updates.reserveReverse(-3))
    }

    @Test
    fun `the line of a lost call is free at its limit, neither earlier nor later, whoever is still there`() {
        val channel = open()
        updates.limitReverse(500) // Nobody has it.
        updates.reserveReverse(-1)
        wakes.clear()
        updates.limitReverse(40_000, owner = -2)
        assertEquals(emptyList(), wakes, "Another one's")
        updates.limitReverse(34_000, owner = -1)
        updates.limitReverse(35_000)
        updates.tick(6_000) // Asked for already, for the channel.
        assertEquals(listOf(34_000L), wakes)
        updates.tick(33_999)
        assertEquals(Line.BUSY, updates.reserveReverse(-2))
        assertNull(channel.next(33_999) { true }, "Nor does an update begin")
        updates.tick(34_000)
        assertEquals(Line.GRANTED, updates.reserveReverse(-2))
        updates.bridgeOver(-1) // The lost owner comes back at last.
        updates.tick(90_000)
        assertEquals(Line.BUSY, updates.reserveReverse(-3), "The next one has no limit yet")
        updates.limitReverse(91_000)
        updates.bridgeOver(-2)
        assertEquals(Line.GRANTED, updates.reserveReverse(-3), "Given back earlier")
        updates.tick(91_000)
        assertEquals(Line.BUSY, updates.reserveReverse(-4))
    }

    @Test
    fun `a call on the phone is a busy line and comes before an update`() {
        val channel = open()
        for (state in listOf(CallState.RINGING, CallState.OFFHOOK)) {
            updates.phone(state)
            assertEquals(Line.BUSY, updates.reserveReverse(-1), "$state")
        }
        updates.phone(CallState.IDLE)
        channel.next(now) { true }
        channel.mayBegin(calm = true) { true }
        updates.phone(CallState.RINGING)
        assertEquals(Line.BUSY, updates.reserveReverse(-1))
    }

    @Test
    fun `only a module that has named a new enough firmware on this very channel can dial`() {
        assertEquals(Dialling.UNKNOWN, updates.dialling())
        val channel = open(running = null)
        assertEquals(Dialling.UNKNOWN, channel.dialling())
        channel.info(old, now)
        assertEquals(listOf(Dialling.READY, Dialling.READY), listOf(channel.dialling(), updates.dialling()))
        channel.closed(now)
        assertEquals(Dialling.UNKNOWN, updates.dialling())
        assertEquals(Dialling.UNKNOWN, updates.open(A, extended = true, now).dialling(), "What the last channel has said does not count")
        assertEquals(Dialling.OUTDATED, open(identity("0.1.9", "a")).dialling())
        assertEquals(listOf("Обновление", "Обратный мост"), view.unavailable.map { it.name })
        assertEquals("Недоступно: нужна прошивка модуля не ниже 0.2.0-rc1.", view.unavailable.last().reason)
        val nameless = open(running = null)
        nameless.expired(now + 5_000)
        assertEquals(Dialling.UNKNOWN, nameless.dialling())
        compatibility = null
        assertEquals(Dialling.UNKNOWN, open().dialling())
    }

    @Test
    fun `a module that does not know the offer is outdated and one that was not asked is unknown`() {
        val plain = updates.open(A, extended = false, now).apply { ready(now) }
        assertEquals(Dialling.UNKNOWN, plain.dialling())
        updates.refused(A)
        val legacy = updates.open(A, extended = false, now).apply { ready(now) }
        assertEquals(Dialling.OUTDATED, legacy.dialling())
        assertEquals(listOf("Обратный мост"), view.unavailable.map { it.name })
    }

    // --- The probe that a call has put off ---------------------------------------------------------------------------

    private var calm = true
    private var reconnects = 0
    private fun probe() = updates.probe(A, now, { calm }) { reconnects++ }
    private fun plain() = updates.open(A, extended = false, now).apply { ready(now); called(idle = true) }

    @Test
    fun `a channel opened during a call is opened again once after a second of quiet`() {
        val channel = plain()
        calm = false
        repeat(3) { assertFalse(probe()); now += 1_000 }
        calm = true
        assertFalse(probe())
        now += 999
        assertFalse(probe())
        now += 1
        assertTrue(probe())
        assertFalse(probe())
        assertEquals(1, reconnects)
        assertEquals(Dialling.UNKNOWN, channel.dialling())
        channel.closed(now)
        assertTrue(updates.offers(A) { calm })
    }

    @Test
    fun `any sign of a call begins the second of quiet anew`() {
        val signs = mapOf<String, (FirmwareUpdate.Channel) -> Unit>(
            "the phone" to { updates.phone(CallState.RINGING); updates.phone(CallState.IDLE) }, "the module" to { it.called(idle = false); it.called(idle = true) },
            "a bridge" to { updates.bridge(7); updates.bridgeOver(7) }, "a reverse bridge" to { updates.reserveReverse(-1); updates.bridgeOver(-1) },
        )
        for ((case, sign) in signs) {
            updates = create()
            reconnects = 0
            val channel = plain()
            probe()
            now += 900
            sign(channel)
            assertFalse(probe(), case)
            now += 999
            assertFalse(probe(), case)
            now += 1
            assertTrue(probe(), case)
        }
    }

    @Test
    fun `nothing is opened again while the line is taken, for an old module or without need`() {
        val cases = mapOf<String, () -> Unit>(
            "a bridge" to { plain(); updates.bridge(7) }, "a reverse bridge" to { plain(); updates.reserveReverse(-1) },
            "an old module" to { updates.refused(A); plain() }, "an extended channel" to { open() }, "no first reports" to { updates.open(A, extended = false, now) },
            "a closed channel" to { plain().closed(now) }, "a call on the phone" to { plain(); updates.phone(CallState.OFFHOOK) },
        )
        for ((case, prepare) in cases) {
            updates = create()
            reconnects = 0
            prepare()
            repeat(4) { assertFalse(probe(), case); now += 1_000 }
            assertEquals(0, reconnects, case)
        }
    }

    @Test
    fun `a call that comes while Android is being asked stops the probe`() {
        plain()
        probe()
        now += 1_000
        assertFalse(updates.probe(A, now, { updates.phone(CallState.RINGING); true }) { reconnects++ })
        assertEquals(0, reconnects)
    }

    // --- A GSM call during the reverse bridge ------------------------------------------------------------------------

    private val missed = FirmwareUpdate.Entry(null, RunStatus.SKIPPED, "Входящий GSM-вызов не обслужен: идёт обратный мост.")

    @Test
    fun `a GSM call that comes during the reverse bridge is told once, when the phone is idle again`() {
        updates.reserveReverse(-1)
        updates.phone(CallState.OFFHOOK) // The call that the module has dialled.
        updates.phone(CallState.RINGING)
        updates.phone(CallState.OFFHOOK)
        updates.phone(CallState.RINGING)
        updates.bridgeOver(-1)
        assertEquals(Turn.SUPPRESSED, updates.bridge(7), "Not even after the reverse bridge has ended")
        assertEquals(emptyList(), entries)
        updates.phone(CallState.IDLE)
        assertEquals(emptyList(), entries, "The run of the scenario has told it")
        assertEquals(Turn.GRANTED, updates.bridge(8))
        updates.bridgeOver(8)
        updates.reserveReverse(-2)
        updates.phone(CallState.RINGING)
        updates.phone(CallState.IDLE)
        assertEquals(listOf(missed), entries)
        updates.serving(false)
        updates.phone(CallState.RINGING)
        updates.phone(CallState.IDLE)
        assertEquals(1, entries.size, "No bridge, nothing missed")
    }

    @Test
    fun `a scenario tells about the missed call instead`() {
        assertFalse(updates.missedByReverse())
        updates.phone(CallState.RINGING)
        assertFalse(updates.missedByReverse())
        updates.phone(CallState.IDLE)
        updates.reserveReverse(-1)
        updates.phone(CallState.OFFHOOK)
        assertFalse(updates.missedByReverse(), "Only its own call")
        updates.phone(CallState.RINGING)
        assertTrue(updates.missedByReverse())
        updates.phone(CallState.IDLE)
        assertEquals(emptyList(), entries)
        updates.bridgeOver(-1)
        assertFalse(updates.missedByReverse())
    }

    @Test
    fun `the call of the bridge itself is not a missed one`() {
        updates.phone(CallState.RINGING)
        updates.bridge(7)
        assertEquals(Line.BUSY, updates.reserveReverse(-1))
        updates.phone(CallState.OFFHOOK)
        updates.phone(CallState.IDLE)
        assertEquals(emptyList(), entries)
    }

    private companion object { const val A = "module-a" }
}
