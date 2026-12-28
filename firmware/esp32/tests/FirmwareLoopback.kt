import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareBundle
import com.sbkubric.robby.core.module.FirmwareIdentity
import com.sbkubric.robby.core.module.FirmwareImage
import com.sbkubric.robby.core.module.FirmwareRefusal
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareStatus.Phase
import com.sbkubric.robby.core.module.FirmwareVersion
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.ModuleChannel as Ch
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType as Type
import com.sbkubric.robby.core.module.ModuleHandshake
import com.sbkubric.robby.core.module.ModuleRecord
import com.sbkubric.robby.core.module.ModuleWireException
import com.sbkubric.robby.core.module.ModuleWireSession
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Entry
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Firmware updates between the app's :core and the firmware's own receiver (ota_loopback_client.c). Both sides run on one
 * virtual clock, in lockstep: a command to the module returns when the module has nothing left to do.
 */
internal const val MODULE = "module"
private const val BLOCK = FirmwareWire.BLOCK_BYTES
private const val STEP_MS = 40L // One block with its answer, so a whole transfer also meets the pings of both sides.
private const val INTERRUPTED = "Обновление прошивки модуля прервано: "

internal fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
internal fun version(text: String) = checkNotNull(FirmwareVersion.parse(text))
internal fun same(what: String, expected: Any?, actual: Any?) = check(expected == actual) { "$what: expected $expected, got $actual" }

/** A file that the bootloader would accept: one segment with the descriptor, the checksum and the appended hash. */
internal fun imageFile(version: String, segment: Int, seed: Int): ByteArray {
    require(segment >= 256 && segment % 4 == 0)
    val body = ByteArray(segment) { if (it < 256) 0 else (it * 31 + it / 251 + seed).toByte() }
    ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).putInt(0xabcd5432.toInt())
    version.toByteArray().copyInto(body, 16)
    "robby_module".toByteArray().copyInto(body, 48)
    val file = ByteArray((24 + 8 + segment + 16) / 16 * 16)
    ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).put(0, 0xe9.toByte()).put(1, 1).put(23, 1).putInt(24, 0x3f400020).putInt(28, segment)
    body.copyInto(file, 32)
    file[file.lastIndex] = body.fold(0xef) { sum, byte -> sum xor (byte.toInt() and 0xff) }.toByte()
    return file + sha(file)
}

private fun manifest(file: ByteArray, version: String) =
    """{"schema":1,"target":"esp32","profile":"trace","version":"$version","size":${file.size},"sha256":"${sha(file).toHexString()}"}"""

internal fun bundled(file: ByteArray): FirmwareImage {
    val version = String(file, 48, 32, Charsets.ISO_8859_1).substringBefore('\u0000')
    return (FirmwareBundle.of(manifest(file, version).toByteArray(), file) as? FirmwareBundle.Ready ?: error("The app refuses the image")).image
}

internal class Event(val type: Char, val bytes: ByteArray)

