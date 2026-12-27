package com.sbkubric.robby.lab

import com.sbkubric.robby.applets.module.BytePipe
import com.sbkubric.robby.applets.module.ContractModule
import com.sbkubric.robby.applets.module.FirmwareFiles
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirmwareLabTest {
    private val new = FirmwareFiles("0.2.0-rc2", size = 6_000)
    private val old = FirmwareFiles("0.2.0-rc1", size = 6_000)

    /** A module that keeps section D, with its flash in memory. [wrong] breaks one rule of it. */
    private inner class Board(private val wrong: String = "") {
        @Volatile var running = old
        @Volatile var selections = 0
        val channels = AtomicInteger()
        @Volatile private var away = false

        fun socket() = object : LabSocket {
            private val toModule = BytePipe()
            private val toPhone = BytePipe()
            override val input: InputStream get() = toPhone.input
            override val output: OutputStream get() = toModule.output
            override fun connect() {
                val number = channels.incrementAndGet()
                if (away || wrong == "shut once" && number == 2) throw IOException("Synthetic")
                thread(isDaemon = true) {
                    try {
                        serve(ContractModule(toModule.input, toPhone.output)) { toModule.close() }
                    } catch (_: Throwable) {
                        // A record that ContractModule does not take: the module closes the channel.
                    } finally {
                        close()
                    }
                }
            }

            override fun close() {
                toModule.close()
                toPhone.close()
            }
        }

        private fun serve(module: ContractModule, hangUp: () -> Unit) {
            val extended = module.anySetup() == 0x80
            module.hello()
            module.finish()
            module.send("hfp", 0, byteArrayOf(1))
            module.send("call", 0, ByteArray(6))
            var id = 0
            var size = 0
            var sha = ""
            val slot = ByteArrayOutputStream()
            fun say(to: Int, phase: Int, code: Int, next: Int) =
                module.send("fw_status", 0, ByteBuffer.allocate(10).putInt(to).put(phase.toByte()).put(code.toByte()).putInt(next).array())
            while (true) {
                val command = module.control() ?: return
                val body = ByteBuffer.wrap(command.body)
                when (command.type) {
                    "ping" -> Unit
                    "fw_query" -> if (extended) module.send("fw_info", 0, running.info) else return
                    "fw_begin" -> {
                        val asked = body.int
                        if (asked == 0) return
                        val length = body.int
                        val sum = ByteArray(32).also(body::get).toHexString()
                        when {
                            id != 0 -> say(asked, 0x7f, 2, 0)
                            length > 0x1e0000 && wrong != "size" -> return say(asked, 0x7f, 3, 0).also { module.control() }
                            sum == running.sha -> return say(asked, 0x7f, 5, 0)
                            else -> {
                                id = asked
                                size = length
                                sha = sum
                                say(id, 1, 0, 0)
                            }
                        }
                    }
                    "fw_data" -> {
                        val asked = body.int
                        if (asked != id || body.int != slot.size()) {
                            say(asked, 0x7f, 5, 0)
                            do {
                                val more = if (wrong == "order") module.control() else null
                            } while (more != null)
                            return
                        }
                        val first = slot.size() == 0
                        slot.write(command.body, 8, command.body.size - 8)
                        if (first && String(command.body, 88, 12) != "robby_module") return say(id, 0x7f, 4, 0).also { module.control() }
                        if (wrong == "full") return say(id, 0x7f, 6, 0).also { module.control() }
                        if (wrong.startsWith("gone") && slot.size() == size) {
                            away = wrong == "gone for good"
                            hangUp()
                        }
                        say(id, 2, 0, slot.size())
                    }
                    "fw_end" -> {
                        away = wrong == "dead"
                        if (wrong == "deaf") return
                        if (slot.size() != size) return say(id, 0x7f, 5, 0)
                        val sum = MessageDigest.getInstance("SHA-256").digest(slot.toByteArray()).toHexString()
                        if (sum != sha && wrong != "sum") return say(id, 0x7f, 7, 0).also { module.control() }
                        selections++
                        running = if (wrong == "third") FirmwareFiles("0.3.0", size = 6_000) else new
                        return say(id, 3, 0, size)
                    }
                    else -> return
                }
            }
        }
    }

    private fun run(board: Board, faults: List<LabFault>): List<LabFaultResult> {
        var results = emptyList<LabFaultResult>()
        FirmwareLab(board::socket, new.image, { System.nanoTime() / 1_000_000 }, rest = {}) { results = it }.run(faults)
        return results
    }

    private val harmless = LabFault.entries - LabFault.LOST

    @Test
    fun `a right module passes every fault and keeps its image`() {
        val board = Board()
        val results = run(board, harmless)
        assertEquals(harmless.map { it to true }, results.map { it.fault to it.passed }, results.joinToString { "${it.fault} ${it.seen}" })
        assertEquals(listOf(0, old.version), listOf(board.selections, board.running.version))
        assertEquals(1 + 2 * harmless.size, board.channels.get(), "After every fault a new channel asks what is running")
        assertEquals(12, results.single { it.fault == LabFault.SHA }.rtt.size)
    }

    @Test
    fun `every fault works against a module that already runs the image of the build`() {
        val results = run(Board().apply { running = new }, harmless)
        assertTrue(results.all { it.passed == true }, results.joinToString { "${it.fault} ${it.seen}" })
        assertNull(run(Board().apply { running = new }, listOf(LabFault.LOST)).single().passed, "There is nothing to update")
    }

    @Test
    fun `a module that lets a mistake pass is found out`() {
        for ((wrong, fault) in listOf("size" to LabFault.SIZE, "sum" to LabFault.SHA, "order" to LabFault.OFFSET)) {
            assertEquals(false, run(Board(wrong), listOf(fault)).single().passed, wrong)
        }
    }

    @Test
    fun `a lost answer is passed only when the module has switched to the new image`() {
        val board = Board()
        val result = run(board, listOf(LabFault.LOST)).single()
        assertEquals(true to "обрыв; работает 0.2.0-rc2", result.passed to result.seen)
        assertEquals(1, board.selections)
    }

    @Test
    fun `the old image after a lost answer proves nothing and says so`() {
        val result = run(Board("deaf"), listOf(LabFault.LOST)).single()
        assertNull(result.passed, result.seen)
        assertEquals("обрыв; работает прежняя 0.2.0-rc1: модуль не получил команду завершения или не переключился", result.seen)
    }

    @Test
    fun `a command that could not be sent is not a lost answer`() {
        val result = run(Board("gone"), listOf(LabFault.LOST)).single()
        assertNull(result.passed, result.seen)
        assertEquals("команда завершения не отправлена; работает 0.2.0-rc1", result.seen)
    }

    /** The clock jumps over every rest, so that waiting for a module that has gone takes no time. */
    private fun runFast(board: Board, fault: LabFault): LabFaultResult {
        val rested = AtomicLong()
        var results = emptyList<LabFaultResult>()
        FirmwareLab(board::socket, new.image, { System.nanoTime() / 1_000_000 + rested.get() }, rest = { rested.addAndGet(it) }) { results = it }.run(listOf(fault))
        return results.single()
    }

    @Test
    fun `a command that could not be sent stays untried even if the module does not come back`() {
        val result = runFast(Board("gone for good"), LabFault.LOST)
        assertEquals("команда завершения не отправлена; прошивка не названа", result.seen)
        assertNull(result.passed)
    }

    @Test
    fun `a module that does not come back after the command has failed`() {
        val result = runFast(Board("dead"), LabFault.LOST)
        assertEquals(false to "обрыв; прошивка не названа", result.passed to result.seen)
    }

    @Test
    fun `a fault whose channel has not opened is untried`() {
        for (fault in listOf(LabFault.LOST, LabFault.SIZE)) {
            val result = runFast(Board("shut once"), fault)
            assertEquals(null to "канал не открылся; работает 0.2.0-rc1", result.passed to result.seen)
        }
    }

    @Test
    fun `a transfer that has not come to its end has not tried a lost answer`() {
        val result = runFast(Board("full"), LabFault.LOST)
        assertEquals(null to "7f/06; работает 0.2.0-rc1", result.passed to result.seen)
    }

    @Test
    fun `a module that runs something else after a lost answer has failed`() {
        assertEquals(false, run(Board("third"), listOf(LabFault.LOST)).single().passed)
    }

    @Test
    fun `without a module nothing is claimed`() {
        var time = 0L
        var tries = 0
        val lab = FirmwareLab({ tries++; throw IOException("Synthetic") }, new.image, { time }, rest = { time += it }) { error("Nothing to publish") }
        assertNull(lab.run(harmless))
        assertTrue(tries in 2..30, "$tries")
    }

    @Test
    fun `a stopped check does not go on to the next fault`() {
        val board = Board()
        lateinit var lab: FirmwareLab
        var results = emptyList<LabFaultResult>()
        lab = FirmwareLab(board::socket, new.image, { System.nanoTime() / 1_000_000 }, rest = {}) {
            results = it
            lab.stop()
        }
        lab.run(harmless)
        assertEquals(1, results.size)
    }
}
