package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.bridge.ReverseCall.Effect
import com.sbkubric.robby.core.bridge.ReverseCall.Event
import com.sbkubric.robby.core.bridge.ReverseCall.Result
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.DialEnd
import com.sbkubric.robby.core.module.DialRefusal
import com.sbkubric.robby.core.module.DialState
import com.sbkubric.robby.core.module.DialState.Phase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReverseCallTest {
    private var call = ReverseCall(1_000)
    private val token = 7

    private fun on(event: Event) = call.onEvent(event)
    private fun state(phase: Phase, at: Long) = on(Event.Progress(DialState(phase, if (phase == Phase.STARTED) 0 else token), at))
    private fun end(end: DialEnd, at: Long, token: Int = this.token) = on(Event.Progress(DialState(Phase.END, token, end = end), at))
    private fun refuse(refusal: DialRefusal, at: Long) = on(Event.Progress(DialState(Phase.REFUSED, 0, refusal = refusal), at))

    // Each step begins a new call. The times are those of the contract's borders.
    private fun ringing() { call = ReverseCall(1_000); call.start(); on(Event.Chosen(1_100)) }
    private fun dialling() { ringing(); on(Event.Replied(180, true, 1_200)) }
    private fun dialled() { dialling(); on(Event.Dialled(1_300)) }
    private fun started() { dialled(); state(Phase.STARTED, 1_400) }
    private fun owned() { started(); state(Phase.OWNED, 2_000) }
    private fun answered() { owned(); state(Phase.ANSWERED, 5_000); on(Event.Replied(200, true, 5_001)) }
    private fun bridged() {
        answered()
        on(Event.GsmMedia(true)); on(Event.SipMedia(true, 5_100)); on(Event.SipStarted(true, 5_200)); on(Event.GsmStarted(true))
    }

    private fun result(outcome: ReverseOutcome, seconds: Long = 0, unconfirmed: Boolean = false) = Effect.Finished(Result(outcome, seconds, unconfirmed))
    private fun over(outcome: ReverseOutcome, seconds: Long = 0, unconfirmed: Boolean = false) = listOf(result(outcome, seconds, unconfirmed), Effect.Free)

    @Test
    fun `a call goes from the offer to the sound and to the end`() {
        assertEquals(listOf<Effect>(Effect.WakeAt(3_000)), call.start())
        assertEquals(listOf<Effect>(Effect.Reply(180)), on(Event.Chosen(1_100)))
        assertEquals(listOf(Effect.Dial(2_200), Effect.WakeAt(2_200)), on(Event.Replied(180, true, 1_200)))
        assertEquals(listOf<Effect>(Effect.WakeAt(23_300)), on(Event.Dialled(1_300)))
        assertEquals(emptyList(), state(Phase.STARTED, 1_400))
        assertEquals(listOf<Effect>(Effect.WakeAt(61_400)), state(Phase.OWNED, 2_000))
        assertEquals(listOf(Effect.Reply(200), Effect.WakeAt(10_000)), state(Phase.ANSWERED, 5_000))
        assertEquals(emptyList(), on(Event.Replied(200, true, 5_001)))
        assertEquals(emptyList(), on(Event.GsmMedia(true)))
        assertEquals(listOf<Effect>(Effect.StartAudio(sip = true)), on(Event.SipMedia(true, 5_100)))
        on(Event.SipStarted(true, 5_200))
        assertFalse(call.flows)
        on(Event.GsmStarted(true))
        assertTrue(call.flows)
        assertEquals(emptyList(), on(Event.Wake(10_000)), "The sound has come in time")
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip) + over(ReverseOutcome.ENDED, 42), end(DialEnd.ENDED, 47_999))
        assertFalse(call.flows)
        assertEquals(emptyList(), on(Event.SipEnded(SipEnd.LOCAL_END, 48_000)))
    }

    @Test
    fun `an answer may come right after the start`() {
        started()
        assertEquals(listOf(Effect.Reply(200), Effect.WakeAt(6_500)), state(Phase.ANSWERED, 1_500))
    }

    @Test
    fun `every refusal and end of the module has its own answer to the caller`() {
        val refusals = mapOf(
            DialRefusal.BUSY to ReverseOutcome.BUSY, DialRefusal.UPDATING to ReverseOutcome.UPDATING, DialRefusal.NUMBER to ReverseOutcome.BAD_NUMBER,
            DialRefusal.NOT_IDLE to ReverseOutcome.NOT_QUIET, DialRefusal.NOT_ACCEPTED to ReverseOutcome.UNAVAILABLE,
        )
        for ((refusal, outcome) in refusals) {
            dialled()
            assertEquals(listOf(Effect.Reply(outcome.sip)) + over(outcome), refuse(refusal, 1_500), "$refusal")
        }
        assertEquals(listOf(486, 480, 403, 480, 480), refusals.values.map { it.sip })
        val ends = mapOf(
            DialEnd.ENDED to ReverseOutcome.UNAVAILABLE, DialEnd.CANCELLED to ReverseOutcome.LOST, DialEnd.BUSY to ReverseOutcome.PARTY_BUSY,
            DialEnd.NO_ANSWER to ReverseOutcome.NO_ANSWER, DialEnd.UNAVAILABLE to ReverseOutcome.UNAVAILABLE, DialEnd.EXPIRED to ReverseOutcome.EXPIRED,
            DialEnd.UNPROVED to ReverseOutcome.UNPROVED, DialEnd.SOUND_TAKEN to ReverseOutcome.SOUND_TAKEN, DialEnd.NO_SOUND to ReverseOutcome.NO_SOUND,
        )
        for ((code, outcome) in ends) {
            started()
            assertEquals(listOf(Effect.Reply(outcome.sip)) + over(outcome), end(code, 3_000, token = 0), "$code")
        }
        assertEquals(486, ReverseOutcome.PARTY_BUSY.sip)
        owned()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.LOST, unconfirmed = true), end(DialEnd.UNCONFIRMED, 61_000))
        assertEquals("Управление вызовом потеряно. Отбой GSM не подтверждён.", Result(ReverseOutcome.LOST, 0, unconfirmed = true).text)
    }

    @Test
    fun `after the answer SIP is closed and not refused`() {
        val ends = mapOf(
            DialEnd.UNPROVED to result(ReverseOutcome.UNPROVED, 1), DialEnd.SOUND_TAKEN to result(ReverseOutcome.SOUND_TAKEN, 1),
            DialEnd.NO_SOUND to result(ReverseOutcome.NO_SOUND, 1), DialEnd.UNCONFIRMED to result(ReverseOutcome.LOST, 1, unconfirmed = true),
            DialEnd.UNAVAILABLE to result(ReverseOutcome.ENDED, 1),
        )
        for ((code, result) in ends) {
            answered()
            assertEquals(listOf(Effect.CloseSip, result, Effect.Free), end(code, 6_999), "$code")
        }
    }

    @Test
    fun `CANCEL before the number is dialled ends everything at once`() {
        call.start()
        assertEquals(over(ReverseOutcome.CANCELLED), on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 1_050)))
        ringing()
        assertEquals(over(ReverseOutcome.CANCELLED), on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 1_150)))
        assertEquals(emptyList(), on(Event.Replied(180, true, 1_160)), "Nothing is dialled for a closed call")
    }

    @Test
    fun `CANCEL while the number waits for the writer lasts until the writer has decided`() {
        dialling()
        assertEquals(listOf(Effect.EndGsm, Effect.WakeAt(34_250)), on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 1_250)))
        assertEquals(over(ReverseOutcome.CANCELLED), on(Event.NotDialled(ReverseOutcome.LOST, 1_260)))
        dialling()
        on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 1_250))
        assertEquals(emptyList(), on(Event.Dialled(1_249)))
        assertEquals(over(ReverseOutcome.CANCELLED), end(DialEnd.CANCELLED, 1_400, token = 0))
    }

    @Test
    fun `after CANCEL nothing of the module revives the call`() {
        owned()
        assertEquals(listOf(Effect.EndGsm, Effect.WakeAt(36_000)), on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 3_000)))
        assertEquals(emptyList(), state(Phase.ANSWERED, 3_001))
        for (event in listOf(Event.GsmMedia(true), Event.SipMedia(true, 3_002), Event.Revoked(3_003), Event.Wake(61_400), Event.Replied(200, true, 3_004))) {
            assertEquals(emptyList(), on(event), "$event")
        }
        assertEquals(over(ReverseOutcome.CANCELLED), end(DialEnd.CANCELLED, 3_500))
    }

    @Test
    fun `a stop that the module does not confirm says so`() {
        val answers = mapOf(
            DialEnd.ENDED to false, DialEnd.CANCELLED to false, DialEnd.UNAVAILABLE to false, DialEnd.EXPIRED to false, DialEnd.NO_SOUND to false,
            DialEnd.UNPROVED to true, DialEnd.SOUND_TAKEN to true, DialEnd.UNCONFIRMED to true,
        )
        for ((code, unconfirmed) in answers) {
            bridged()
            assertEquals(listOf(Effect.StopAudio, Effect.EndGsm, Effect.WakeAt(40_000)), on(Event.SipEnded(SipEnd.REMOTE_BYE, 7_000)))
            assertEquals(over(ReverseOutcome.ENDED, 2, unconfirmed), end(code, 9_000), "$code")
        }
        bridged()
        on(Event.SipEnded(SipEnd.REMOTE_BYE, 7_000))
        assertEquals(over(ReverseOutcome.ENDED, 2, unconfirmed = true), on(Event.Wake(40_000)))
        started()
        on(Event.Revoked(1_500))
        assertEquals(over(ReverseOutcome.REVOKED), refuse(DialRefusal.BUSY, 1_600), "Never dialled")
    }

    @Test
    fun `each phase has its deadline and its reason`() {
        call.start()
        assertEquals(listOf(Effect.Reply(404)) + over(ReverseOutcome.NO_SCENARIO), on(Event.Wake(3_000)))
        ringing()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.SIP_FAILED), on(Event.Wake(3_000)))
        dialling()
        assertEquals(listOf(Effect.Reply(480), Effect.EndGsm, Effect.WakeAt(35_200)), on(Event.Wake(2_200)))
        for (step in listOf(::dialled, ::started)) {
            step()
            assertEquals(emptyList(), on(Event.Wake(2_200)), "A deadline that is no longer the one")
            assertEquals(listOf(Effect.Reply(480), Effect.EndGsm, Effect.WakeAt(56_300)), on(Event.Wake(23_300)))
            assertEquals(over(ReverseOutcome.NOT_CONFIRMED, unconfirmed = true), on(Event.Wake(56_300)))
            step()
            on(Event.Wake(23_300))
            assertEquals(over(ReverseOutcome.NOT_CONFIRMED), end(DialEnd.CANCELLED, 30_000, token = 0))
            step()
            on(Event.Wake(23_300))
            assertEquals(over(ReverseOutcome.NOT_CONFIRMED, unconfirmed = true), end(DialEnd.UNPROVED, 30_000, token = 0))
        }
        owned()
        assertEquals(emptyList(), on(Event.Wake(23_300)))
        assertEquals(listOf(Effect.Reply(480), Effect.EndGsm, Effect.WakeAt(94_400)), on(Event.Wake(61_400)))
        assertEquals(over(ReverseOutcome.EXPIRED), end(DialEnd.EXPIRED, 62_000))
        answered()
        assertEquals(listOf(Effect.CloseSip, Effect.EndGsm, Effect.WakeAt(43_000)), on(Event.Wake(10_000)))
        assertEquals(over(ReverseOutcome.NO_SOUND, 5), end(DialEnd.NO_SOUND, 11_000))
    }

    @Test
    fun `what comes a millisecond before a deadline counts and what comes at it does not`() {
        owned()
        assertEquals(Effect.Reply(200), state(Phase.ANSWERED, 61_399).first())
        owned()
        assertEquals(listOf(Effect.Reply(480), Effect.EndGsm, Effect.WakeAt(94_400)), state(Phase.ANSWERED, 61_400))
        started()
        assertEquals(listOf<Effect>(Effect.WakeAt(61_400)), state(Phase.OWNED, 23_299))
        started()
        assertEquals(Effect.Reply(480), state(Phase.OWNED, 23_300).first())
        ringing()
        assertEquals(Effect.Dial(3_999), on(Event.Replied(180, true, 2_999)).first())
        ringing()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.SIP_FAILED), on(Event.Replied(180, true, 3_000)))
        call = ReverseCall(1_000).apply { start() }
        assertEquals(listOf(Effect.Reply(404)) + over(ReverseOutcome.NO_SCENARIO), on(Event.Chosen(3_000)))
        started()
        assertEquals(listOf(Effect.Reply(480), Effect.EndGsm, Effect.WakeAt(56_300)) + over(ReverseOutcome.NOT_CONFIRMED), end(DialEnd.BUSY, 23_300))
    }

    @Test
    fun `an answer that could not be sent is no call`() {
        ringing()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.SIP_FAILED), on(Event.Replied(180, false, 1_200)))
        owned()
        state(Phase.ANSWERED, 5_000)
        assertEquals(listOf(Effect.CloseSip, Effect.EndGsm, Effect.WakeAt(38_100)), on(Event.Replied(200, false, 5_100)))
        assertEquals(over(ReverseOutcome.SIP_FAILED), end(DialEnd.ENDED, 5_500))
    }

    @Test
    fun `a number that was not dialled frees the line, and a SIP call that is gone tells why itself`() {
        dialling()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.NOT_QUIET), on(Event.NotDialled(ReverseOutcome.NOT_QUIET, 1_300)))
        dialling()
        assertEquals(emptyList(), on(Event.NotDialled(null, 1_300)))
        assertEquals(over(ReverseOutcome.CANCELLED), on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 1_290)))
        dialling()
        on(Event.NotDialled(null, 1_300))
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.SIP_FAILED), on(Event.Wake(2_200)))
    }

    @Test
    fun `SCO that goes and comes back only pauses the sound`() {
        bridged()
        on(Event.GsmMedia(false))
        assertEquals(emptyList(), on(Event.GsmStarted(false)))
        assertFalse(call.flows)
        assertEquals(emptyList(), on(Event.GsmMedia(true)), "The module's sound has been started once and for all")
        on(Event.GsmStarted(true))
        assertTrue(call.flows)
        on(Event.GsmStarted(false))
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip) + over(ReverseOutcome.SOUND_TAKEN, 3), end(DialEnd.SOUND_TAKEN, 8_000))
    }

    @Test
    fun `SCO that goes before the module has started its sound is waited for`() {
        answered()
        on(Event.GsmMedia(true)); on(Event.SipMedia(true, 5_100)); on(Event.SipStarted(true, 5_150))
        assertEquals(emptyList(), on(Event.GsmMedia(false)))
        assertEquals(listOf<Effect>(Effect.StartAudio(sip = false)), on(Event.GsmMedia(true)))
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip, Effect.EndGsm, Effect.WakeAt(43_000)), on(Event.Wake(10_000)))
    }

    @Test
    fun `sound that SIP cannot give ends the call`() {
        answered()
        on(Event.GsmMedia(true)); on(Event.SipMedia(true, 5_100))
        on(Event.SipStarted(false, 5_200))
        on(Event.SipEnded(SipEnd.LOCAL_END, 5_300))
        assertEquals(over(ReverseOutcome.NO_SOUND), end(DialEnd.ENDED, 6_000))
        answered()
        assertEquals(emptyList(), on(Event.SipMedia(false, 5_200)), "Not yet")
        bridged()
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip, Effect.EndGsm, Effect.WakeAt(41_000)), on(Event.SipMedia(false, 8_000)))
        on(Event.SipEnded(SipEnd.LOCAL_END, 8_100))
        assertEquals(over(ReverseOutcome.LOST, 3), end(DialEnd.ENDED, 8_500))
    }

    @Test
    fun `sound that stops because the SIP call is over is told by the reason of that end`() {
        val reasons = mapOf(
            SipEnd.REMOTE_BYE to ReverseOutcome.ENDED, SipEnd.TRANSPORT_LOST to ReverseOutcome.LOST, SipEnd.LOCAL_END to ReverseOutcome.LOST,
        )
        val stops = listOf<(Long) -> Event>({ Event.SipMedia(false, it) }, { Event.SipStarted(false, it) })
        for ((reason, outcome) in reasons) for (stop in stops) {
            bridged()
            on(stop(8_000))
            assertEquals(emptyList(), on(Event.SipEnded(reason, 9_500)))
            assertEquals(over(outcome, 3), end(DialEnd.ENDED, 9_900), "$reason: the length is that up to the first sign")

            bridged()
            on(stop(8_000))
            assertEquals(emptyList(), end(DialEnd.CANCELLED, 8_100), "The reason is still to come")
            assertEquals(emptyList(), end(DialEnd.UNCONFIRMED, 8_200))
            assertEquals(over(outcome, 3), on(Event.SipEnded(reason, 8_300)), "$reason")

            bridged()
            on(stop(8_000))
            on(Event.ModuleLost(8_100))
            assertEquals(listOf<Effect>(result(outcome, 3, unconfirmed = true)), on(Event.SipEnded(reason, 8_300)))
            assertEquals(listOf<Effect>(Effect.Free), on(Event.Wake(41_000)))
        }
        bridged()
        on(Event.SipMedia(false, 8_000))
        end(DialEnd.ENDED, 8_100)
        assertEquals(over(ReverseOutcome.LOST, 3), on(Event.Wake(41_000)), "SIP has never said why, but the module has confirmed the end")
    }

    @Test
    fun `a SIP call that is gone before 180 waits for its reason and for nothing else`() {
        val reasons = mapOf(
            SipEnd.CANCEL_BEFORE_200 to ReverseOutcome.CANCELLED, SipEnd.TRANSPORT_LOST to ReverseOutcome.LOST, SipEnd.LOCAL_END to ReverseOutcome.SIP_FAILED,
        )
        for ((reason, outcome) in reasons) {
            ringing()
            assertEquals(emptyList(), on(Event.SipGone(1_150)))
            assertEquals(over(outcome), on(Event.SipEnded(reason, 1_140)), "$reason")
        }
        ringing()
        on(Event.SipGone(1_150))
        assertEquals(emptyList(), on(Event.Revoked(1_160)))
        assertEquals(over(ReverseOutcome.CANCELLED), on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 1_140)), "The caller was the first")
        ringing()
        on(Event.SipGone(1_150))
        on(Event.Revoked(1_160))
        assertEquals(over(ReverseOutcome.REVOKED), on(Event.SipEnded(SipEnd.LOCAL_END, 1_170)))
        ringing()
        on(Event.SipGone(1_150))
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.SIP_FAILED), on(Event.Wake(3_000)))
    }

    @Test
    fun `a second GSM call ends SIP and is not touched`() {
        bridged()
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip, Effect.WakeAt(41_000)), on(Event.OtherCall(8_000)))
        assertEquals(over(ReverseOutcome.UNPROVED, 3), end(DialEnd.UNPROVED, 8_100))
        bridged()
        on(Event.OtherCall(8_000))
        assertEquals(over(ReverseOutcome.LOST, 3), end(DialEnd.ENDED, 8_100), "Only the module can say that it has left the call alone")
        bridged()
        on(Event.OtherCall(8_000))
        assertEquals(over(ReverseOutcome.LOST, 3, unconfirmed = true), on(Event.Wake(41_000)))
    }

    @Test
    fun `a SIP call that is gone before its answer leaves only the GSM call to end`() {
        val reasons = mapOf(
            SipEnd.CANCEL_BEFORE_200 to ReverseOutcome.CANCELLED, SipEnd.TRANSPORT_LOST to ReverseOutcome.LOST, SipEnd.LOCAL_END to ReverseOutcome.SIP_FAILED,
        )
        for ((reason, outcome) in reasons) {
            owned()
            state(Phase.ANSWERED, 5_000)
            assertEquals(listOf(Effect.EndGsm, Effect.WakeAt(38_900)), on(Event.SipGone(5_900)))
            assertEquals(emptyList(), on(Event.SipEnded(reason, 5_001)))
            assertEquals(emptyList(), on(Event.SipEnded(SipEnd.REMOTE_BYE, 9_000)), "The first reason stays")
            assertEquals(over(outcome), end(DialEnd.CANCELLED, 9_500), "$reason")
        }
    }

    @Test
    fun `a lost module is told at once but keeps the line, for its call may go on`() {
        bridged()
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip, result(ReverseOutcome.LOST, 3, unconfirmed = true), Effect.WakeAt(41_000)), on(Event.ModuleLost(8_000)))
        assertEquals(emptyList(), on(Event.ModuleLost(8_001)))
        assertEquals(listOf<Effect>(Effect.Free), on(Event.Wake(41_000)))
        owned()
        on(Event.SipEnded(SipEnd.CANCEL_BEFORE_200, 3_000))
        assertEquals(listOf<Effect>(result(ReverseOutcome.CANCELLED, unconfirmed = true)), on(Event.ModuleLost(4_000)))
        assertEquals(listOf<Effect>(Effect.Free), on(Event.Wake(36_000)))
        ringing()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.NOT_CONNECTED), on(Event.ModuleLost(1_150)))
    }

    @Test
    fun `a withdrawn permission stops every phase`() {
        ringing()
        assertEquals(listOf(Effect.Reply(480)) + over(ReverseOutcome.REVOKED), on(Event.Revoked(1_150)))
        started()
        assertEquals(listOf(Effect.Reply(480), Effect.EndGsm, Effect.WakeAt(34_500)), on(Event.Revoked(1_500)))
        bridged()
        assertEquals(listOf(Effect.StopAudio, Effect.CloseSip, Effect.EndGsm, Effect.WakeAt(41_000)), on(Event.Revoked(8_000)))
        assertEquals(RunStatus.CANCELLED, ReverseOutcome.REVOKED.status)
    }

    @Test
    fun `a lost SIP transport is a loss of control`() {
        bridged()
        on(Event.SipEnded(SipEnd.TRANSPORT_LOST, 8_000))
        assertEquals(over(ReverseOutcome.LOST, 3), end(DialEnd.ENDED, 8_500))
    }
}