/** The C side: flash with two slots, the headset link and at most one channel. */
internal class Module(client: String, base: File) : AutoCloseable {
    /** What a case has seen last, for a report about a mismatch. */
    var story: () -> List<String> = { emptyList() }
    private val child = ProcessBuilder(client, base.path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val input = DataInputStream(child.inputStream.buffered())
    private val output = DataOutputStream(child.outputStream.buffered())

    fun ask(command: Char, argument: Int = 0, bytes: ByteArray = byteArrayOf()): List<Event> {
        output.writeByte(command.code)
        output.writeInt(argument)
        output.write(bytes)
        output.flush()
        return generateSequence { Event(input.readByte().toInt().toChar(), ByteArray(input.readInt()).also(input::readFully)) }
            .takeWhile { it.type != '.' }.toList()
    }

    fun report(command: Char = 'R'): Map<String, Int> = String(ask(command).first { it.type == 'R' }.bytes).split(' ')
        .associate { it.substringBefore('=') to it.substringAfter('=').toInt() }

    fun otherSlot(size: Int): ByteArray = ask('F', size).first { it.type == 'F' }.bytes

    fun expect(vararg values: Pair<String, Int>) {
        val report = report()
        for ((name, value) in values) same("Module's $name", value, report[name])
    }

    override fun close() {
        output.close()
        check(child.waitFor() == 0) { "The module has crashed: exit ${child.exitValue()}" }
    }
}

/** Does with :core what ModuleLink does in the app: the order of the checks, of the pings and of the records is the same. */
internal class UpdatedPhone(val module: Module, image: FirmwareImage?) {
    var now = 1_000L
        private set
    val entries = mutableListOf<Entry>()
    val wakes = mutableListOf<Long>()
    private val table = checkNotNull(ModuleCompatibility.parse(
        (assets?.resolve("compatibility.json") ?: File("../../config/module-compatibility.json")).readBytes(),
    ))
    val updates = FirmwareUpdate({ table }, entries::add, wakeAt = wakes::add).apply { offer(image); serving(true) }

    init { module.story = { tape + entries.takeLast(3).map { "journal: $it" } } }

    // This channel's.
    private var wire: ModuleWireSession? = null
    private var channel: FirmwareUpdate.Channel? = null
    private var hfp = false
    private var known = false
    private var pingAt = 0L
    private val handshake = ArrayDeque<ByteArray>()
    var info: FirmwareIdentity? = null
        private set
    /** Whether the module has closed the channel itself. */
    var moduleClosed = false
        private set
    val isOpen get() = wire != null

    // Of the whole run.
    val statuses = mutableListOf<FirmwareStatus>()
    private var switchedAt = 0L
    val requests = mutableListOf<FirmwareUpdate.Request>()
    val calls = mutableListOf<ByteArray>()
    val heard = mutableListOf<Type>()
    var restarts = 0
        private set
    /** The last plain bodies, for a report about a mismatch. */
    val tape = ArrayDeque<String>()
    /** Runs when `fw_begin` can no longer be withdrawn and has not arrived yet; returns what the module says meanwhile. */
    var whileBeginTravels: () -> List<Event> = { emptyList() }
    /** Takes every record instead of the update. */
    var raw: ((ModuleControlFrame) -> Unit)? = null

    private fun note(line: String) {
        tape.addLast(line)
        if (tape.size > 10) tape.removeFirst()
    }

    private fun connect(setup: ModuleRecord, extended: Boolean) {
        hfp = false
        known = false
        info = null
        moduleClosed = false
        handshake.clear()
        receive(module.ask('O'))
        write(setup)
        val input = object : InputStream() {
            private var line = byteArrayOf()
            private var at = 0
            override fun read(): Int {
                if (at == line.size) {
                    line = handshake.removeFirstOrNull() ?: return -1
                    at = 0
                }
                return line[at++].toInt() and 0xff
            }
        }
        val output = object : OutputStream() {
            override fun write(octet: Int) = error("One whole line at a time")
            // The module's `finish`, `hfp` and `call` all come in reply; the last two wait for the session.
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                this@UpdatedPhone.write(Ch.line(bytes.copyOfRange(offset, offset + length)))
            }
        }
        val opened = ModuleHandshake.accept(ByteArray(32) { it.toByte() }, input, output)
        opened.firmware = extended
        wire = opened
        channel = updates.open(MODULE, extended, now)
        pingAt = now + 5_000
        while (handshake.isNotEmpty()) line(handshake.removeFirst())
    }

    /** With the offer or without it, as the update decides. */
    fun open(window: Int = Ch.FIRST_WINDOW) {
        val extended = updates.offers(MODULE) { true }
        connect(Ch.setup(ByteArray(32) { it.toByte() }, window, extended), extended)
    }

    fun openRaw() = connect(Ch.setup(ByteArray(32) { it.toByte() }, Ch.FIRST_WINDOW, firmware = true), true)

