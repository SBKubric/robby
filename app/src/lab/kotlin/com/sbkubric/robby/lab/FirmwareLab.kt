package com.sbkubric.robby.lab

import com.sbkubric.robby.R
import com.sbkubric.robby.applets.module.ChannelLife
import com.sbkubric.robby.core.module.FirmwareBundle
import com.sbkubric.robby.core.module.FirmwareIdentity
import com.sbkubric.robby.core.module.FirmwareImage
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.ModuleChannel
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.ModuleHandshake
import com.sbkubric.robby.core.module.ModuleWireException
import com.sbkubric.robby.core.module.ModuleWireSession
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

private const val CLOSED = "закрыт"
private const val CUT = "обрыв"
private const val NOT_SENT = "команда завершения не отправлена"
private const val NOT_OPENED = "канал не открылся"

/** A deliberate mistake of the phone and [expected], what a right module does about it. */
internal enum class LabFault(val label: Int, val expected: String) {
    SIZE(R.string.lab_fault_size, "7f/03"),
    RUNNING(R.string.lab_fault_running, "7f/05, $CLOSED"),
    ZERO_ID(R.string.lab_fault_zero, CLOSED),
    BAD_TAG(R.string.lab_fault_tag, CLOSED),
    NO_BIT(R.string.lab_fault_no_bit, CLOSED),
    OFFSET(R.string.lab_fault_offset, "7f/05, $CLOSED"),
    FOREIGN_ID(R.string.lab_fault_foreign, "7f/05, $CLOSED"),
    EARLY_END(R.string.lab_fault_early_end, "7f/05, $CLOSED"),
    SECOND_BEGIN(R.string.lab_fault_second, "7f/02, 02"),
    PROJECT(R.string.lab_fault_project, "7f/04"),
    SHA(R.string.lab_fault_sha, "7f/07"),
    CUT_0(R.string.lab_fault_cut_0, CUT),
    CUT_10(R.string.lab_fault_cut_10, CUT),
    CUT_90(R.string.lab_fault_cut_90, CUT),
    CUT_100(R.string.lab_fault_cut_100, CUT),

    /** The only one that really updates the module, or not: the phone goes away right after `fw_end`. */
    LOST(R.string.lab_fault_lost, CUT),
}

/** [passed]: null if the fault could not be tried. [seen]: codes of the protocol and a few words; never bodies or addresses. */
internal class LabFaultResult(val fault: LabFault, val passed: Boolean?, val seen: String, val rtt: List<Long> = emptyList())

/**
 * Tries mistakes on a module with the ordinary firmware, one channel each, and asks on a new channel what is running after
 * every one. The bridge must have let the module go. Runs on the calling thread; use an instance once.
 */
