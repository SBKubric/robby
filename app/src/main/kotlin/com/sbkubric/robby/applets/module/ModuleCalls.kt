package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.NotDialledReason
import com.sbkubric.robby.core.module.DialEnd
import com.sbkubric.robby.core.module.DialState
import com.sbkubric.robby.core.module.DialWire
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType as Type
import java.io.IOException
import java.nio.ByteBuffer

/** Call authority belongs to this Wire link only. The monitor never protects I/O or callbacks. */
internal class ModuleCalls(private val ready: () -> Boolean, private val clock: () -> Long, private val audioFrames: Int) {
    private enum class State { IDLE, RINGING, ACTIVE, WAITING, OUTGOING }
    private enum class Check { NEW, SENT, GRANTED, CLOSED }
    private enum class Answer { NEW, SENT, ACKED, OWNED, REJECTED }
    private enum class Audio { NEW, START_SENT, STARTED, STOP_SENT, DONE }
    private class Binding(val id: Long, val token: Int, val ringReceivedAt: Long) {
        var released = false
        var check = Check.NEW
        var checkUntil = 0L
        var answer = Answer.NEW
        var hangupQueued = false
        var hangupPrepared = false
        var hangupSent = false // The writer has let it go. Until then SCO that goes takes it away.
        var hangupRefused = false
        var ended = false
        // Its bridge is over, but its ATA may still turn out to have worked. Until then we may put it down, provided that
        // its sound is with the module: whoever has taken the sound to the phone is talking there.
        var lateUntil = Long.MIN_VALUE
        var lateHangup = false
        var scoSeen = false // While the call was active: a ringing tone does not count.
        var scoGone = false // For good: whoever has the sound now decides about the call.
        var soundTakenAt = Long.MIN_VALUE
        var audio = Audio.NEW
        var stopRequested = false
    }

    private enum class Dial { NEW, QUEUED, SENT, DROPPED }

    /** A call from the phone. Unlike an incoming one it gets its token from `dial_state` only, never from `call`. */
    private class Outgoing(val sid: Long) {
        var released = false
        var dial = Dial.NEW
        var dialledAt = 0L
        var dropped = NotDialledReason.REFUSED
        var verdictTold = false
        var phase: DialState.Phase? = null
        var token = 0
        var endAsked = false
        var audio = Audio.NEW
        var stopRequested = false
        var otherTold = false
        val over get() = phase == DialState.Phase.END || phase == DialState.Phase.REFUSED
        val answered get() = phase == DialState.Phase.ANSWERED
    }

    private var state: State? = null
    private var stateToken = 0
    private var sco = false
    // By the reports that have come, applied or not. A token never means another call.
    private var soundToken = 0
    private var soundLostToken = 0
    private var eligibleToken = 0
    private var eligibleAt = Long.MIN_VALUE
    private val seenRings = mutableSetOf<Int>()
    private var binding: Binding? = null
    private var lastBoundId = 0L
    private var outgoing: Outgoing? = null // Holds the line of this channel.
    private var lastDialled: Outgoing? = null // The module may still speak of it.
    private var dialled = 0L // Numbers that may have reached the module.
    private var unconfirmed: Binding? = null // A hangup under way. Its ack may come after the end of the call.

    data class Pending(val effect: Effect, val expiresAt: Long)
    data class Command(val type: Type, val sid: Long, val body: ByteArray, val before: Long) {
        override fun toString() = "Command(redacted)" // The body may be a number.
    }
    /** [wait]: neither yes nor no yet, so ask again. */
    data class Decision(val command: Command? = null, val event: Event? = null, val wait: Boolean = false)
    data class Reply(val event: Event? = null, val audioRejected: Long? = null)
    /** [pausedId]: its sound goes on as soon as SCO is back. */
    data class Media(val scoId: Long?, val audioId: Long?, val pausedId: Long? = null)

