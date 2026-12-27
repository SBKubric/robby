package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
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
    private var unconfirmed: Binding? = null // A hangup under way. Its ack may come after the end of the call.

    data class Pending(val effect: Effect, val expiresAt: Long)
    data class Command(val type: Type, val sid: Long, val body: ByteArray, val before: Long)
    /** [wait]: neither yes nor no yet, so ask again. */
    data class Decision(val command: Command? = null, val event: Event? = null, val wait: Boolean = false)
    data class Reply(val event: Event? = null, val audioRejected: Long? = null)
    data class Media(val scoId: Long?, val audioId: Long?)

    @Synchronized
    fun bind(id: Long, phoneIdle: Long): Boolean {
        if (!ready() || id <= 0) return false
        val current = binding
        if (current != null) return current.id == id && !current.released && current.ringReceivedAt > phoneIdle
        if (id <= lastBoundId || eligibleToken == 0 || eligibleAt <= phoneIdle ||
            state != State.RINGING || stateToken != eligibleToken) return false
        binding = Binding(id, eligibleToken, eligibleAt)
        lastBoundId = id
        eligibleToken = 0
        return true
    }

    @Synchronized
    fun release(id: Long) {
        binding?.takeIf { it.id == id && !it.released }?.let {
            it.released = true
            if (it.answer == Answer.SENT || it.answer == Answer.ACKED || it.answer == Answer.OWNED) limitLateHangup(it)
            it.stopRequested = true
        }
    }

    @Synchronized
    fun enqueue(effect: Effect, offer: (Pending) -> Boolean): Boolean {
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
            if (fresh && state == State.IDLE) {
                eligibleToken = token
                eligibleAt = receivedAt
            }
        }
        heard(frame)
        state = next
        stateToken = token
        sco = body[5] == 1.toByte()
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
    fun quiet(): Boolean = state == State.IDLE && !sco && binding == null

    @Synchronized
    fun lost(): Event? = binding?.takeUnless { it.released }?.let { Event.ModuleLost(it.id) }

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