    fun headset() {
        receive(module.ask('H'))
        tick(1_500)
    }

    /** The carrier breaks. */
    fun cut() {
        receive(module.ask('C'))
        lost()
    }

    private fun lost() {
        wire?.close()
        wire = null
        channel?.closed(now)
        channel = null
    }

    private fun write(record: ModuleRecord): List<Event> {
        val bytes = ByteArrayOutputStream().also { Ch.TO_MODULE.write(it, record) }.toByteArray()
        return module.ask('D', bytes.size, bytes).also { if (wire == null) receive(it) }
    }

    fun send(type: Type, sid: Long = 0, body: ByteArray = byteArrayOf(), forced: Boolean = false) {
        val codec = checkNotNull(wire) { "No channel for $type" }
        if (forced) codec.firmware = true
        val record = Ch.line(codec.encodeControl(type, sid, body))
        if (forced) codec.firmware = false
        note("phone → module  $type ${body.take(80).toByteArray().toHexString()}${if (body.size > 80) "… (${body.size} B)" else ""}")
        val meanwhile = if (type == Type.FW_BEGIN) whileBeginTravels() else emptyList()
        receive(meanwhile + write(record))
    }

    fun receive(events: List<Event>) {
        for (event in events) when (event.type) {
            'D' -> {
                val input = ByteArrayInputStream(event.bytes)
                while (true) {
                    val record = Ch.FROM_MODULE.read(input) ?: break
                    check(record.type == Ch.LINE) { "Record ${record.type} without a call" }
                    val line = Ch.checkLine(record.body)
                    if (wire == null) handshake.addLast(line) else line(line)
                }
            }
            'X' -> {
                moduleClosed = true
                lost()
            }
            'Z' -> restarts++
            else -> error("Event ${event.type}")
        }
    }

    private fun line(bytes: ByteArray) {
        val codec = wire ?: return // Closed by one of the records before this one.
        val frame = checkNotNull(codec.readControl(bytes.inputStream()))
        note("module → phone  ${frame.type} ${frame.payload.toHexString()}")
        raw?.let { return it(frame) }
        heard += frame.type
        val update = checkNotNull(channel)
        val goesOn = when (frame.type) {
            Type.HFP -> frame.payload.contentEquals(byteArrayOf(1)).also { hfp = it }
            Type.CALL -> {
                calls += frame.payload
                update.called(idle = frame.payload[0] == 0.toByte() && frame.payload[5] == 0.toByte())
                if (hfp && !known) update.ready(now).also { known = true }
                true
            }
            Type.PING, Type.ACK, Type.ERROR -> true
            Type.FW_INFO -> FirmwareWire.info(frame.payload).let {
                info = it
                update.info(it, now)
            }
            Type.FW_STATUS -> {
                val status = runCatching { FirmwareWire.status(frame.payload) }.getOrNull()
                status?.let(statuses::add)
                if (status?.phase == Phase.SWITCHING) switchedAt = now
                update.status(status, now)
            }
            else -> error("Unexpected ${frame.type}")
        }
        if (!goesOn) cut()
    }

    fun tick(millis: Long) {
        now += millis
        receive(module.ask('T', millis.toInt()))
        updates.tick(now)
    }

    /** One turn of the worker; false if there was nothing to send for the update. */
    fun turn(): Boolean {
        val update = channel ?: return false
        if (update.expired(now)) {
            cut()
            return false
        }
        if (now >= pingAt) {
            pingAt = now + 5_000
            send(Type.PING)
        }
        if (channel !== update) return false
        val request = update.next(now) { true } ?: return false
        if (request.type == Type.FW_BEGIN && !update.mayBegin(calm = true) { true }) return false
        requests += request
        send(request.type, body = request.body)
        return true
    }

    /** Until the update has nothing to say, or [until] is true. */
    fun run(until: () -> Boolean = { false }) {
        while (!until() && turn()) tick(STEP_MS)
    }