    @Synchronized
    fun bind(id: Long, phoneIdle: Long): Boolean {
        if (!ready() || id <= 0 || outgoing != null) return false
        val current = binding
        if (current != null) return current.id == id && !current.released && current.ringReceivedAt > phoneIdle
        if (id <= lastBoundId || eligibleToken == 0 || eligibleAt <= phoneIdle ||
            state != State.RINGING || stateToken != eligibleToken) return false
        binding = Binding(id, eligibleToken, eligibleAt)
        lastBoundId = id
        eligibleToken = 0
        return true
    }

    /** The number of a call is used up only by a `dial` that may have left. */
    @Synchronized
    fun bindOutgoing(): Long? {
        if (!ready() || !quiet() || dialled == DialWire.MAX_COUNTER) return null
        return Outgoing(DialWire.sid(dialled + 1)).also { outgoing = it }.sid
    }

    @Synchronized
    fun release(id: Long) {
        outgoing?.takeIf { it.sid == id }?.let {
            it.released = true
            it.stopRequested = true
            letGo()
        }
        binding?.takeIf { it.id == id && !it.released }?.let {
            it.released = true
            if (it.answer == Answer.SENT || it.answer == Answer.ACKED || it.answer == Answer.OWNED) limitLateHangup(it)
            it.stopRequested = true
        }
    }

    @Synchronized
    fun enqueue(effect: Effect, offer: (Pending) -> Boolean): Boolean {
        if (DialWire.outgoing(effect.callId)) return enqueueOutgoing(effect, offer)
        val call = binding?.takeIf { it.id == effect.callId && ready() } ?: return false
        // The owner may ask for a late hangup just before it lets the call go.
        val late = effect is Effect.HangUpGsm && (effect.late || call.released)
        if (late) limitLateHangup(call)
        // All that a finished bridge may still do is put down a call that has turned out to be its own.
        if (if (late) call.hangupQueued || !mayHangUpLate(call) else call.released) return false
        if (call.token != stateToken || effect !is Effect.CheckIncoming && effect !is Effect.AnswerGsm &&
            effect !is Effect.HangUpGsm && effect !is Effect.StartAudio && effect !is Effect.StopAudio
        ) return false
        // Ending is right for as long as the call is the bridge's own; only then would nobody else end it.
        val ends = effect is Effect.HangUpGsm || effect is Effect.StopAudio
        val queued = offer(Pending(effect, if (late) call.lateUntil else if (ends) Long.MAX_VALUE else clock() + 2_000))
        if (effect is Effect.HangUpGsm && queued) {
            call.hangupQueued = true
            call.lateHangup = late
        }
        if (effect is Effect.StopAudio) call.stopRequested = true
        return queued
    }

    @Synchronized
    fun awaitingHangup(): Boolean = ready() && binding?.let {
        it.hangupQueued && !it.hangupRefused && it.answer == Answer.OWNED && active(it) &&
            (it.hangupSent || if (it.lateHangup) mayHangUpLate(it) else !it.scoGone)
    } == true

    private fun limitLateHangup(call: Binding) {
        if (call.lateUntil == Long.MIN_VALUE) call.lateUntil = clock() + 5_000
    }

    /** SCO may still have to come up. */
    private fun mayHangUpLate(call: Binding) = call.answer == Answer.OWNED && !call.scoGone && clock() < call.lateUntil