internal class FirmwareLab(
    private val socket: () -> LabSocket, private val image: FirmwareImage, private val clock: () -> Long,
    private val rest: (Long) -> Unit, private val publish: (List<LabFaultResult>) -> Unit,
) {
    private class Reply(val text: String, val next: Long = 0)

    private val file = ByteArrayOutputStream().also { all ->
        for (offset in 0 until image.identity.size.toInt() step FirmwareWire.BLOCK_BYTES) all.write(image.block(offset))
    }.toByteArray()

    /** Not the running image, whatever that is, and never a right one either. */
    private val wrongSum = image.identity.run { copy(sha256 = sha256.dropLast(1) + if (sha256.last() == '0') '1' else '0') }
    private val results = mutableListOf<LabFaultResult>()
    private var last: ChannelLife? = null
    @Volatile private var stopped = false
    @Volatile private var current: Wire? = null

    /** Any thread. */
    fun stop() {
        stopped = true
        current?.close()
    }

    /** After [run]: returns when the module's only channel is free for someone else, if ever. */
    fun awaitClosed() {
        last?.awaitTransportClosed()
    }

    /** The image that the module ran before the first fault, or null if it has not named any: then nothing has been tried. */
    fun run(faults: List<LabFault>): FirmwareIdentity? {
        val before = identify(ANSWER_LIMIT_MS) ?: return null
        var running = before
        for (fault in faults) {
            if (stopped) break
            if (fault == LabFault.LOST && running.sha256 == image.identity.sha256) {
                results += LabFaultResult(fault, passed = null, "образ этой сборки уже работает")
            } else {
                val (seen, rtt) = channel(extended = fault != LabFault.NO_BIT) { attempt(it, fault) to it.rtt.toList() } ?: (NOT_OPENED to emptyList())
                if (stopped) break
                if (fault == LabFault.LOST) rest(RESTART_MS) // Until then the old image may still be there to answer.
                val after = identify(if (fault == LabFault.LOST) OUTCOME_LIMIT_MS else ANSWER_LIMIT_MS)
                val lost = fault == LabFault.LOST && seen == CUT
                val passed = when {
                    seen == NOT_OPENED -> null
                    fault != LabFault.LOST -> seen == fault.expected && after == running
                    // No answer has been lost, so nothing has been tried, whatever the module runs or does not name now.
                    !lost || after == running -> null
                    else -> after == image.identity
                }
                val state = when {
                    after == null -> "прошивка не названа"
                    lost && after == running -> "работает прежняя ${after.version}: модуль не получил команду завершения или не переключился"
                    else -> "работает ${after.version}"
                }
                results += LabFaultResult(fault, passed, "$seen; $state", rtt)
                running = after ?: running
            }
            publish(results.toList())
        }
        return before
    }

    private fun identify(limit: Long): FirmwareIdentity? {
        val until = clock() + limit
        while (!stopped) {
            channel(extended = true) { it.ask() }?.let { return it }
            if (clock() >= until) return null
        }
        return null
    }

    /** Null if there is no channel or [work] has got no answer to go on with. */
    private fun <T : Any> channel(extended: Boolean, work: (Wire) -> T?): T? {
        last?.let {
            it.awaitTransportClosed()
            rest(PAUSE_MS)
        }
        return try {
            Wire(socket(), extended).use {
                current = it
                if (stopped || !it.open()) null else work(it)
            }
        } catch (_: IOException) {
            if (last == null) rest(PAUSE_MS)
            null
        } catch (_: RuntimeException) {
            null // A withdrawn permission or a removed device.
        } finally {
            current = null
        }
    }

    private fun attempt(wire: Wire, fault: LabFault): String? {
        if (fault == LabFault.NO_BIT) return wire.request(ModuleControlType.FW_QUERY, byteArrayOf()).text
        val running = wire.ask() ?: return null
        fun begin(identity: FirmwareIdentity, id: Long = 1) = wire.request(ModuleControlType.FW_BEGIN, FirmwareWire.begin(id, identity)).text
        /** Everything after a `fw_begin` that must have been accepted. */
        fun begun(act: () -> String): String = begin(wrongSum).let { if (it == READY) act() else it }
        fun refused(text: String) = if (text == ORDER) "$text, ${wire.closing()}" else text
        fun data(offset: Int, id: Long = 1) = wire.request(ModuleControlType.FW_DATA, FirmwareWire.data(id, offset.toLong(), image.block(offset))).text
        fun cut(percent: Int) = begun { transfer(wire, file, (image.identity.size * percent / 100).toInt()) ?: CUT }
        return when (fault) {
            LabFault.SIZE -> begin(wrongSum.copy(size = FirmwareBundle.MAX_IMAGE_BYTES + 1L))
            LabFault.RUNNING -> refused(begin(running))
            LabFault.ZERO_ID -> begin(wrongSum, id = 0)
            LabFault.BAD_TAG -> wire.request(ModuleControlType.FW_BEGIN, FirmwareWire.begin(1, wrongSum), damaged = true).text
            LabFault.OFFSET -> begun { refused(data(offset = FirmwareWire.BLOCK_BYTES)) }
            LabFault.FOREIGN_ID -> begun { refused(data(offset = 0, id = 2)) }
            LabFault.EARLY_END -> begun { refused(wire.request(ModuleControlType.FW_END, FirmwareWire.end(1)).text) }
            LabFault.SECOND_BEGIN -> begun { begin(wrongSum, id = 2) + ", " + data(offset = 0) }
            LabFault.PROJECT -> {
                val foreign = file.copyOf().also { it[PROJECT_AT] = 'x'.code.toByte() }
                val identity = image.identity.copy(sha256 = MessageDigest.getInstance("SHA-256").digest(foreign).toHexString())
                begin(identity).let { if (it == READY) transfer(wire, foreign, foreign.size) ?: end(wire) else it }
            }
            LabFault.SHA -> begun { transfer(wire, file, file.size) ?: end(wire) }
            LabFault.CUT_0 -> cut(0)
            LabFault.CUT_10 -> cut(10)
            LabFault.CUT_90 -> cut(90)
            LabFault.CUT_100 -> cut(100)
            LabFault.LOST -> begin(image.identity).let { first ->
                if (first != READY) return first
                transfer(wire, file, file.size) ?: if (wire.send(ModuleControlType.FW_END, FirmwareWire.end(1))) CUT else NOT_SENT
            }
            LabFault.NO_BIT -> error("Handled above")
        }
    }

    private fun end(wire: Wire): String = wire.request(ModuleControlType.FW_END, FirmwareWire.end(1), END_LIMIT_MS).text

    /** Null once everything up to [until] has been confirmed; otherwise the answer that has stopped it. */
    private fun transfer(wire: Wire, bytes: ByteArray, until: Int): String? {
        var offset = 0
        while (offset < until) {
            val block = bytes.copyOfRange(offset, minOf(offset + FirmwareWire.BLOCK_BYTES, bytes.size))
            val from = clock()
            val reply = wire.request(ModuleControlType.FW_DATA, FirmwareWire.data(1, offset.toLong(), block))
            offset += block.size
            if (reply.text != WRITTEN) return reply.text
            if (reply.next != offset.toLong()) return "02 с чужим смещением"
            wire.rtt += clock() - from
        }
        return null
    }

    /** One channel. The caller reads and asks; a second thread sends the pings and ends a wait that takes too long. */
    private inner class Wire(private val socket: LabSocket, private val extended: Boolean) : AutoCloseable {
        private val life = ChannelLife().also { last = it }
        private lateinit var input: InputStream
        private lateinit var session: ModuleWireSession
        @Volatile private var until = Long.MAX_VALUE
        @Volatile private var ready = false
        @Volatile private var late = false
        private var reported = false
        val rtt = mutableListOf<Long>()

        fun open(): Boolean {
            if (!life.open(socket::close, probe = { socket.input.available() }, connect = socket::connect)) return false
            input = socket.input.buffered()
            until = clock() + HANDSHAKE_LIMIT_MS
            thread(isDaemon = true, name = "Robby lab firmware pings", block = ::watch)
            val key = ByteArray(ModuleHandshake.MODULE_KEY_BYTES).also(SecureRandom()::nextBytes)
            ModuleChannel.TO_MODULE.write(socket.output, ModuleChannel.setup(key, ModuleChannel.FIRST_WINDOW, extended))
            session = ModuleHandshake.accept(key, Lines(), Records())
            session.firmware = true // Even without the bit: asking all the same is one of the faults.
            ready = true
            val known = mutableSetOf<ModuleControlType>()
            while (!known.containsAll(FIRST_REPORTS)) known += (frame() ?: return false).type
            return true
        }

        private fun watch() {
            var pingAt = clock() + PING_MS
            while (!life.stopped) {
                if (clock() >= until) {
                    late = true
                    return close()
                }
                if (ready && clock() >= pingAt) {
                    send(ModuleControlType.PING, byteArrayOf())
                    pingAt += PING_MS
                }
                Thread.sleep(50)
            }
        }

        /** Null at the end of the channel, whoever has closed it. */
        private fun frame(): ModuleControlFrame? = try {
            var frame: ModuleControlFrame? = null
            while (frame == null) {
                val record = ModuleChannel.FROM_MODULE.read(input) ?: break
                if (record.type == ModuleChannel.LINE) frame = session.readControl(ModuleChannel.checkLine(record.body).inputStream())
            }
            frame
        } catch (e: ModuleWireException) {
            throw e
        } catch (_: IOException) {
            null
        }

        fun ask(): FirmwareIdentity? {
            until = clock() + INFO_LIMIT_MS
            send(ModuleControlType.FW_QUERY, byteArrayOf())
            while (true) {
                val frame = frame() ?: return null
                if (frame.type == ModuleControlType.FW_INFO) return FirmwareWire.info(frame.payload)
            }
        }

        fun request(type: ModuleControlType, body: ByteArray, limit: Long = REPLY_LIMIT_MS, damaged: Boolean = false): Reply {
            send(type, body, damaged)
            return reply(limit)
        }

        /** What the module does after an order that it has refused: it has to close by itself. */
        fun closing(): String = reply(MODULE_CLOSES_MS).text

        private fun reply(limit: Long): Reply {
            until = clock() + limit
            while (true) {
                val frame = try {
                    frame()
                } catch (_: ModuleWireException) {
                    return Reply("неверные данные")
                } ?: return Reply(if (late) "нет ответа" else CLOSED)
                if (frame.type == ModuleControlType.FW_INFO) return Reply("fw_info")
                if (frame.type != ModuleControlType.FW_STATUS) continue
                val status = try {
                    FirmwareWire.status(frame.payload)
                } catch (_: ModuleWireException) {
                    return Reply("неверные данные")
                }
                val code = status.refusal?.let { "/%02x".format(it.code) }.orEmpty()
                return Reply("%02x".format(status.phase.code) + code, status.next)
            }
        }

        /** False: not sent. Whoever waits for an answer finds that out by the next read as well. */
        @Synchronized
        fun send(type: ModuleControlType, body: ByteArray, damaged: Boolean = false): Boolean {
            return try {
                val line = session.encodeControl(type, 0, body)
                if (damaged) {
                    val at = line.toString(Charsets.US_ASCII).indexOf("\"data\":\"") + 8
                    line[at] = (if (line[at] == 'A'.code.toByte()) 'B' else 'A').code.toByte()
                }
                ModuleChannel.TO_MODULE.write(socket.output, ModuleChannel.line(line))
                true
            } catch (_: IOException) {
                false
            }
        }

        override fun close() = life.closeTransport()

        /** The handshake's codec sees plain lines, the module sees LINE records. */
        private inner class Lines : InputStream() {
            private var line = ByteArray(0)
            private var at = 0
            override fun read(): Int {
                if (at == line.size) {
                    val record = ModuleChannel.FROM_MODULE.read(input) ?: return -1
                    if (record.type != ModuleChannel.LINE) throw IOException("Not a line")
                    line = ModuleChannel.checkLine(record.body)
                    at = 0
                }
                return line[at++].toInt() and 0xff
            }
        }

        private inner class Records : OutputStream() {
            override fun write(octet: Int) = throw UnsupportedOperationException()
            override fun write(bytes: ByteArray, offset: Int, length: Int) =
                ModuleChannel.TO_MODULE.write(socket.output, ModuleChannel.line(bytes.copyOfRange(offset, offset + length)))
        }
    }

    companion object {
        private val READY = "%02x".format(FirmwareStatus.Phase.READY.code)
        private val WRITTEN = "%02x".format(FirmwareStatus.Phase.WRITTEN.code)
        private const val ORDER = "7f/05"
        private const val PROJECT_AT = 80
        private val FIRST_REPORTS = setOf(ModuleControlType.HFP, ModuleControlType.CALL)
        private const val PAUSE_MS = 2_000L
        private const val RESTART_MS = 5_000L
        private const val PING_MS = 5_000L
        private const val HANDSHAKE_LIMIT_MS = 10_000L
        private const val INFO_LIMIT_MS = 5_000L
        private const val REPLY_LIMIT_MS = 10_000L
        private const val END_LIMIT_MS = 30_000L
        private const val MODULE_CLOSES_MS = 3_000L
        private const val ANSWER_LIMIT_MS = 30_000L
        private const val OUTCOME_LIMIT_MS = 400_000L

        /** With room for every answer that may be waited for: three whole transfers, the short faults and the restart. */
        const val LIMIT_MS = 3_600_000L
    }
}
