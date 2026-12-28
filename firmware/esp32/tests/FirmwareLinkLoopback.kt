import com.sbkubric.robby.applets.module.ChannelLife
import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.applets.module.ModuleLink
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event as BridgeEvent
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareImage
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Entry
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Turn
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * The same module behind the app's own link: ModuleLink, ModuleCalls and ChannelLife with their threads. Only the clock
 * and the socket are fixtures. The clock stands still unless a case moves it, so a slow machine misses no deadline.
 */
internal class AppSide(val module: Module, image: FirmwareImage?) {
    private val lock = ReentrantLock() // Of the module and of what has come from it.
    private val more = lock.newCondition()
    private val clock = AtomicLong(1_000)
    val entries = CopyOnWriteArrayList<Entry>()
    private val table = checkNotNull(ModuleCompatibility.parse(
        (assets?.resolve("compatibility.json") ?: File("../../config/module-compatibility.json")).readBytes(),
    ))
    val updates = FirmwareUpdate({ table }, entries::add).apply { offer(image); serving(true) }
    @Volatile var phone = CallState.IDLE
        private set
    @Volatile var restarts = 0
        private set
    private var current: Channel? = null
    val channel: Channel get() = checkNotNull(current)

    init { module.story = { entries.takeLast(4).map { "journal: $it" } + "closure: ${current?.link?.closure}, events: ${current?.events}" } }