    @Synchronized
    fun prepare(pending: Pending, answerAllowed: Boolean): Decision {
        val effect = pending.effect
        if (DialWire.outgoing(effect.callId)) return prepareOutgoing(pending)
        val call = binding?.takeIf { it.id == effect.callId && ready() } ?: return Decision()
        val now = clock()
        if (call.released && effect !is Effect.HangUpGsm && effect !is Effect.StopAudio) return Decision()
        val token = ByteBuffer.allocate(4).putInt(call.token).array()
        fun send(type: Type, body: ByteArray = token, before: Long = pending.expiresAt) =
            Decision(Command(type, call.id, body, before))
        if (effect is Effect.AnswerGsm) {
            if (call.answer != Answer.NEW || call.check != Check.GRANTED || !ringing(call)) return Decision()
            call.check = Check.CLOSED  // A grant can authorize at most one ATA.
            if (!answerAllowed || now >= minOf(effect.beforeMillis, pending.expiresAt, call.checkUntil)) {
                call.answer = Answer.REJECTED
                return Decision(event = Event.GsmAnswerRejected(call.id))
            }
            call.answer = Answer.SENT
            return send(Type.ANSWER, before = minOf(effect.beforeMillis, pending.expiresAt, call.checkUntil))
        }
        if (now >= pending.expiresAt) return Decision()
        return when (effect) {
            is Effect.CheckIncoming -> if (call.check == Check.NEW && ringing(call)) {
                call.check = Check.SENT
                // Starting at transmission is conservative: peer processing and ACK latency count.
                call.checkUntil = now + 2_000
                send(Type.CHECK)
            } else Decision()
            is Effect.HangUpGsm -> when {
                call.answer != Answer.OWNED || !active(call) || call.hangupPrepared || call.scoGone -> Decision()
                call.lateHangup && !sco -> Decision(wait = true)
                else -> {
                    call.hangupPrepared = true
                    send(Type.HANGUP)
                }
            }
            is Effect.StartAudio -> if (call.answer == Answer.OWNED && active(call) && sco &&
                call.audio == Audio.NEW && !call.stopRequested && !call.hangupPrepared
            ) {
                call.audio = Audio.START_SENT
                send(Type.AUDIO_START, byteArrayOf(CODEC_ULAW, audioFrames.toByte()))
            } else Decision()
            is Effect.StopAudio -> if (call.audio == Audio.START_SENT || call.audio == Audio.STARTED) {
                call.audio = Audio.STOP_SENT
                send(Type.AUDIO_STOP, byteArrayOf())
            } else Decision()
            else -> Decision()
        }
    }

    /** Whether a prepared ATA or CHUP is still right. */
    @Synchronized
    fun canWrite(command: Command): Boolean {
        val call = binding?.takeIf { it.id == command.sid && ready() && clock() < command.before } ?: return false
        if (command.type == Type.ANSWER) return !call.released && ringing(call)
        return active(call) && call.answer == Answer.OWNED && !soundLost(command)
    }

    /** Whether SCO has left the conversation that this CHUP would end. It stays so even if SCO comes back. */
    @Synchronized
    fun soundLost(command: Command): Boolean = ByteBuffer.wrap(command.body).int == soundLostToken

    /** The writer's last question about a CHUP. After a yes SCO goes because of it. */
    @Synchronized
    fun hangupLeaves(command: Command): Boolean = canWrite(command).also { leaves ->
        if (leaves) binding?.let {
            it.hangupSent = true
            unconfirmed = it
        }
    }

    /** For a report that has just been read and still has to wait for [state]: a CHUP must not overtake it. */
    @Synchronized
    fun heard(report: ModuleControlFrame) {
        val body = report.payload
        if (body.size < 6 || body[0].toInt() != State.ACTIVE.ordinal) return // Only CALL is as long as that.
        val token = ByteBuffer.wrap(body, 1, 4).int
        if (body[5] == 1.toByte()) soundToken = token else if (token == soundToken) soundLostToken = token
    }

    /** Whether a report that has not been applied yet takes the right to this ATA or CHUP away. */
    fun contradicts(command: Command, report: ModuleControlFrame): Boolean = when (report.type) {
        Type.HFP -> report.payload.firstOrNull() != 1.toByte()
        Type.CALL -> {
            val needed = if (command.type == Type.ANSWER) State.RINGING else State.ACTIVE
            report.payload.size < 6 || report.payload[0].toInt() != needed.ordinal ||
                !report.payload.copyOfRange(1, 5).contentEquals(command.body)
        }
        else -> false
    }

