package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.Outcome
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.CallBridge.StartRejection
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CallBridgeTest {
    private val dialog = SipDialog("anna", "a1")

    @Test
    fun `start invites all selected recipients with a deadline from the first ring`() {
        val bridge = CallBridge()

        assertEquals(
            listOf(Effect.Invite(1, "anna"), Effect.Invite(1, "boris"), Effect.WakeAt(1, 25_100)),
            bridge.start(callId = 1, sinceMillis = 100, nowMillis = 1_000, recipients = setOf("boris", "anna")),
        )
    }

    @Test
    fun `a busy start does not replace the first attempt or permit retries`() {
        val bridge = CallBridge()
        bridge.start(1, 0, 0, setOf("anna"))

        assertEquals(listOf(Effect.StartRejected(2, StartRejection.BUSY)), bridge.start(2, 1, 1, setOf("boris")))
        for (id in listOf(2L, 1L)) {
            assertEquals(listOf(Effect.StartRejected(id, StartRejection.STALE_ID)), bridge.start(id, 1, 2, setOf("boris")))
        }
    }

    @Test
    fun `at the deadline the SIP answer loses regardless of its order with the timer`() {
        val answer = Event.SipConfirmed(1, SipDialog("anna", "a1"))
        val timer = Event.Wake(1)
        val expected = listOf(
            Effect.CancelInvite(1, "anna"), Effect.Finished(1, Outcome.RING_TIMEOUT), Effect.CloseSip(1, answer.dialog),
        )
        for (order in listOf(listOf(answer, timer), listOf(timer, answer))) {
            val bridge = CallBridge(ringTimeoutMillis = 100)
            bridge.start(1, 50, 70, setOf("anna"))
            assertEquals(emptyList(), bridge.onEvent(timer, 149))
            assertEquals(expected, order.flatMap { bridge.onEvent(it, 150) })
            assertEquals(
                listOf(Effect.Invite(2, "boris"), Effect.WakeAt(2, 251)),
                bridge.start(2, 151, 151, setOf("boris")),
            )
            assertEquals(emptyList(), bridge.onEvent(timer, 252))
            assertEquals(listOf(Effect.CloseSip(1, answer.dialog)), bridge.onEvent(answer, 252))
        }
        val bridge = CallBridge(ringTimeoutMillis = 100)
        bridge.start(1, 50, 70, setOf("anna"))
        assertEquals(expected, bridge.race(150, answer, timer))
    }

    @Test
    fun `only the first confirmed SIP dialog wins the race`() {
        val anna = SipDialog("anna", "a1")
        val boris = SipDialog("boris", "b1")
        for ((winner, loser) in listOf(anna to boris, boris to anna)) {
            val bridge = CallBridge()
            bridge.start(1, 0, 0, setOf("anna", "boris"))
            assertEquals(emptyList(), bridge.onEvent(Event.SipProvisional(1, loser.recipient), 100))
            assertEquals(
                listOf(Effect.CancelInvite(1, loser.recipient), Effect.CheckIncoming(1), Effect.WakeAt(1, 5_200)),
                bridge.onEvent(Event.SipConfirmed(1, winner), 200),
            )
            assertEquals(emptyList(), bridge.onEvent(Event.SipConfirmed(1, winner), 201))
            assertEquals(listOf(Effect.CloseSip(1, loser)), bridge.onEvent(Event.SipConfirmed(1, loser), 202))
            val fork = winner.copy(id = "fork")
            assertEquals(listOf(Effect.CloseSip(1, fork)), bridge.onEvent(Event.SipConfirmed(1, fork), 203))
        }
    }

    @Test
    fun `ATA requires a new HFP check for the winning attempt and is emitted once`() {
        val bridge = CallBridge()
        bridge.start(1, 0, 0, setOf("anna"))
        assertEquals(emptyList(), bridge.onEvent(Event.IncomingConfirmed(1), 1))
        bridge.onEvent(Event.SipConfirmed(1, dialog), 2)
        assertEquals(emptyList(), bridge.onEvent(Event.IncomingConfirmed(2), 3))
        assertEquals(listOf(Effect.AnswerGsm(1, 5_002)), bridge.onEvent(Event.IncomingConfirmed(1), 4))
        assertEquals(emptyList(), bridge.onEvent(Event.IncomingConfirmed(1), 5))
    }

    @Test
    fun `audio starts exactly once after both SCO readiness and proof of ATA`() {
        val ready = Event.AudioReady(1, true)
        val answered = Event.GsmAnswered(1)
        for (earlySco in listOf(true, false)) {
            val bridge = CallBridge()
            bridge.start(1, 0, 0, setOf("anna"))
            assertEquals(emptyList(), bridge.onEvent(answered, 1))
            assertEquals(emptyList(), bridge.onEvent(ready, 2))
            if (!earlySco) bridge.onEvent(Event.AudioReady(1, false), 3)
            bridge.onEvent(Event.SipConfirmed(1, dialog), 4)
            bridge.onEvent(Event.IncomingConfirmed(1), 5)
            val connected = listOf(Effect.StartAudio(1, dialog))
            assertEquals(if (earlySco) connected else emptyList(), bridge.onEvent(answered, 6))
            assertEquals(if (earlySco) emptyList() else connected, bridge.onEvent(ready, 7))
            assertEquals(emptyList(), bridge.onEvent(answered, 8))
            assertEquals(emptyList(), bridge.onEvent(Event.Wake(1), 30_000))
        }
    }

    @Test
    fun `losing a safe incoming GSM target before ATA disarms the attempt`() {
        val reasons = listOf(
            Event.GsmEnded(1) to Outcome.GSM_ENDED,
            Event.GsmTakenLocally(1) to Outcome.GSM_TAKEN_LOCALLY,
            Event.CallWaiting(1) to Outcome.CALL_WAITING,
            Event.ModuleLost(1) to Outcome.MODULE_LOST,
        )
        for ((event, outcome) in reasons) {
            val bridge = CallBridge()
            bridge.start(1, 0, 0, setOf("anna"))
            bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
            assertEquals(listOf(Effect.CloseSip(1, dialog), Effect.Finished(1, outcome)), bridge.onEvent(event, 2))
            assertEquals(emptyList(), bridge.onEvent(Event.IncomingConfirmed(1), 3))
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 4))
        }
    }

    @Test
    fun `only the winning hangup can release bridge owned GSM`() {
        val bridge = CallBridge()
        bridge.start(1, 0, 0, setOf("anna", "boris"))
        bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
        bridge.onEvent(Event.IncomingConfirmed(1), 2)
        bridge.onEvent(Event.AudioReady(1, true), 3)
        bridge.onEvent(Event.GsmAnswered(1), 4)

        assertEquals(emptyList(), bridge.onEvent(Event.CallWaiting(1), 5))
        assertEquals(emptyList(), bridge.onEvent(Event.SipEnded(1, SipDialog("boris", "b1")), 6))
        assertEquals(emptyList(), bridge.onEvent(Event.SipEnded(1, dialog.copy(id = "fork")), 7))
        val hangup = Event.SipEnded(1, dialog)
        assertEquals(
            listOf(Effect.StopAudio(1), Effect.HangUpGsm(1), Effect.Finished(1, Outcome.SIP_ENDED)),
            bridge.onEvent(hangup, 8),
        )
        assertEquals(emptyList(), bridge.onEvent(hangup, 9))
    }

    /** An attempt whose ATA may have been sent and has not been answered. */
    private fun answering() = CallBridge(setupTimeoutMillis = 100).apply {
        start(1, 0, 0, setOf("anna"))
        onEvent(Event.SipConfirmed(1, dialog), 1)
        assertEquals(listOf(Effect.AnswerGsm(1, 101)), onEvent(Event.IncomingConfirmed(1), 2))
    }

    @Test
    fun `cancellation during ATA drains until the setup deadline and a proof after it still puts GSM down once`() {
        val finished = Effect.Finished(1, Outcome.CANCELLED)
        val hangUp = Effect.HangUpGsm(1)
        val lateHangUp = Effect.HangUpGsm(1, late = true)
        val answered = Event.GsmAnswered(1)
        // In time; the first event after the deadline; after the end of the attempt.
        for ((at, expected) in listOf(100L to listOf(hangUp, finished), 101L to listOf(finished, lateHangUp), 4_000L to listOf(lateHangUp))) {
            val bridge = answering()
            assertEquals(listOf(Effect.CloseSip(1, dialog)), bridge.onEvent(Event.Cancel(1), 3))
            assertEquals(emptyList(), bridge.onEvent(Event.Cancel(1), 4))
            assertEquals(emptyList(), bridge.onEvent(Event.AudioReady(1, true), 5))
            assertEquals(listOf(Effect.StartRejected(2, StartRejection.BUSY)), bridge.start(2, 6, 6, setOf("boris")))
            if (at > 101) assertEquals(listOf(finished), bridge.onEvent(Event.Wake(1), 101))
            assertEquals(expected, bridge.onEvent(answered, at))
            assertEquals(emptyList(), bridge.onEvent(answered, at + 1), "Once")
            assertEquals(emptyList(), bridge.onEvent(Event.AudioReady(1, true), at + 2))
            assertEquals(
                listOf(Effect.Invite(3, "boris"), Effect.WakeAt(3, at + 25_003)), bridge.start(3, at + 3, at + 3, setOf("boris")),
            )
            assertEquals(emptyList(), bridge.onEvent(answered, at + 4))
        }
    }

    @Test
    fun `an answer proved after the setup deadline or after the winner's hangup is only put down`() {
        for (hungUp in listOf(false, true)) {
            val bridge = answering()
            val closed = Effect.CloseSip(1, dialog)
            if (hungUp) assertEquals(emptyList(), bridge.onEvent(Event.SipEnded(1, dialog), 3))
            val end = Effect.Finished(1, if (hungUp) Outcome.SIP_ENDED else Outcome.SETUP_TIMEOUT)
            assertEquals(if (hungUp) listOf(end) else listOf(closed, end), bridge.onEvent(Event.Wake(1), 101))
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(2), 102))
            assertEquals(listOf(closed), bridge.onEvent(Event.SipConfirmed(1, dialog), 103), "SIP does not come back")
            assertEquals(listOf(Effect.HangUpGsm(1, late = true)), bridge.onEvent(Event.GsmAnswered(1), 104))
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 105))
        }
    }

    @Test
    fun `the right to put a late answer down ends with the call, its target or the module`() {
        val ends = listOf(
            Event.GsmEnded(1), Event.GsmTakenLocally(1), Event.CallWaiting(1), Event.ModuleLost(1), Event.GsmAnswerRejected(1),
        )
        for (event in ends) {
            // Before the end of the attempt and after it.
            for (late in listOf(false, true)) {
                val bridge = answering()
                if (late) bridge.onEvent(Event.Wake(1), 101)
                bridge.onEvent(event, if (late) 102 else 50)
                assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 103), "$event, late $late")
            }
        }
    }

    @Test
    fun `an attempt that never got to ATA leaves GSM alone whatever comes later`() {
        for (checking in listOf(false, true)) for (end in listOf(Event.Wake(1), Event.Cancel(1))) {
            val bridge = CallBridge(ringTimeoutMillis = 200, setupTimeoutMillis = 100)
            bridge.start(1, 0, 0, setOf("anna"))
            if (checking) bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
            assertTrue(bridge.onEvent(end, 200).last() is Effect.Finished)
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 201), "checking $checking, $end")
        }
    }

    @Test
    fun `only an accepted new attempt takes the place of the right`() {
        for (accepted in listOf(false, true)) {
            val bridge = answering()
            bridge.onEvent(Event.Wake(1), 101)
            bridge.start(2, 102, 102, if (accepted) setOf("boris") else emptySet())
            assertEquals(if (accepted) emptyList() else listOf(Effect.HangUpGsm(1, late = true)), bridge.onEvent(Event.GsmAnswered(1), 103))
        }
    }

    @Test
    fun `all final SIP failures leave the unanswered GSM call alone`() {
        val bridge = CallBridge()
        bridge.start(1, 0, 0, setOf("anna", "boris"))

        assertEquals(emptyList(), bridge.onEvent(Event.InviteFailed(1, "anna"), 1))
        assertEquals(emptyList(), bridge.onEvent(Event.InviteFailed(1, "anna"), 2))
        assertEquals(emptyList(), bridge.onEvent(Event.InviteFailed(1, "other"), 3))
        assertEquals(listOf(Effect.CloseSip(1, dialog)), bridge.onEvent(Event.SipConfirmed(1, dialog), 4))
        assertEquals(listOf(Effect.Finished(1, Outcome.NO_ACCEPTED_INVITE)), bridge.onEvent(Event.InviteFailed(1, "boris"), 5))
        assertEquals(emptyList(), bridge.onEvent(Event.Wake(1), 25_000))
    }

    @Test
    fun `invalid and expired starts fail closed without inviting anyone`() {
        val bridge = CallBridge(ringTimeoutMillis = 100)
        val recipients = setOf("anna")
        assertEquals(listOf(Effect.StartRejected(0, StartRejection.STALE_ID)), bridge.start(0, 0, 0, recipients))
        assertEquals(listOf(Effect.StartRejected(1, StartRejection.NO_RECIPIENTS)), bridge.start(1, 0, 0, emptySet()))
        assertEquals(listOf(Effect.StartRejected(2, StartRejection.INVALID_TIME)), bridge.start(2, 1, 0, recipients))
        assertEquals(listOf(Effect.StartRejected(3, StartRejection.EXPIRED)), bridge.start(3, 5, 105, recipients))
        assertEquals(listOf(Effect.StartRejected(3, StartRejection.STALE_ID)), bridge.start(3, 106, 106, recipients))
        assertEquals(
            listOf(Effect.Invite(4, "anna"), Effect.WakeAt(4, Long.MAX_VALUE)),
            bridge.start(4, Long.MAX_VALUE - 10, Long.MAX_VALUE - 10, recipients),
        )
    }

    @Test
    fun `sound taken to the phone ends our own bridge at once and leaves GSM alone`() {
        for (audioReady in listOf(true, false)) for (now in listOf(5L, 200_000L)) {
            val bridge = CallBridge()
            bridge.start(1, 0, 0, setOf("anna"))
            bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
            bridge.onEvent(Event.IncomingConfirmed(1), 2)
            bridge.onEvent(Event.AudioReady(1, audioReady), 3)
            bridge.onEvent(Event.GsmAnswered(1), 4)
            val expected = listOfNotNull(Effect.StopAudio(1).takeIf { audioReady }, Effect.CloseSip(1, dialog), Effect.Finished(1, Outcome.SOUND_TAKEN))
            assertEquals(expected, bridge.onEvent(Event.SoundTaken(1), now))
            for (event in listOf(Event.AudioReady(1, false), Event.AudioReady(1, true), Event.SipEnded(1, dialog), Event.GsmAnswered(1), Event.Cancel(1))) {
                assertEquals(emptyList(), bridge.onEvent(event, now + 200))
            }
        }
    }

    @Test
    fun `sound of a call that is not ours yet decides nothing`() {
        val bridge = CallBridge()
        bridge.start(1, 0, 0, setOf("anna"))
        assertEquals(emptyList(), bridge.onEvent(Event.SoundTaken(1), 1))
        bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
        bridge.onEvent(Event.IncomingConfirmed(1), 2)
        assertEquals(emptyList(), bridge.onEvent(Event.SoundTaken(1), 3))
        bridge.onEvent(Event.AudioReady(1, true), 4)
        assertEquals(listOf<Effect>(Effect.StartAudio(1, dialog)), bridge.onEvent(Event.GsmAnswered(1), 5))
    }

    @Test
    fun `setup timeout can release GSM only while ownership is still proved`() {
        val cases = listOf(
            Triple(Event.Wake(1), Outcome.SETUP_TIMEOUT, true),
            Triple(Event.GsmEnded(1), Outcome.GSM_ENDED, false),
            Triple(Event.GsmTakenLocally(1), Outcome.GSM_TAKEN_LOCALLY, false),
            Triple(Event.ModuleLost(1), Outcome.MODULE_LOST, false),
        )
        for ((event, outcome, canHangUp) in cases) {
            val bridge = CallBridge(setupTimeoutMillis = 100)
            bridge.start(1, 0, 0, setOf("anna"))
            bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
            bridge.onEvent(Event.IncomingConfirmed(1), 2)
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 3))
            val expected = buildList {
                add(Effect.CloseSip(1, dialog))
                if (canHangUp) add(Effect.HangUpGsm(1))
                add(Effect.Finished(1, outcome))
            }
            assertEquals(expected, bridge.onEvent(event, 101))
            assertEquals(emptyList(), bridge.onEvent(Event.AudioReady(1, true), 102))
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 103))
        }
    }

    @Test
    fun `loss after bridging stops media without reconnecting or touching a replacement line`() {
        val cases = listOf(
            Triple(Event.AudioReady(1, false), Outcome.AUDIO_LOST, true),
            Triple(Event.GsmEnded(1), Outcome.GSM_ENDED, false),
            Triple(Event.ModuleLost(1), Outcome.MODULE_LOST, false),
        )
        for ((event, outcome, canHangUp) in cases) {
            val bridge = CallBridge()
            bridge.start(1, 0, 0, setOf("anna"))
            bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
            bridge.onEvent(Event.IncomingConfirmed(1), 2)
            bridge.onEvent(Event.AudioReady(1, true), 3)
            bridge.onEvent(Event.GsmAnswered(1), 4)
            val expected = buildList {
                add(Effect.StopAudio(1))
                add(Effect.CloseSip(1, dialog))
                if (canHangUp) add(Effect.HangUpGsm(1))
                add(Effect.Finished(1, outcome))
            }
            assertEquals(expected, bridge.onEvent(event, 5))
            bridge.start(2, 6, 6, setOf("anna"))
            assertEquals(emptyList(), bridge.onEvent(Event.AudioReady(1, true), 7))
            assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 8))
            assertEquals(emptyList(), bridge.onEvent(Event.GsmEnded(1), 9))
            assertEquals(listOf(Effect.CheckIncoming(2), Effect.WakeAt(2, 5_010)), bridge.onEvent(Event.SipConfirmed(2, dialog), 10))
        }
    }

    @Test
    fun `concurrent cancellation and definite ATA rejection release the line without CHUP`() {
        val bridge = CallBridge()
        bridge.start(1, 0, 0, setOf("anna"))
        bridge.onEvent(Event.SipConfirmed(1, dialog), 1)
        bridge.onEvent(Event.IncomingConfirmed(1), 2)

        val effects = bridge.race(3, Event.Cancel(1), Event.GsmAnswerRejected(1))
        assertEquals(2, effects.size)
        assertEquals(Effect.CloseSip(1, dialog), effects.first())
        assertTrue(effects.last() in setOf(Effect.Finished(1, Outcome.CANCELLED), Effect.Finished(1, Outcome.ATA_REJECTED)))
        assertEquals(emptyList(), bridge.onEvent(Event.GsmAnswered(1), 4))
    }

    private fun CallBridge.race(nowMillis: Long, vararg events: Event): List<Effect> {
        val executor = Executors.newFixedThreadPool(events.size)
        try {
            val ready = CyclicBarrier(events.size)
            val owner = Any()
            val effects = mutableListOf<Effect>()
            val callbacks = events.map { event ->
                executor.submit {
                    ready.await(5, SECONDS)
                    synchronized(owner) { effects.addAll(onEvent(event, nowMillis)) }
                }
            }
            callbacks.forEach { it.get(5, SECONDS) }
            return effects
        } finally {
            executor.shutdownNow()
        }
    }
}