    /** One channel of the link over one connection of the socket. */
    inner class Channel {
        val events = CopyOnWriteArrayList<BridgeEvent>()
        @Volatile var sound = false
            private set
        /** Takes the place of the module for the next record that leaves. */
        @Volatile var instead: (() -> List<Event>)? = null
        /** The module's last records and the end of the channel have come in one piece. */
        @Volatile var endedAtOnce = false
        /** The bytes that come together with the restart of the module are lost on their way. */
        @Volatile var loseLastWords = false
        /** The reader is held up with the last bytes in its hands until the headset is known to be lost. */
        @Volatile var headsetFirst = false
        /** Runs right before a record leaves for the module; what it brings comes in one piece with the answer. */
        @Volatile var beforeWrite: () -> Unit = {}
        /** Called on the writer for each block of the image. */
        @Volatile var onBlock: (Int) -> Unit = {}
        private var blocks = 0
        private val incoming = ByteArrayOutputStream() // Under the lock, like the rest.
        private var remoteEnd = false
        private var localEnd = false
        private var lastWords = false
        @Volatile private var inHand = false

        private val input = object : InputStream() {
            override fun read(): Int = error("The link reads in pieces")
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                val last: Boolean
                val size: Int
                lock.withLock {
                    while (incoming.size() == 0 && !remoteEnd && !localEnd) more.await()
                    if (localEnd) throw IOException("Socket closed")
                    if (incoming.size() == 0) return -1
                    val bytes = incoming.toByteArray()
                    size = minOf(length, bytes.size)
                    bytes.copyInto(target, offset, 0, size)
                    incoming.reset()
                    incoming.write(bytes, size, bytes.size - size)
                    last = lastWords
                }
                if (last && headsetFirst) {
                    inHand = true
                    await("the end by the headset") { link.closure != null }
                }
                return size
            }
        }
        private val output = object : OutputStream() {
            override fun write(octet: Int) = write(byteArrayOf(octet.toByte()))
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length > 700) onBlock(++blocks)
                lock.withLock {
                    if (localEnd || remoteEnd) throw IOException("Socket closed")
                    beforeWrite()
                    val other = instead.also { instead = null }
                    take(if (other != null) other() else module.ask('D', length, bytes.copyOfRange(offset, offset + length)))
                }
            }
        }

        val life: ChannelLife = ChannelLife { link.transportClosed() }
        val link: ModuleLink = ModuleLink(
            input, output, life::closeTransport, clock = clock::get, onReady = {}, onEvent = { events += it }, mayAnswer = { true },
            trusted = { !inHand }, window = 9, maxWaitMillis = 2,
            firmware = updates.open(MODULE, updates.offers(MODULE) { true }, clock.get()),
            phoneCalm = { phone == CallState.IDLE }, mayUpdate = { true },
            mayDial = { true }, onAudioStarted = { _, started -> sound = started },
        )

        fun start() = thread(isDaemon = true) {
            life.run({
                life.open(::hangUp, probe = {}) { lock.withLock { take(module.ask('O')) } }
                link.serve()
            }, release = {}, notice = {})
            life.closeTransport()
        }

        private fun hangUp() = lock.withLock {
            if (!localEnd && !remoteEnd) take(module.ask('C'))
            localEnd = true
            more.signalAll()
        }

        /** The carrier breaks; the headset stays. */
        fun cut() = lock.withLock {
            if (remoteEnd || localEnd) return@withLock
            take(module.ask('C'))
            remoteEnd = true
            more.signalAll()
        }

        fun take(events: List<Event>) {
            val records = events.filter { it.type == 'D' }
            val restarted = events.any { it.type == 'Z' }
            restarts += events.count { it.type == 'Z' }
            if (events.any { it.type == 'X' }) {
                check(events.last { it.type == 'D' || it.type == 'X' }.type == 'X') { "The module writes after the end" }
                endedAtOnce = records.isNotEmpty()
                lastWords = restarted
                remoteEnd = true
            }
            if (!(restarted && loseLastWords)) records.forEach { incoming.write(it.bytes) }
            more.signalAll()
        }

        fun awaitEnd(): ModuleClosure {
            await("the end of the channel") { life.over }
            return checkNotNull(link.closure)
        }

        /** What the bridge does for a call that rings, up to the module's answer to `check`. */
        fun ask(run: Long): BridgeEvent {
            await("a call that may be taken") { link.bind(run) }
            val known = events.size
            check(link.dispatch(Effect.CheckIncoming(run))) { "The link takes no check" }
            return next(run, known)
        }

        fun take(run: Long): BridgeEvent {
            val known = events.size
            check(link.dispatch(Effect.AnswerGsm(run, clock.get() + 2_000))) { "The link takes no answer" }
            return next(run, known)
        }

        fun next(run: Long, after: Int): BridgeEvent {
            await("the answer for the bridge") { events.size > after || link.closure != null }
            return events.getOrNull(after)?.also { same("The call", run, it.callId) } ?: error("The channel has ended: ${link.closure}")
        }
    }

    fun open(prepare: Channel.() -> Unit = {}): Channel = Channel().also {
        it.prepare()
        current = it
        it.start()
        await("the state of the call") { it.link.isReady || it.link.closure != null }
    }

    fun stop() {
        current?.cut()
        current?.awaitEnd()
    }

    fun headset() {
        lock.withLock { module.ask('H') }
        pass(1_500)
    }

    fun loseInfo(on: Int) { lock.withLock { module.ask('M', on) } }

    fun ring() {
        phone = CallState.RINGING
        updates.phone(phone)
        lock.withLock { current.let { if (it != null) it.take(module.ask('I')) else module.ask('I') } }
    }

    fun callEnds() {
        lock.withLock { channel.take(module.ask('E')) }
        phone = CallState.IDLE
        updates.phone(phone)
    }

    /** Moves the clock of both sides. */
    fun pass(millis: Int) {
        var left = millis
        while (left > 0) {
            val step = minOf(left, 50)
            lock.withLock {
                clock.addAndGet(step.toLong())
                val events = module.ask('T', step)
                current?.take(events) ?: same("Without a channel", 0, events.size)
            }
            updates.tick(clock.get())
            Thread.sleep(3) // For the link's threads.
            left -= step
        }
    }

    val now: Long get() = clock.get()

    fun tell(command: Char, argument: Int = 0) = lock.withLock {
        val events = module.ask(command, argument)
        current?.take(events) ?: same("Without a channel", 0, events.size)
    }

    fun report(name: String, command: Char = 'R') =
        checkNotNull(lock.withLock { module.report(command) }[name]) { "No $name in the report" }
    fun rows(start: String) = entries.count { it.text.startsWith(start) }
    fun awaitRow(start: String, count: Int = 1) = await("«$start»") { rows(start) >= count }

    companion object {
        fun await(what: String, condition: () -> Boolean) {
            val end = System.nanoTime() + 20_000_000_000
            while (!condition()) {
                check(System.nanoTime() < end) { "Waiting for $what" }
                Thread.sleep(1)
            }
        }
    }
}

private const val STARTED = "Начато обновление прошивки модуля"
private const val SENT = "Передача прошивки модуля: 100 %."
private const val ACCEPTED = "Образ прошивки модуля принят. Ожидается перезапуск модуля."
private const val DONE = "Прошивка модуля обновлена"
private const val NAMELESS = "Модуль не сообщил правильные данные о своей прошивке. На этом подключении она не обновляется."

private fun linked(name: String, what: String, run: (AppSide) -> String) = Case(name, what) { module ->
    val app = AppSide(module, image)
    try { run(app) } finally { runCatching(app::stop) }
}