    @Synchronized
    fun media(): Media {
        outgoing?.let { return media(it) }
        val call = binding?.takeIf { !it.released && ready() && it.token == stateToken && sco }
            ?: return Media(null, null)
        val flows = !call.stopRequested && !call.hangupPrepared && active(call) && call.audio == Audio.STARTED
        return Media(call.id, call.id.takeIf { flows })
    }

    @Synchronized
    fun state(frame: ModuleControlFrame, receivedAt: Long): Event? {
        val body = frame.payload
        if (frame.sessionId != 0L || body.size !in 6..70 || body[5].toInt() !in 0..1 ||
            (6 until body.size).any { body[it] < 0 }
        ) invalid()
        val next = State.entries.getOrNull(body[0].toInt()) ?: invalid()
        val token = ByteBuffer.wrap(body, 1, 4).int
        if (next == State.IDLE && token != 0 || next == State.RINGING && token == 0) invalid()
        if (next != State.RINGING || token != stateToken) eligibleToken = 0
        if (next == State.RINGING && (state != State.RINGING || token != stateToken)) {
            // Bound memory for an always-on server; rotate the connection before forgetting tokens.
            if (seenRings.size >= 4096) invalid()
            val fresh = seenRings.add(token)
            if (fresh && state == State.IDLE && outgoing == null) {
                eligibleToken = token
                eligibleAt = receivedAt
            }
        }
        heard(frame)
        state = next
        stateToken = token
        sco = body[5] == 1.toByte()
        outgoing?.let { return otherCall(it) }
        val call = binding ?: return null
        if (!sco && call.audio != Audio.NEW) call.stopRequested = true
        val soundLeaves = active(call) && call.scoSeen && !sco && !call.scoGone
        if (active(call) && sco) call.scoSeen = true
        if (soundLeaves) call.scoGone = true
        val invalidation = when {
            next == State.IDLE -> Event.GsmEnded(call.id)
            next == State.WAITING -> Event.CallWaiting(call.id)
            call.token != token || next == State.OUTGOING || next == State.RINGING && call.answer == Answer.OWNED ->
                Event.GsmTakenLocally(call.id)
            next == State.ACTIVE && (call.answer == Answer.NEW || call.answer == Answer.REJECTED) ->
                Event.GsmTakenLocally(call.id)
            else -> null
        }
        if (invalidation != null) {
            binding = null
            call.ended = invalidation is Event.GsmEnded
            // Android puts SCO down before it tells the end of a call: what looked like a move to the phone was that end.
            val corrects = call.ended && receivedAt < call.soundTakenAt + END_AFTER_SCO_MS
            return invalidation.takeIf { !call.released || corrects }
        }
        // Not if SCO has gone because of our own hangup, and nobody asks after a bridge that wants nothing of the call.
        val concerned = !call.released || call.hangupQueued && !call.lateHangup
        if (soundLeaves && call.answer == Answer.OWNED && !call.hangupSent && concerned) {
            call.soundTakenAt = receivedAt
            return Event.SoundTaken(call.id)
        }
        return ownership(call, receivedAt)
    }