    fun failed(reason: String) {
        val last = entries.last()
        same("Outcome in the journal", Entry(last.attempt, RunStatus.FAILED, "$INTERRUPTED$reason."), last)
    }

    val awaitsOutcome get() = updates.offers(MODULE) { false }

    /** After a look at the update: it wants the next one 400 s after SWITCHING. */
    fun expectPatience() = same("Time to give up waiting", switchedAt + 400_000L, wakes.last())
}

internal class Case(val name: String, val what: String, val run: (Module) -> String)

private fun lockstep(name: String, what: String, run: (UpdatedPhone) -> String) = Case(name, what) { run(UpdatedPhone(it, image)) }

internal val base = imageFile("0.2.0-rc1", segment = 40_000, seed = 1)
internal val baseIdentity = FirmwareIdentity(version("0.2.0-rc1"), base.size.toLong(), sha(base).toHexString())
/** The files of an APK's assets/module, or nothing. */
internal val assets = System.getenv("ROBBY_OTA_ASSETS")?.let(::File)
/** 300 blocks and a tail, or the real image. */
internal val target: ByteArray = assets?.resolve("robby_module.bin")?.readBytes() ?: imageFile("0.2.0-rc2", segment = 153_700, seed = 7)
internal val image = if (assets == null) bundled(target) else
    (FirmwareBundle.of(assets.resolve("firmware.json").readBytes(), target) as? FirmwareBundle.Ready ?: error("The app refuses its own assets")).image
private val blocks = (target.size + BLOCK - 1) / BLOCK

/** From a READY that has just come to the whole file in the other slot and `fw_end`; the module restarts at the end. */
private fun UpdatedPhone.finishTransfer(id: Long) {
    run { restarts > 0 }
    val data = requests.filter { it.type == Type.FW_DATA && ByteBuffer.wrap(it.body).int == id.toInt() }
    check(data.size >= blocks) { "Only ${data.size} of $blocks blocks sent" }
    same("The last status", FirmwareStatus(id, Phase.SWITCHING, null, target.size.toLong()), statuses.last())
    same("Restarts", 1, restarts)
    check(!isOpen && awaitsOutcome) { "The update does not wait for the outcome" }
    same("Journal", "Образ прошивки модуля принят. Ожидается перезапуск модуля.", entries.last().text)
    // The clock of the new boot runs, the image is on trial, and the old one is still there.
    module.expect("running" to 1, "boot" to 1, "valid" to 0, "proved" to 0, "selects" to 1)
}

private fun UpdatedPhone.confirm() {
    headset()
    open()
    turn()
    same("Identity after the restart", image.identity, info)
    module.expect("running" to 1, "valid" to 1, "proved" to 1)
    same("Journal", "Прошивка модуля обновлена: ${image.identity.version}.", entries.last().text)
    check(!awaitsOutcome && !turn()) { "The same image is offered again" }
}

private fun UpdatedPhone.ready() {
    headset()
    open()
    run { statuses.isNotEmpty() || !isOpen }
}