internal val linkCases = listOf(
    linked("ring", "(з) RING during the transfer, the carrier breaks, the call ends without a channel") { app ->
        app.headset()
        val half = (target.size + 511) / 512 / 2
        val first = app.open()
        var sent = 0
        // From the middle on there is time for all that follows.
        first.onBlock = { sent = it; if (it > half) Thread.sleep(40) }
        AppSide.await("the middle of the transfer") { sent > half }
        app.ring()
        same("The line for the bridge", Turn.SUPPRESSED, app.updates.bridge(1))
        same("`check` during the update", BridgeEvent.IncomingCheckFailed(1, expired = false), first.ask(1))
        same("CLCC, ATA", listOf(0, 0), listOf("queries", "answers").map(app::report))
        val before = sent
        AppSide.await("more blocks after the refusal") { sent > before }
        first.link.release(1)
        first.cut()
        same("The end of the channel", ModuleClosure.CLOSED, first.awaitEnd())
        same("Journal", "Обновление прошивки модуля прервано: связь прервана.", app.entries.last().text)
        same("Lease, slot, restarts", listOf(0, 0, 0), listOf("lease", "selects", "restarts").map(app::report))
        same("Suppressed while the call still rings", 1, app.report("suppressed"))
        app.callEnds()
        same("Suppressed after the call, without a channel", 0, app.report("suppressed"))
        app.pass(5_500)

        app.updates.offer(null) // Otherwise the update would come before the next call.
        val second = app.open()
        app.ring()
        same("The line for the bridge", Turn.GRANTED, app.updates.bridge(2))
        same("`check` on the new channel", BridgeEvent.IncomingConfirmed(2), second.ask(2))
        same("`answer` on the new channel", BridgeEvent.GsmAnswered(2), second.take(2))
        same("ATA", 1, app.report("answers"))
        val known = second.events.size
        app.callEnds()
        same("The end of the call", BridgeEvent.GsmEnded(2), second.next(2, known))
        app.updates.bridgeOver(2)
        app.pass(1_500)
        same("Begun so far", 1, app.report("begins"))

        app.updates.offer(image)
        app.awaitRow(ACCEPTED)
        same("Begun on the second channel", listOf(2, 1), listOf("begins", "selects").map(app::report))
        same("The end of the channel", ModuleClosure.CLOSED, second.awaitEnd())
        same("Failures", 1, app.entries.count { it.status == RunStatus.FAILED })
        app.headset()
        app.open()
        app.awaitRow(DONE)
        "`error` during the transfer without CLCC; after it `check`, `answer` and fw_begin all work, and the update succeeds"
    },
    linked("last-words", "(и) `03` and the end of the channel come together") { app ->
        val rounds = 12
        for (round in 1..rounds) {
            val next = if (round == 1) image else bundled(imageFile("0.3.$round", segment = 1_000, seed = round))
            app.updates.offer(next)
            app.headset()
            var rung = false
            val channel = app.open {
                headsetFirst = round % 3 == 0 && round != rounds
                loseLastWords = round == rounds
                // Then the reader is still busy with this `call` when the end is known, and `03` is only the next in its hands.
                if (headsetFirst) beforeWrite = {
                    if (!rung && app.rows(SENT) == round) {
                        rung = true
                        take(app.module.ask('I'))
                    }
                }
            }
            if (round > 1) app.awaitRow(DONE, round - 1)
            val end = channel.awaitEnd()
            check(channel.endedAtOnce) { "The answer and the end have not come together" }
            if (channel.headsetFirst) same("The end of the channel, a call before it", ModuleClosure.HEADSET_LOST to true, end to rung)
            same("Restarts", round, app.restarts)
            same("Rows about `03`", minOf(round, rounds - 1), app.rows(ACCEPTED))
            check(app.entries.none { it.status == RunStatus.FAILED }) { "A failure is counted in round $round" }
            check(app.updates.offers(MODULE) { false }) { "The update does not wait for the outcome" }
            app.pass(1_000)
        }
        app.headset()
        app.open()
        app.awaitRow(DONE, rounds)
        "${rounds - 1} updates in a row, both slots in turn: `03` is heard each time, also after the loss of the headset; " +
            "with `03` lost the next fw_info decides"
    },
    linked("mute", "(к) no answer to fw_query") { app ->
        app.headset()
        app.loseInfo(1)
        val channel = app.open()
        AppSide.await("fw_query") { app.report("queried") == 1 }
        app.pass(4_900)
        same("Before the deadline", emptyList<Entry>(), app.entries.toList())
        app.pass(1_000)
        app.awaitRow(NAMELESS)
        same("Journal", listOf(Entry(null, RunStatus.FAILED, NAMELESS)), app.entries.toList())

        app.ring()
        same("The line for the bridge", Turn.GRANTED, app.updates.bridge(1))
        same("`check` on the same channel", BridgeEvent.IncomingConfirmed(1), channel.ask(1))
        same("`answer` on the same channel", BridgeEvent.GsmAnswered(1), channel.take(1))
        val known = channel.events.size
        app.callEnds()
        same("The end of the call", BridgeEvent.GsmEnded(1), channel.next(1, known))
        app.updates.bridgeOver(1)
        app.pass(12_000)
        same("The end of the channel", null, channel.link.closure)
        same("Begun, journal", listOf(0, 1), listOf(app.report("begins"), app.entries.size))

        // Only this connection is to blame.
        app.loseInfo(0)
        channel.cut()
        channel.awaitEnd()
        app.pass(1_000)
        app.open()
        app.awaitRow(STARTED)
        "an error in the journal after 5 s, no fw_begin; `check` and `answer` work, the channel stays; the next one is updated"
    },
)