    @Synchronized
    fun reply(frame: ModuleControlFrame, receivedAt: Long): Reply {
        if (frame.sessionId <= 0 || frame.payload.size != 5) invalid()
        val body = ByteBuffer.wrap(frame.payload)
        val code = body.get().toInt()
        val token = body.int
        if (code !in COMMAND_CODES) invalid()
        val ok = frame.type == Type.ACK
        if (DialWire.outgoing(frame.sessionId)) return replyOutgoing(frame.sessionId, code, token, ok)
        if (code == HANGUP) {
            // Refused or not, it is not repeated.
            val asked = unconfirmed?.takeIf { it.id == frame.sessionId && it.token == token } ?: return Reply()
            unconfirmed = null
            if (ok) return Reply(Event.GsmHungUp(asked.id).takeIf { asked.lateHangup })
            asked.hangupRefused = true
            return Reply(Event.GsmHangupRefused(asked.id).takeUnless { asked.ended })
        }
        val call = binding?.takeIf { it.id == frame.sessionId && it.token == token } ?: return Reply()
        if (code == AUDIO_STOP && call.audio == Audio.STOP_SENT) {
            call.audio = Audio.DONE
            return Reply()
        }
        if (call.released && code != ANSWER) return Reply()
        return when (code) {
            CHECK -> {
                if (call.check != Check.SENT) return Reply()
                // Whether the consent is still fresh enough for ATA is up to prepare().
                val expired = receivedAt >= call.checkUntil
                if (!ok || !ringing(call) || expired) {
                    call.check = Check.CLOSED
                    return Reply(Event.IncomingCheckFailed(call.id, expired))
                }
                call.check = Check.GRANTED
                Reply(Event.IncomingConfirmed(call.id))
            }
            ANSWER -> {
                if (call.answer != Answer.SENT) return Reply()
                if (!ok) {
                    call.answer = Answer.REJECTED
                    Reply(Event.GsmAnswerRejected(call.id))
                } else {
                    call.answer = Answer.ACKED
                    Reply(ownership(call, receivedAt))
                }
            }
            AUDIO_START -> {
                if (call.audio != Audio.START_SENT || call.stopRequested || !active(call) || !sco) return Reply()
                call.audio = if (ok) Audio.STARTED else Audio.DONE
                Reply(audioRejected = call.id.takeUnless { ok })
            }
            else -> Reply()
        }
    }

    /** The module has reported that there is neither a call nor SCO, and no bridge has anything left to do with one. */
    @Synchronized
    fun quiet(): Boolean = state == State.IDLE && !sco && binding == null && outgoing == null

    @Synchronized
    fun lost(): Event? = binding?.takeUnless { it.released }?.let { Event.ModuleLost(it.id) }
        ?: outgoing?.takeUnless { it.released }?.let { Event.ModuleLost(it.sid) }

    // --- Calls from the phone ------------------------------------------------------------------------------------------

    /** A channel may only seem to have stalled. The one end of a call waits for the verdict: it leaves, or the channel ends. */
    private fun mayStillLeave(effect: Effect) = effect is Effect.HangUpGsm || ready()

    private fun enqueueOutgoing(effect: Effect, offer: (Pending) -> Boolean): Boolean {
        val call = outgoing?.takeIf { it.sid == effect.callId && !it.released && mayStillLeave(effect) } ?: return false
        val expiresAt = when (effect) {
            is Effect.Dial -> if (call.dial == Dial.NEW) effect.beforeMillis else return false
            is Effect.HangUpGsm -> if (!call.endAsked) Long.MAX_VALUE else return false
            is Effect.StartAudio -> clock() + 2_000
            is Effect.StopAudio -> Long.MAX_VALUE
            else -> return false
        }
        if (!offer(Pending(effect, expiresAt))) return false
        when (effect) {
            is Effect.Dial -> call.dial = Dial.QUEUED
            is Effect.HangUpGsm -> call.endAsked = true // From here on the number may not leave any more.
            is Effect.StopAudio -> call.stopRequested = true
            else -> Unit
        }
        return true
    }

