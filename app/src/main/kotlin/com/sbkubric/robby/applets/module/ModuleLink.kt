package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.G711
import com.sbkubric.robby.core.module.ModuleAudioFrame
import com.sbkubric.robby.core.module.ModuleChannel
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.ModuleHandshake
import com.sbkubric.robby.core.module.ModuleRecord
import com.sbkubric.robby.core.module.ModuleWireException
import com.sbkubric.robby.core.module.ModuleWireSession
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import kotlinx.coroutines.delay
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * One open channel to the module, whatever carries its bytes: one key, one handshake, no resumption. [serve] is the
 * worker: it owns the state, the timers and the window. One more thread reads and one writes; neither waits for the
 * worker's locks or for SIP. [closeTransport] must end a blocked read and write.
 */
internal class ModuleLink(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeTransport: () -> Unit,
    private val clock: () -> Long,
    private val onReady: (Boolean) -> Unit,
    private val onEvent: (Event) -> Unit = {},
    private val mayAnswer: (Long) -> Boolean = { false },
    private val trusted: () -> Boolean = { true },
    private val onMediaReady: (Long, Boolean) -> Unit = { _, _ -> },
    private val onAudioStarted: (Long, Boolean) -> Unit = { _, _ -> },
    /** Call, slot of the first frame, all the sound of one record. */
    private val onPcm: (Long, Long, ByteArray) -> Unit = { _, _, _ -> },
    private val pollPcm: (Long) -> ByteArray? = { null },
    private val mayHangup: () -> Boolean = { true },
    private val audioCounters: (Long) -> BridgeAudioCounters? = { null },
    /** Called once, before the events that follow from the loss. */
    private val onClosed: (ModuleClosure) -> Unit = {},
    /** True from READY on, repeated every few seconds; false at the end. */
    private val keepAwake: (Boolean) -> Unit = {},
    /** Runs first on the worker and on the writer. */
    private val prepareThread: () -> Unit = {},
    private val frames: Int = 1,
    /** Unconfirmed frames in either direction. */
    private val window: Int = ModuleChannel.FIRST_WINDOW,
    /** The last thing that happens to the recipient's sound before it is encoded. */
    private val toGsm: (ByteArray) -> ByteArray = { it },
    /** How long the worker may sleep without looking at [clock] and [trusted]. */
    private val maxWaitMillis: Long = 250,
    /** This channel's share in the module's updates; null: it offers none. */
    private val firmware: FirmwareUpdate.Channel? = null,
    /** Whether the phone certainly has no call. Asked by the worker, and by the writer right before `fw_begin` leaves. */
    private val phoneCalm: () -> Boolean = { false },
    /** Whether the bridge that owns this channel may still begin an update. Asked under a lock: it must not wait. */
    private val mayUpdate: () -> Boolean = { false },
    /** Whether the owner still wants this number dialled. Asked by the writer right before `dial` leaves. */
    private val mayDial: (Long) -> Boolean = { false },
) : AutoCloseable {
    private sealed interface Signal {
        /** A line of the handshake, not parsed yet. */
        class Line(val bytes: ByteArray) : Signal
        class Control(val frame: ModuleControlFrame, val at: Long) : Signal
        class Audio(val frame: ModuleAudioFrame, val at: Long) : Signal
        class AudioAck(val ack: Long, val at: Long) : Signal
        data object Written : Signal
        data object Wake : Signal
    }

    /**
     * [permitted] is asked by the writer right before the record leaves: only then it can no longer be withdrawn. One that
     * is not permitted ends the channel, unless it is [unneeded]: then it is left out.
     */
    private class Job(val permitted: () -> Boolean, val unneeded: () -> Boolean, val record: () -> ModuleRecord)

    private val ended = AtomicReference<ModuleClosure?>()
    private val signals = LinkedBlockingQueue<Signal>()
    private val commands = ArrayBlockingQueue<ModuleCalls.Pending>(16)
    private val outgoing = ArrayBlockingQueue<Job>(1)
    private val session = CompletableFuture<ModuleWireSession?>()
    private val calls = ModuleCalls({ isReady }, clock, frames)
    @Volatile private var writer: Thread? = null
    @Volatile private var reader: Thread? = null
    val identity = Any()

    @Volatile private var hfp = false
    private var announced = false // Worker only.
    // The reader and the writer note their own times and compare them with the deadline before they move it: a worker
    // that was held up neither blames the module nor forgives it.
    @Volatile private var heardAt = 0L
    @Volatile private var silenceLimit = HANDSHAKE_MS
    @Volatile private var writeDeadline = Long.MAX_VALUE
    @Volatile private var initialStateDeadline = Long.MAX_VALUE
    val isReady: Boolean get() = ended.get() == null && hfp && trusted() &&
        clock() < minOf(readDeadline, writeDeadline, initialStateDeadline)
    private val readDeadline: Long get() = heardAt + silenceLimit

    /** Null while the channel is open. */
    val closure: ModuleClosure? get() = ended.get()

    /** The module has said a valid `hello`. */
    @Volatile var greeted = false
        private set

    // The worker's own.
    private val lines = ArrayDeque<ByteArray>()
    private val audio = ModuleAudio(frames, window)
    private var writing = false
    private var soundInWork: ByteArray? = null
    private var callStateKnown = false
    private val undelivered = ArrayDeque<Long>() // When the lines came that the owner has not heard of yet.
    private var served = false // Under the lock of [undelivered].
    private var orderly = true // Every signal so far made sense, and the owner has taken it.
    private var publishedSco: Long? = null
    private var publishedAudio: Long? = null
    private var counters: BridgeAudioCounters? = null // For publishedAudio.
    private var nextSlot: Long? = null // Of the module, for publishedAudio.

    fun bind(callId: Long, phoneIdle: Long = Long.MIN_VALUE): Boolean =
        !stateUpdatePending() && calls.bind(callId, phoneIdle)

    /** Takes the line of this channel for a call from the phone: its `sid`, or null if the line is not certainly free. */
    fun bindOutgoing(): Long? = if (stateUpdatePending()) null else calls.bindOutgoing()

    /** By everything that has come, the module has neither a call nor SCO, and nobody has anything to do with one. */
    fun quiet(): Boolean = calls.quiet() && !stateUpdatePending()

    /** Whether a line that came before this deadline has not been handed on yet. Never after the end of [serve]. */
    fun holdsBack(deadline: Long): Boolean = synchronized(undelivered) { !served && undelivered.any { it < deadline } }

    /** The clock is read under the lock: a line either has come after a deadline or is seen by [holdsBack]. */
    private fun arrived(record: ModuleRecord): Long = synchronized(undelivered) {
        (firmware?.received(clock) ?: clock()).also { if (record.type == ModuleChannel.LINE) undelivered.add(it) }
    }

    private fun delivered(at: Long) { synchronized(undelivered) { undelivered.remove(at) } }

    fun release(callId: Long) = calls.release(callId)

    fun dispatch(effect: Effect): Boolean {
        var full = false
        val queued = calls.enqueue(effect) { pending -> commands.offer(pending).also { full = !it } }
        if (full) end(ModuleClosure.QUEUE_FULL)
        signals.add(Signal.Wake)
        return queued
    }

    /** A written command or ACK is not proof of hangup. Wait for CALL to retire this owned target. */
    suspend fun awaitGsmDrain() {
        while (calls.awaitingHangup()) delay(20)
    }

    /** Blocks until the channel is over. Use an instance once. */
    fun serve() {
        val key = ByteArray(ModuleHandshake.MODULE_KEY_BYTES).also(SecureRandom()::nextBytes)
        val extended = firmware?.extended == true
        val setup = ModuleChannel.setup(key, window, extended)
        try {
            prepareThread()
            heardAt = clock() // Not moved by the lines of the handshake.
            reader = thread(isDaemon = true, name = "Robby module reader") {
                guarded(ModuleClosure.CLOSED, ::read)
                firmware?.closed(clock()) // Here, so that it follows everything that has been read.
            }
            writer = thread(isDaemon = true, name = "Robby module writer") { guarded(ModuleClosure.WRITE_FAILED, ::write) }
            hand(setup)
            ModuleHandshake.accept(key, HandshakeInput(), HandshakeOutput()).use { wire ->
                wire.firmware = extended
                heardAt = clock()
                silenceLimit = SILENCE_MS
                initialStateDeadline = heardAt + HANDSHAKE_MS
                keepAwake(true)
                session.complete(wire)
                try {
                    run(wire)
                } finally {
                    // An answer to the update or the end of a call may have come before the end, and the reader still needs the keys.
                    if (firmware?.listening() == true || calls.awaitsEnd()) reader?.join(READER_LIMIT_MS)
                    while (firmware?.applying() == true) reader?.join(10)
                }
            }
        } catch (e: ModuleWireException) {
            end(ModuleClosure.of(e.reason))
        } catch (_: IOException) {
            end(ModuleClosure.BAD_DATA) // A control body that makes no sense; every other cause is recorded already.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: RuntimeException) {
            // A failing owner callback must not leave the channel open.
        } finally {
            key.fill(0)
            setup.body.fill(0)
            end(ModuleClosure.FAULT)
            writer?.interrupt() // The end may have come before the writer was known.
            if (reader == null) firmware?.closed(clock())
            if (orderly) runCatching { receiveLastWords() }
            runCatching { onClosed(checkNotNull(ended.get())) }
            calls.abandonDial()
            calls.verdict()?.let { runCatching { onEvent(it) } }
            calls.lost()?.let { runCatching { onEvent(it) } }
            runCatching { publishMedia() }
            if (hfp) {
                hfp = false
                runCatching { onReady(false) }
            }
            synchronized(undelivered) { served = true }
            signals.clear()
            commands.clear()
            runCatching { keepAwake(false) }
        }
    }

    // --- Reader and writer -------------------------------------------------------------------------------------------

    private fun read() {
        val source = input.buffered()
        // HANDSHAKE: `hello` and `finish`. Only the worker can tell whether they are right, so wait for its verdict.
        repeat(2) {
            val record = ModuleChannel.FROM_MODULE.read(source) ?: return
            if (clock() >= readDeadline) return end(silence())
            if (record.type != ModuleChannel.LINE) return end(ModuleClosure.BAD_DATA)
            signals.add(Signal.Line(ModuleChannel.checkLine(record.body)))
        }
        val wire = session.get() ?: return
        // After the end only the module's answers to an update and the end of a call from the phone still matter: what has come of
        // them is read to the last.
        while (ended.get() == null || firmware?.listening() == true || calls.awaitsEnd()) {
            val record = ModuleChannel.FROM_MODULE.read(source) ?: return
            val at = arrived(record)
            val signal = try {
                if (at >= readDeadline) return end(silence())
                when (record.type) {
                    ModuleChannel.LINE -> {
                        val frame = wire.readControl(ModuleChannel.checkLine(record.body).inputStream()) ?: return
                        if (frame.type == ModuleControlType.FW_INFO || frame.type == ModuleControlType.FW_STATUS) {
                            if (!heardOfUpdate(frame, at)) return end(ModuleClosure.UPDATE)
                            Signal.Wake
                        } else Signal.Control(frame, at)
                    }
                    ModuleChannel.AUDIO -> Signal.Audio(wire.decodeAudio(record.body), at)
                    else -> Signal.AudioAck(ModuleChannel.audioAck(record), at)
                }
            } finally {
                firmware?.applied()
            }
            if (signal is Signal.Control) calls.heard(signal.frame) else if (signal == Signal.Wake) delivered(at)
            heardAt = at
            if (signals.size >= MAX_UNREAD) return end(ModuleClosure.QUEUE_FULL)
            signals.add(signal)
            if (signal is Signal.Control) heardOfCalls(signal.frame, at)
        }
    }

    // The update hears of everything from the reader, in the order in which it has come and before the end of the channel:
    // the worker may be held up, and after the end it applies nothing. False: the channel has to be closed.
    private fun heardOfUpdate(frame: ModuleControlFrame, at: Long): Boolean {
        if (firmware == null) return false
        if (frame.type == ModuleControlType.FW_INFO) return firmware.info(FirmwareWire.info(frame.payload), at)
        val status = try {
            FirmwareWire.status(frame.payload)
        } catch (_: ModuleWireException) {
            null
        }
        return firmware.status(status, at)
    }

    private var hfpHeard = false // Reader only, like the next one.
    private var callHeard = false

    /** Whether these reports are right is up to the worker. */
    private fun heardOfCalls(report: ModuleControlFrame, at: Long) {
        if (firmware == null) return
        val known = hfpHeard && callHeard
        when (report.type) {
            ModuleControlType.HFP -> hfpHeard = true
            ModuleControlType.CALL -> {
                callHeard = true
                firmware.called(idle = report.payload.size >= 6 && report.payload[0] == 0.toByte() && report.payload[5] == 0.toByte())
            }
            else -> Unit
        }
        if (!known && hfpHeard && callHeard) firmware.ready(at)
    }

    private fun write() {
        prepareThread()
        while (ended.get() == null) {
            val job = outgoing.take()
            if (!trusted()) return end(ModuleClosure.HEADSET_LOST)
            if (job.permitted()) {
                ModuleChannel.TO_MODULE.write(output, job.record())
                if (clock() >= writeDeadline) return end(ModuleClosure.WRITE_STALLED)
            } else if (!job.unneeded()) return end(ModuleClosure.REVOKED)
            writeDeadline = Long.MAX_VALUE
            signals.add(Signal.Written)
        }
    }

    /** Whichever thread stops ends the channel; the first reason stays. */
    private fun guarded(whenStopped: ModuleClosure, work: () -> Unit) {
        try {
            work()
        } catch (e: ModuleWireException) {
            end(ModuleClosure.of(e.reason))
        } catch (_: IOException) {
            // Disconnected. No system messages in logs: they may contain addresses.
        } catch (_: InterruptedException) {
            // Ended by another thread.
        } catch (_: RuntimeException) {
            // For example, a permission withdrawn from an open socket.
        } finally {
            end(whenStopped)
        }
    }

    // --- Handshake: the codec sees plain streams, the module sees LINE records -------------------------------------

    private inner class HandshakeInput : InputStream() {
        private var line = ByteArray(0)
        private var at = 0

        override fun read(): Int {
            if (at == line.size) {
                await { lines.isNotEmpty() }
                line = lines.removeFirst()
                at = 0
            }
            return line[at++].toInt() and 0xff
        }
    }

    private inner class HandshakeOutput : OutputStream() {
        override fun write(octet: Int) = throw UnsupportedOperationException()
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            greeted = true // The codec answers only a valid hello.
            await { !writing }
            hand(ModuleChannel.line(bytes.copyOfRange(offset, offset + length)))
        }
    }

    private fun await(condition: () -> Boolean) {
        while (!condition()) {
            val signal = signals.poll() ?: run {
                if (!alive()) throw IOException("Module channel is closed")
                poll(minOf(readDeadline, writeDeadline))
            }
            when (signal) {
                is Signal.Line -> lines.addLast(signal.bytes)
                Signal.Written -> written()
                else -> Unit
            }
        }
    }

    // --- Worker ------------------------------------------------------------------------------------------------------

    private fun run(wire: ModuleWireSession) {
        var pingAt = clock() + PING_MS
        while (true) {
            // Everything that has already come precedes the verdict on what has not.
            receiveAll()
            if (!alive()) return
            if (firmware?.expired(clock()) == true) return end(ModuleClosure.UPDATE)
            publishMedia() // The owner may have released the call meanwhile.
            val sid = publishedAudio
            if (sid != null && !stateUpdatePending()) audio.tick(clock()) { pollPcm(sid) }
            if (!writing) sendCommand(wire)
            if (!writing && clock() >= pingAt && !sendOverdueAck()) {
                hand(ModuleChannel.line(wire.encodeControl(ModuleControlType.PING, 0, byteArrayOf())))
                pingAt = clock() + PING_MS
                keepAwake(true)
            }
            if (!writing && firmware != null && !sendOverdueAck()) sendFirmware(wire, firmware)
            if (!writing && !stateUpdatePending()) sendAudio(wire)

            poll(minOf(audio.wakeAt(writerFree = !writing), if (writing) writeDeadline else pingAt, readDeadline, initialStateDeadline))
                ?.takeIf { usable() || it.isLastWord }?.let(::receive)
        }
    }

    private fun usable() = ended.get() == null && trusted()

    private fun receiveAll() {
        while (usable()) receive(signals.poll() ?: break)
    }

    private fun poll(until: Long): Signal? =
        signals.poll((until - clock()).coerceIn(0, maxWaitMillis), TimeUnit.MILLISECONDS)

    /** Every reason of 3.5 that only time or the owner can bring. */
    private fun alive(): Boolean {
        val now = clock()
        when {
            ended.get() != null -> return false
            !trusted() -> end(ModuleClosure.HEADSET_LOST)
            now >= writeDeadline -> end(ModuleClosure.WRITE_STALLED)
            now >= readDeadline -> end(silence())
            now >= initialStateDeadline -> end(ModuleClosure.NO_CALL_STATE)
            audio.stalled(now) -> end(ModuleClosure.UNCONFIRMED)
            else -> return true
        }
        return false
    }

    private fun silence(): ModuleClosure = when {
        !session.isDone -> ModuleClosure.NO_ANSWER
        silenceLimit == CALL_SILENCE_MS -> ModuleClosure.SILENT_IN_CALL
        else -> ModuleClosure.SILENT
    }

    private fun receive(signal: Signal) {
        orderly = false
        when (signal) {
            is Signal.Control -> {
                if (signal.at >= initialStateDeadline) stop(ModuleClosure.NO_CALL_STATE)
                receive(signal.frame, signal.at)
                delivered(signal.at)
            }
            is Signal.Audio -> {
                val frame = signal.frame
                audio.received(frame.sequence, signal.at)
                confirmed(frame.ack, signal.at)
                if (frame.sessionId == publishedAudio && frame.ulaw.size != frames * ModuleWireSession.FRAME_BYTES) {
                    stop(ModuleClosure.BAD_DATA)
                }
                // A tail of the previous call is counted above and goes no further.
                if (frame.sessionId == publishedAudio && calls.media().audioId == frame.sessionId) play(frame)
            }
            is Signal.AudioAck -> confirmed(signal.ack, signal.at)
            Signal.Written -> written()
            is Signal.Line, Signal.Wake -> Unit
        }
        publishMedia()
        orderly = true
    }

    private val Signal.isLastWord get() = this is Signal.Control && frame.type == ModuleControlType.DIAL_STATE

    /** What the module has said of a call from the phone before the channel ended comes before that end, however late it is. */
    private fun receiveLastWords() {
        while (true) {
            val signal = signals.poll() ?: return
            if (signal.isLastWord) receive(signal)
        }
    }

    private fun receive(frame: ModuleControlFrame, at: Long) {
        when (frame.type) {
            ModuleControlType.HFP -> {
                if (frame.sessionId != 0L || frame.payload.size != 1 || frame.payload[0] !in 0..1) stop(ModuleClosure.BAD_DATA)
                if (frame.payload[0] == 0.toByte()) stop(ModuleClosure.HEADSET_LOST)
                hfp = true
            }
            ModuleControlType.CALL -> {
                calls.state(frame, at)?.let(onEvent)
                callStateKnown = true
            }
            ModuleControlType.ACK, ModuleControlType.ERROR -> calls.reply(frame, at).let { reply ->
                reply.event?.let(onEvent)
                reply.audioRejected?.let { onAudioStarted(it, false) }
            }
            ModuleControlType.DIAL_STATE -> {
                calls.verdict()?.let(onEvent) // The module may be faster than our own writer's word.
                calls.dialState(frame, at)?.let(onEvent)
            }
            ModuleControlType.PING -> Unit
            else -> stop(ModuleClosure.BAD_DATA)
        }
        // Both came in time, so the deadline is met, however late it is now.
        if (hfp && callStateKnown) initialStateDeadline = Long.MAX_VALUE
        if (!announced && isReady) {
            announced = true
            onReady(true)
        }
    }

    private fun play(frame: ModuleAudioFrame) {
        val pcm = G711.decode(frame.ulaw)
        nextSlot?.let { if (frame.slot > it) counters?.framesWithheld((frame.slot - it).toInt()) }
        nextSlot = frame.slot + frames
        repeat(frames) { counters?.frameFromModule(pcm.copyOfRange(it * PCM_BYTES, (it + 1) * PCM_BYTES)) }
        onPcm(frame.sessionId, frame.slot, pcm)
    }

    private fun confirmed(ack: Long, at: Long) {
        if (audio.stalled(at)) stop(ModuleClosure.UNCONFIRMED)
        if (!audio.acknowledged(ack, at)) stop(ModuleClosure.BAD_ORDER)
    }

    private fun sendCommand(wire: ModuleWireSession) {
        while (!writing) {
            val pending = commands.peek() ?: return
            // The owner comes first, because the answer may take a while. Then everything that has come is applied: a
            // number is used up only for a command that is right by all that is known.
            val allowed = pending.effect is Effect.AnswerGsm && mayAnswer(pending.effect.callId)
            receiveAll()
            if (sendOverdueAck()) return // The command keeps its place.
            val decision = calls.prepare(pending, allowed)
            if (decision.wait) return // Nothing else can be asked for meanwhile: there is no bridge.
            commands.remove()
            val command = decision.command
            if (command?.type == ModuleControlType.DIAL) {
                sendDial(wire, command)
            } else if (command?.type == ModuleControlType.DIAL_CANCEL) {
                sendDialEnd(wire, command)
            } else if (command?.type == ModuleControlType.HANGUP) {
                sendHangup(wire, command)
            } else if (command != null) {
                val line = wire.encodeControl(command.type, command.sid, command.body)
                // From here on the sequence can be neither skipped nor reused, so a withdrawn command ends the channel.
                if (withdrawn(command)) stop(ModuleClosure.REVOKED)
                hand(ModuleChannel.line(line)) { !withdrawn(command) }
            }
            decision.event?.let(onEvent)
            publishMedia()
        }
    }

    /**
     * Its line is encoded by the writer after the last check, so a hangup that has lost its call to the phone uses up no
     * number and costs nothing. The worker encodes nothing before the writer has finished.
     */
    private fun sendHangup(wire: ModuleWireSession, command: ModuleCalls.Command) {
        val job = Job(
            permitted = { !withdrawn(command) && calls.hangupLeaves(command) },
            unneeded = { calls.soundLost(command) },
            record = { ModuleChannel.line(wire.encodeControl(command.type, command.sid, command.body)) },
        )
        if (!withdrawn(command)) hand(job) else if (!job.unneeded()) stop(ModuleClosure.REVOKED)
    }

    /** Like a hangup and `fw_begin`: a number that is withdrawn in time uses up nothing and costs nothing. */
    private fun sendDial(wire: ModuleWireSession, command: ModuleCalls.Command) = hand(Job(
        permitted = {
            val wanted = mayDial(command.sid) // It takes a while, so what has been read meanwhile comes after it.
            calls.dialLeaves(command, wanted && signals.none { it is Signal.Control && busy(it.frame) })
        },
        unneeded = { true },
        record = { ModuleChannel.line(wire.encodeControl(command.type, command.sid, command.body)) },
    ))

    private fun busy(report: ModuleControlFrame): Boolean = when (report.type) {
        ModuleControlType.HFP -> report.payload.firstOrNull() != 1.toByte()
        ModuleControlType.CALL -> report.payload.size < 6 || report.payload[0] != 0.toByte() || report.payload[5] != 0.toByte()
        else -> false
    }

    /** `hangup` if the module has given a token by then, `dial_cancel` otherwise. */
    private fun sendDialEnd(wire: ModuleWireSession, command: ModuleCalls.Command) {
        var end: ModuleCalls.Command? = null
        hand(Job(
            permitted = { mayHangup() && calls.endLeaves(command.sid).also { end = it } != null },
            unneeded = { calls.endLeaves(command.sid) == null },
            record = { checkNotNull(end).let { ModuleChannel.line(wire.encodeControl(it.type, it.sid, it.body)) } },
        ))
    }

    /** Right before a line is encoded: a line takes the time of a write, and there may be a whole queue of them. */
    private fun sendOverdueAck(): Boolean {
        val overdue = audio.overdueAck(clock()) ?: return false
        hand(ModuleChannel.audioAck(overdue.ack))
        return true
    }

    /** For ATA and CHUP. The module itself refuses any other command that has come too late, and nothing is lost by it. */
    private fun withdrawn(command: ModuleCalls.Command): Boolean = when (command.type) {
        ModuleControlType.ANSWER -> !mayAnswer(command.sid)
        ModuleControlType.HANGUP -> !mayHangup()
        else -> return false
    } || !calls.canWrite(command) || signals.any { it is Signal.Control && calls.contradicts(command, it.frame) }

    /**
     * `fw_begin` is encoded by the writer after the last check, like a hangup: until then any call may take the line away, and
     * that must use up no number.
     */
    private fun sendFirmware(wire: ModuleWireSession, firmware: FirmwareUpdate.Channel) {
        val request = firmware.next(clock()) { mayUpdate() && calm() } ?: return
        if (request.type != ModuleControlType.FW_BEGIN) {
            return hand(ModuleChannel.line(wire.encodeControl(request.type, 0, request.body)))
        }
        hand(Job(
            permitted = { firmware.mayBegin(calm(), mayUpdate) },
            unneeded = { true },
            record = { ModuleChannel.line(wire.encodeControl(request.type, 0, request.body)) },
        ))
    }

    /** Any thread: by all that is known here, and by all that has come and waits to be applied, there is no call. */
    private fun calm(): Boolean = calls.quiet() && commands.isEmpty() && !stateUpdatePending() && phoneCalm()

    private fun sendAudio(wire: ModuleWireSession) {
        when (val next = audio.next(clock())) {
            is ModuleAudio.Outgoing.Audio -> {
                soundInWork = next.pcm
                hand(ModuleRecord(ModuleChannel.AUDIO, wire.encodeAudio(next.sid, next.slot, next.ack, G711.encode(toGsm(next.pcm)))))
            }
            is ModuleAudio.Outgoing.Ack -> hand(ModuleChannel.audioAck(next.ack))
            null -> Unit
        }
    }

    /** The writer's queue holds the one record in work. */
    private fun hand(record: ModuleRecord, permitted: () -> Boolean = { true }) = hand(Job(permitted, { false }) { record })

    private fun hand(job: Job) {
        if (!alive()) throw IOException("Module channel is closed")
        check(!writing)
        writing = true
        writeDeadline = clock() + WRITE_MS
        outgoing.put(job)
    }

    private fun written() {
        writing = false
        calls.verdict()?.let(onEvent)
        soundInWork?.let { pcm ->
            for (from in pcm.indices step PCM_BYTES) counters?.frameToModule(pcm.copyOfRange(from, from + PCM_BYTES))
        }
        soundInWork = null
    }

    private fun stateUpdatePending() = signals.any {
        it is Signal.Control && (it.frame.type == ModuleControlType.CALL || it.frame.type == ModuleControlType.HFP)
    }

    private fun publishMedia() {
        val media = calls.media()
        if (media.scoId != publishedSco) {
            publishedSco?.let { onMediaReady(it, false) }
            publishedSco = media.scoId
            media.scoId?.let { onMediaReady(it, true) }
        }
        if (media.audioId != publishedAudio) {
            publishedAudio?.let {
                if (media.pausedId == it) audio.pause() else audio.stop()
                onAudioStarted(it, false)
            }
            publishedAudio = media.audioId
            counters = media.audioId?.let(audioCounters)?.also { it.window(window) }
            nextSlot = null
            media.audioId?.let {
                audio.start(it, clock(), counters)
                onAudioStarted(it, true)
            }
            silenceLimit = if (publishedAudio != null) CALL_SILENCE_MS else SILENCE_MS
        }
    }

    private fun stop(reason: ModuleClosure): Nothing {
        end(reason)
        throw IOException("Module channel is closed")
    }

    /** Any thread. Only the first reason counts. */
    private fun end(reason: ModuleClosure) {
        if (!ended.compareAndSet(null, reason)) return
        runCatching { closeTransport() }
        session.complete(null)
        writer?.interrupt()
        signals.add(Signal.Wake)
    }

    override fun close() = end(ModuleClosure.HEADSET_LOST)

    /** The update's own timer, on any thread and without waiting: this channel's threads may hang and see no deadline. */
    fun updateExpired() = end(ModuleClosure.UPDATE)

    /**
     * For whoever knows that the transport is closed, on a thread that may wait a little: an update ends with it even if
     * neither the worker nor the reader comes back.
     */
    fun transportClosed() {
        reader?.join(READER_LIMIT_MS)
        firmware?.closed(clock())
    }

    private companion object {
        const val PCM_BYTES = 320
        const val HANDSHAKE_MS = 5_000L
        const val PING_MS = 5_000L
        const val SILENCE_MS = 15_000L
        const val CALL_SILENCE_MS = 3_000L
        const val WRITE_MS = 2_000L
        const val MAX_UNREAD = 64
        /** Reading ends with the transport; this is for one that does not. */
        const val READER_LIMIT_MS = 1_000L
    }
}