private val lockstepCases = listOf(
    lockstep("setup", "(а) SETUP with 0x80, fw_query, fw_info") { phone ->
        phone.updates.offer(null)
        for ((window, flags) in listOf(6 to 0x80, 9 to 0x89, 12 to 0x8c)) {
            same("SETUP flags", flags, Ch.setup(ByteArray(32), window, firmware = true).body[5].toInt() and 0xff)
            phone.headset()
            phone.open(window)
            phone.module.expect("state" to 3, "ota" to 1, "window" to window, "queried" to 0)
            check(phone.turn()) { "No fw_query" }
            same("fw_info", baseIdentity, phone.info)
            check(phone.isOpen && !phone.turn()) { "More than one question" }
            phone.module.expect("queried" to 1, "proved" to 1)
            phone.cut()
        }
        "W=6/9/12; ${baseIdentity.version}, ${baseIdentity.size} B, ${baseIdentity.sha256}"
    },
    lockstep("transfer", "(б) whole image, SWITCHING, restart, confirmation") { phone ->
        phone.headset()
        phone.open()
        var written = byteArrayOf()
        phone.run {
            // The slot right before fw_end: after the restart it is the running one.
            if (phone.statuses.lastOrNull()?.next == target.size.toLong() && written.isEmpty()) written = phone.module.otherSlot(target.size)
            phone.restarts > 0
        }
        check(written.contentEquals(target)) { "The slot differs from the file" }
        same("Progress", (1..10).map { "Передача прошивки модуля: ${it * 10} %." }, phone.entries.map { it.text }.filter { it.startsWith("Передача") })
        phone.finishTransfer(id = 1)
        same("Rows in the journal", 1, phone.entries.map { it.attempt }.distinct().size)
        val pings = phone.heard.count { it == Type.PING }
        check(pings > 0) { "No ping of the module during the transfer" }
        phone.confirm()
        "${target.size} B in $blocks blocks equal the file, sha256 ${image.identity.sha256}; $pings pings meanwhile; confirmed ${phone.info?.version}"
    },
    lockstep("rollback", "(б+) an image that nobody confirms goes back") { phone ->
        phone.ready()
        phone.finishTransfer(id = 1)
        phone.tick(299_000)
        same("Restarts before 300 s", 1, phone.restarts)
        phone.expectPatience()
        phone.tick(2_000)
        same("Restarts after 300 s", 2, phone.restarts)
        phone.headset()
        phone.open()
        phone.turn()
        same("Identity", baseIdentity, phone.info)
        same("Journal", Entry(1, RunStatus.FAILED, "Модуль вернулся к прежней прошивке: 0.2.0-rc1."), phone.entries.last())
        phone.module.expect("running" to 0, "boot" to 0, "valid" to 1, "invalid" to 1)
        "rolled back at 300 s, reported as such"
    },
    lockstep("bad-sum", "(в) wrong SHA-256: 7f/07") { phone ->
        val wrong = image.identity.copy(sha256 = image.identity.sha256.reversed())
        same("The app's own check", FirmwareBundle.Broken, FirmwareBundle.of(manifest(target, "${wrong.version}").replace(image.identity.sha256, wrong.sha256).toByteArray(), target))
        phone.updates.offer(FirmwareImage(wrong, target)) // Past that check, as a stand would do it.
        phone.ready()
        phone.run()
        same("Refusal", FirmwareStatus(1, Phase.REFUSED, FirmwareRefusal.SHA, 0), phone.statuses.last())
        phone.failed("не совпала контрольная сумма")
        check(!phone.isOpen && !phone.moduleClosed) { "The phone closes the channel after 7f/07" }
        phone.module.expect("selects" to 0, "aborts" to 1, "boot" to 0, "running" to 0, "lease" to 0, "switched" to 0, "restarts" to 0)
        "7f/07 after ${phone.requests.count { it.type == Type.FW_DATA }} blocks, slot not selected, one failure"
    },
    lockstep("too-big", "(г) larger than the limit: refused before any data") { phone ->
        val limit = FirmwareBundle.MAX_IMAGE_BYTES
        val big = ByteArray(limit + 16).also { target.copyInto(it, 0, 0, 288) }
        same("The app's own check", FirmwareBundle.Broken, FirmwareBundle.of(manifest(big, "${image.identity.version}").toByteArray(), big))
        phone.updates.offer(FirmwareImage(image.identity.copy(size = limit + 1L), big))
        phone.ready()
        same("Refusal", listOf(FirmwareStatus(1, Phase.REFUSED, FirmwareRefusal.SIZE, 0)), phone.statuses)
        phone.failed("размер образа недопустим")
        same("Requests", listOf(Type.FW_QUERY, Type.FW_BEGIN), phone.requests.map { it.type })
        check(!phone.isOpen && !phone.moduleClosed) { "The phone closes the channel after 7f/03" }
        phone.module.expect("begins" to 0, "erases" to 0, "selects" to 0, "lease" to 0)
        phone.tick(5_000)
        phone.updates.offer(FirmwareImage(image.identity.copy(size = limit.toLong()), big))
        phone.open()
        phone.run { phone.statuses.size == 2 }
        same("At the limit", FirmwareStatus(1, Phase.READY, null, 0), phone.statuses.last())
        "7f/03 for ${limit + 1} B, no flash operation; $limit B are accepted"
    },
    lockstep("busy", "(д) a call wins the race: 7f/01") { phone ->
        phone.headset()
        phone.open()
        var turn: Turn? = null
        phone.whileBeginTravels = {
            phone.whileBeginTravels = { emptyList() }
            turn = phone.updates.bridge(1)
            phone.module.ask('S', 1)
        }
        phone.run { phone.statuses.isNotEmpty() }
        same("While the module has not answered", Turn.WAIT, turn)
        same("Refusal", FirmwareStatus(1, Phase.REFUSED, FirmwareRefusal.CALL_BUSY, 0), phone.statuses.single())
        val ringing = phone.calls.last()
        check(ringing[0] == 1.toByte() && ByteBuffer.wrap(ringing, 1, 4).int != 0) { "No token of the call: ${ringing.toHexString()}" }
        phone.updates.phone(CallState.RINGING)
        same("The line after 7f/01", Turn.GRANTED, phone.updates.bridge(1))
        check(phone.isOpen && phone.entries.isEmpty()) { "Journal: ${phone.entries}" }
        phone.module.expect("lease" to 0, "begins" to 0, "state" to 3)
        check(!phone.turn()) { "fw_begin during the call" }
        phone.updates.bridgeOver(1)
        phone.updates.phone(CallState.IDLE)
        phone.receive(phone.module.ask('S', 0))
        repeat(60) { if (phone.statuses.last().phase != Phase.READY) { phone.turn(); phone.tick(STEP_MS) } }
        same("After the call", Phase.READY, phone.statuses.last().phase)
        val refusals = phone.statuses.count { it.refusal == FirmwareRefusal.CALL_BUSY }
        phone.run { phone.restarts > 0 }
        phone.finishTransfer(id = phone.statuses.last().id)
        check(phone.entries.none { it.status == RunStatus.FAILED }) { "A failure is counted" }
        "7f/01, the bridge gets the line, nothing in the journal; $refusals refusals in all, then the update succeeds"
    },
    lockstep("cut", "(е) the carrier breaks half-way") { phone ->
        phone.headset()
        phone.open()
        phone.run { (phone.statuses.lastOrNull()?.next ?: 0) >= target.size / 2 }
        val half = phone.statuses.last().next
        phone.module.expect("lease" to 1, "written" to half.toInt())
        phone.cut()
        phone.failed("связь прервана")
        phone.module.expect("aborts" to 1, "selects" to 0, "boot" to 0, "running" to 0, "lease" to 0, "restarts" to 0)
        val before = phone.requests.size
        phone.tick(5_000)
        phone.open()
        phone.run { phone.requests.last().type == Type.FW_END }
        val again = phone.requests.drop(before)
        same("The second attempt", listOf(Type.FW_QUERY, Type.FW_BEGIN, Type.FW_DATA), again.take(3).map { it.type })
        same("Its first block", FirmwareWire.data(1, 0, image.block(0)).toHexString(), again[2].body.toHexString())
        same("Its blocks", blocks, again.count { it.type == Type.FW_DATA })
        phone.finishTransfer(id = 1)
        phone.confirm()
        "cut at $half B, slot not selected; the second attempt starts at 0 and succeeds"
    },
    lockstep("silence", "(+) the phone falls silent: 7f/0a on the virtual clock") { phone ->
        phone.ready()
        phone.tick(9_900)
        same("Before 10 s", 1, phone.statuses.size)
        phone.tick(200)
        same("Refusal", FirmwareStatus(1, Phase.REFUSED, FirmwareRefusal.TIMEOUT, 0), phone.statuses.last())
        phone.tick(2_000)
        check(!phone.isOpen && phone.moduleClosed) { "The module closes the channel after 7f/0a" }
        phone.failed("истёк срок передачи")
        same("Failures", 1, phone.entries.count { it.status == RunStatus.FAILED })
        phone.module.expect("aborts" to 1, "selects" to 0, "lease" to 0)
        "7f/0a at 10 s, one failure"
    },
    lockstep("legacy", "(ж) without 0x80: the bridge's channel as before, fw_* refused") { phone ->
        phone.updates.refused(MODULE) // This module has turned the offer away on this headset connection.
        val forbidden = listOf(
            Type.FW_QUERY to byteArrayOf(), Type.FW_BEGIN to FirmwareWire.begin(1, image.identity),
            Type.FW_DATA to FirmwareWire.data(1, 0, image.block(0)), Type.FW_END to FirmwareWire.end(1),
        )
        for ((type, body) in forbidden) {
            phone.headset()
            phone.open()
            phone.module.expect("state" to 3, "ota" to 0, "window" to 6)
            same("The first reports", listOf(Type.HFP, Type.CALL), phone.heard.take(2))
            repeat(150) { phone.turn(); phone.tick(STEP_MS) }
            check(phone.isOpen && Type.PING in phone.heard && phone.requests.isEmpty()) { "Heard ${phone.heard}, sent ${phone.requests.map { it.type }}" }
            phone.receive(phone.module.ask('S', 1))
            same("A call", 1.toByte(), phone.calls.last()[0])
            phone.receive(phone.module.ask('S', 0))
            same("No call", 0.toByte(), phone.calls.last()[0])
            check(runCatching { phone.send(type, body = body) }.exceptionOrNull() is IllegalArgumentException) { "The app's codec lets $type out" }
            phone.send(type, body = body, forced = true)
            check(!phone.isOpen && phone.moduleClosed) { "The module accepts $type" }
            phone.heard.clear()
        }
        phone.module.expect("begins" to 0, "queried" to 0, "selects" to 0)
        // The other direction: the real fw_info against the codec of a channel without the offer.
        phone.updates.headsetLost(MODULE)
        phone.headset()
        phone.open()
        val refused = runCatching { phone.send(Type.FW_QUERY, forced = true) }.exceptionOrNull()
        same("fw_info without the offer", ModuleWireException.Reason.FORMAT, (refused as? ModuleWireException)?.reason)
        "hfp, call, ping and RING as before; both codecs refuse fw_*, the module closes"
    },
)

fun main(args: Array<String>) = runCases("firmware update", lockstepCases + linkCases, args)

internal fun runCases(title: String, cases: List<Case>, args: Array<String>) {
    val client = args.first()
    val chosen = args.drop(1).ifEmpty { cases.map { it.name } }.map { name -> cases.firstOrNull { it.name == name } ?: error("Unknown case: $name") }
    val file = File.createTempFile("ota-base", ".bin")
    var failures = 0
    try {
        file.writeBytes(base)
        for (case in chosen) {
            val module = Module(client, file)
            try {
                val outcome = module.use(case.run)
                println("OK       ${case.name}: ${case.what}\n         $outcome")
            } catch (e: Exception) {
                failures++
                println("MISMATCH ${case.name}: ${case.what}\n         $e at ${e.stackTrace.firstOrNull { "Loopback.kt" in (it.fileName ?: "") }}")
                module.story().forEach { println("           $it") }
            }
        }
    } finally {
        file.delete()
    }
    println("C ↔ Kotlin $title: ${chosen.size - failures} of ${chosen.size} cases passed")
    if (failures > 0) kotlin.system.exitProcess(1)
}