    private fun prepareOutgoing(pending: Pending): Decision {
        val effect = pending.effect
        val call = outgoing?.takeIf { it.sid == effect.callId && mayStillLeave(effect) } ?: return Decision()
        fun send(type: Type, body: ByteArray) = Decision(Command(type, call.sid, body, pending.expiresAt))
        return when (effect) {
            is Effect.Dial -> {
                if (mayLeave(call, pending.expiresAt)) send(Type.DIAL, DialWire.number(effect.number))
                else Decision(event = verdict())
            }
            // Which command it will be is decided by the writer: see [endLeaves].
            is Effect.HangUpGsm -> if (call.dial == Dial.SENT && !call.over) send(Type.DIAL_CANCEL, byteArrayOf()) else Decision()
            is Effect.StartAudio -> if (clock() < pending.expiresAt && call.answered && sco && call.audio == Audio.NEW && !call.stopRequested && !call.endAsked) {
                call.audio = Audio.START_SENT
                send(Type.AUDIO_START, byteArrayOf(CODEC_ULAW, audioFrames.toByte()))
            } else Decision()
            is Effect.StopAudio -> if (!call.over && (call.audio == Audio.START_SENT || call.audio == Audio.STARTED)) {
                call.audio = Audio.STOP_SENT
                send(Type.AUDIO_STOP, byteArrayOf())
            } else Decision()
            else -> Decision()
        }
    }

    /** After a no the number will never leave, and [verdict] says so. */
    private fun mayLeave(call: Outgoing, before: Long): Boolean {
        if (call.dial != Dial.QUEUED) return false
        val reason = when {
            !ready() -> NotDialledReason.CHANNEL_LOST
            clock() >= before -> NotDialledReason.LATE
            call.endAsked || call.released || state != State.IDLE || sco -> NotDialledReason.REFUSED
            else -> return true
        }
        drop(call, reason)
        return false
    }

    private fun drop(call: Outgoing, reason: NotDialledReason) {
        call.dial = Dial.DROPPED
        call.dropped = reason
    }

    /** The writer's last question about a number. [allowed]: by the owner and by the reports that wait to be applied. */
    @Synchronized
    fun dialLeaves(command: Command, allowed: Boolean): Boolean {
        val call = outgoing?.takeIf { it.sid == command.sid } ?: return false
        if (!mayLeave(call, command.before)) return false
        if (!allowed) {
            drop(call, NotDialledReason.REFUSED)
            return false
        }
        call.dial = Dial.SENT
        call.dialledAt = clock()
        lastDialled = call
        dialled++
        return true
    }

    /** What has become of the number, once. */
    @Synchronized
    fun verdict(): Event? {
        val call = outgoing?.takeIf { !it.verdictTold && (it.dial == Dial.SENT || it.dial == Dial.DROPPED) } ?: return null
        call.verdictTold = true
        return if (call.dial == Dial.SENT) Event.Dialled(call.sid, call.dialledAt) else Event.NotDialled(call.sid, call.dropped)
    }

    /** At the end of the channel: a number that is still here has not left. */
    @Synchronized
    fun abandonDial() { outgoing?.takeIf { it.dial == Dial.QUEUED }?.let { drop(it, NotDialledReason.CHANNEL_LOST) } }

    /** The writer's last question about the end of a call: the one command for it, or null if it is over by itself. */
    @Synchronized
    fun endLeaves(sid: Long): Command? {
        val call = outgoing?.takeIf { it.sid == sid && !it.over } ?: return null
        val token = ByteBuffer.allocate(4).putInt(call.token).array()
        return if (call.token == 0) Command(Type.DIAL_CANCEL, sid, byteArrayOf(), Long.MAX_VALUE) else Command(Type.HANGUP, sid, token, Long.MAX_VALUE)
    }

    @Synchronized
    fun dialState(frame: ModuleControlFrame, receivedAt: Long): Event? {
        val news = DialWire.state(frame.payload) ?: invalid()
        val call = lastDialled ?: invalid()
        if (frame.sessionId > call.sid) invalid()
        if (frame.sessionId < call.sid) return null // Another call has got the line since.
        val before = call.phase
        val follows = when (news.phase) {
            DialState.Phase.STARTED, DialState.Phase.REFUSED -> before == null
            DialState.Phase.OWNED -> before == DialState.Phase.STARTED
            DialState.Phase.ANSWERED -> before == DialState.Phase.STARTED || before == DialState.Phase.OWNED
            DialState.Phase.END -> endFollows(checkNotNull(news.end), call)
        }
        if (!follows || call.token != 0 && news.token != call.token) invalid()
        call.phase = news.phase
        if (call.token == 0) call.token = news.token
        letGo()
        return Event.DialProgress(call.sid, news, receivedAt).takeUnless { call.released }
    }

    private fun endFollows(end: DialEnd, call: Outgoing): Boolean = when {
        call.over -> false
        call.phase == null -> end == DialEnd.CANCELLED
        else -> when (end) {
            DialEnd.ENDED -> call.answered
            DialEnd.BUSY, DialEnd.NO_ANSWER, DialEnd.UNAVAILABLE, DialEnd.EXPIRED -> !call.answered
            // NO_SOUND as well: the module may stop by itself, and it does not tell of an answer that it finds after a stop.
            DialEnd.CANCELLED, DialEnd.UNPROVED, DialEnd.SOUND_TAKEN, DialEnd.UNCONFIRMED, DialEnd.NO_SOUND -> true
        }
    }

    /** Whether the module still has to say what has become of a call. */
    @Synchronized
    fun awaitsEnd(): Boolean = outgoing?.let { it.dial == Dial.SENT && !it.released && !it.over } == true

    private fun media(call: Outgoing): Media {
        if (call.released || !call.answered || !ready() || state == State.IDLE || state == State.WAITING || state == State.RINGING) return Media(null, null)
        val flows = call.audio == Audio.STARTED && !call.stopRequested && !call.endAsked
        return Media(call.sid.takeIf { sco }, call.sid.takeIf { sco && flows }, call.sid.takeIf { !sco && flows })
    }

    /**
     * `call` tells of a call from the phone only that there is one, and that there is another one. Before the answer WAITING may
     * be no more than `call` and `callsetup` changing one after the other; the module knows and ends the call if it is not.
     */
    private fun otherCall(call: Outgoing): Event? {
        if (call.released && state == State.IDLE) outgoing = null // Whatever has become of it, the line is free.
        if (call.released || call.dial != Dial.SENT || call.over || call.otherTold) return null
        if (state != State.RINGING && !(state == State.WAITING && call.answered)) return null
        call.otherTold = true
        return Event.CallWaiting(call.sid)
    }

    private fun replyOutgoing(sid: Long, code: Int, token: Int, ok: Boolean): Reply {
        val call = outgoing?.takeIf { it.sid == sid && it.token == token } ?: return Reply()
        if (code == AUDIO_STOP && call.audio == Audio.STOP_SENT) call.audio = Audio.DONE
        // SCO may have gone meanwhile. The module's sound has been started all the same, and there is no second start.
        if (code == AUDIO_START && call.audio == Audio.START_SENT) {
            call.audio = if (ok) Audio.STARTED else Audio.DONE
            return Reply(audioRejected = sid.takeUnless { ok })
        }
        return Reply() // The end of the call is told by `dial_state`, whatever has become of the hangup.
    }

    private fun letGo() { outgoing?.takeIf { it.released && (it.dial != Dial.SENT || it.over) }?.let { outgoing = null } }

    private fun ownership(call: Binding, provedAt: Long): Event? {
        if (call.released && provedAt >= call.lateUntil || call.answer != Answer.ACKED || !active(call)) return null
        call.answer = Answer.OWNED
        return Event.GsmAnswered(call.id)
    }

    private fun ringing(call: Binding) = state == State.RINGING && stateToken == call.token
    private fun active(call: Binding) = state == State.ACTIVE && stateToken == call.token
    private fun invalid(): Nothing = throw IOException("Invalid module control body")

    private companion object {
        const val ANSWER = 5
        const val HANGUP = 6
        const val AUDIO_START = 7
        const val AUDIO_STOP = 8
        const val CHECK = 10
        const val CODEC_ULAW: Byte = 1
        const val END_AFTER_SCO_MS = 1_000L
        val COMMAND_CODES = setOf(ANSWER, HANGUP, AUDIO_START, AUDIO_STOP, CHECK)
    }
}
