package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.MediaWait
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SipAdapterTest {
    @Test fun mediaDiagnosticIsScopedToAConfirmedLegAndNeverGrantsMedia() = withAdapter {
        val leg = invite(1, "office")
        driver.inbound.add(SipDriver.Notice.Pending(leg.token, MediaWait.STREAM))
        driver.inbound.add(SipDriver.Notice.Confirmed(leg.token))
        val dialog = SipDialog("office", leg.token)
        assertEquals(Event.SipConfirmed(1, dialog), listener.events.takeNext())
        driver.inbound.add(SipDriver.Notice.Pending(leg.token, MediaWait.ICE_RUNNING))
        assertEquals(Event.SipMediaPending(1, dialog, MediaWait.ICE_RUNNING), listener.events.takeNext())
        assertTrue(adapter.dispatch(Effect.StartAudio(1, dialog)))
        assertEquals(Audio(1, dialog, false), listener.events.takeNext())
    }

    @Test fun failedInvitesPreserveTheFinalSipCodeForTheRightCallOnly() = withAdapter {
        val first = invite(1, "office")
        driver.inbound.add(SipDriver.Notice.Ended(first.token, 480))
        assertEquals(Event.InviteFailed(1, "office", 480), listener.events.takeNext())
        val second = invite(2, "office")
        driver.inbound.add(SipDriver.Notice.Ended(first.token, 408))
        driver.inbound.add(SipDriver.Notice.Ended(second.token, 0))
        assertEquals(Event.InviteFailed(2, "office"), listener.events.takeNext())
    }

    @Test fun provisionalIsNotAnAnswerAndEarlyMediaIsNotPublished() = withAdapter {
        val leg = invite(1, "office")
        driver.inbound.add(SipDriver.Notice.Media(leg.token, true))
        driver.inbound.add(SipDriver.Notice.Provisional(leg.token))
        assertEquals(Event.SipProvisional(1, "office"), listener.events.takeNext())
        driver.inbound.add(SipDriver.Notice.Confirmed(leg.token))
        val dialog = SipDialog("office", leg.token)
        assertEquals(Event.SipConfirmed(1, dialog), listener.events.takeNext())
        assertEquals(Media(1, dialog, true), listener.events.takeNext())
    }

    @Test fun startAudioWaitsForBothDirectionsAndRejectsMismatchedDialogs() = withAdapter {
        val leg = invite(4, "office")
        val dialog = confirm(4, leg)
        assertTrue(adapter.dispatch(Effect.StartAudio(3, dialog)))
        assertEquals(Audio(3, dialog, false), listener.events.takeNext())
        assertTrue(adapter.dispatch(Effect.StartAudio(4, dialog)))
        val attachment = driver.sent.takeNext() as Attachment
        assertEquals(leg.token, attachment.token)
        assertNull(listener.events.poll(50, TimeUnit.MILLISECONDS))
        assertFalse(adapter.offerPcm(4, dialog, 0, ByteArray(320)))
        driver.inbound.add(SipDriver.Notice.Attached(leg.token, attachment.pcm, true))
        assertEquals(Audio(4, dialog, true), listener.events.takeNext())
        assertTrue(adapter.offerPcm(4, dialog, 0, ByteArray(320)))
        assertTrue(adapter.dispatch(Effect.StopAudio(3)))
        assertTrue(adapter.offerPcm(4, dialog, 1, ByteArray(320)))
        assertTrue(adapter.dispatch(Effect.StopAudio(4)))
        assertEquals(Detachment(leg.token, attachment.pcm), driver.sent.takeNext())
        assertFalse(adapter.offerPcm(4, dialog, 2, ByteArray(320)))
    }

    @Test fun eachCallCountsItsOwnSipFramesEvenIfTheOldPipeIsStillInUse() = withAdapter {
        fun attach(id: Long): SipPcm {
            val leg = invite(id, "office")
            val dialog = confirm(id, leg)
            assertTrue(adapter.dispatch(Effect.StartAudio(id, dialog)))
            val pcm = (driver.sent.takeNext() as Attachment).pcm
            driver.inbound.add(SipDriver.Notice.Attached(leg.token, pcm, true))
            assertEquals(Audio(id, dialog, true), listener.events.takeNext())
            return pcm
        }
        fun count(id: Long) = listener.counters.getValue(id).summary(0).substringAfter("SIP→Robby ").substringBefore(". ")
        val first = attach(1)
        first.offerFromSip(ByteArray(320) { 1 })
        assertTrue(adapter.dispatch(Effect.StopAudio(1)))
        assertTrue(driver.sent.takeNext() is Detachment)
        val second = attach(2)
        first.offerFromSip(ByteArray(320) { 1 })
        repeat(2) { second.offerFromSip(ByteArray(320)) }
        assertEquals("1/1", count(1))
        assertEquals("2/0", count(2))
    }

    @Test fun confirmationCrossingCancelCannotAnswerOrCloseAnotherLeg() = withAdapter {
        val first = invite(1, "office")
        val second = invite(1, "desk")
        val winner = confirm(1, second)
        assertTrue(adapter.dispatch(Effect.CancelInvite(1, "office")))
        assertEquals(Hangup(first.token), driver.sent.takeNext())
        driver.inbound.add(SipDriver.Notice.Confirmed(first.token))
        assertEquals(Hangup(first.token), driver.sent.takeNext())
        val later = invite(2, "office")
        assertNotEquals(first.token, later.token)
        assertTrue(adapter.dispatch(Effect.CloseSip(2, winner)))
        assertTrue(adapter.dispatch(Effect.CloseSip(1, winner)))
        assertEquals(Hangup(second.token), driver.sent.takeNext())
        assertEquals(Media(1, winner, false), listener.events.takeNext())
        confirm(2, later)
    }

    @Test fun mediaLossRevokesThePipeAndLateAttachCannotResurrectIt() = withAdapter {
        val leg = invite(1, "office")
        val dialog = confirm(1, leg)
        assertTrue(adapter.dispatch(Effect.StartAudio(1, dialog)))
        val pending = driver.sent.takeNext() as Attachment
        driver.inbound.add(SipDriver.Notice.Media(leg.token, false))
        assertEquals(Media(1, dialog, false), listener.events.takeNext())
        assertEquals(Detachment(leg.token, pending.pcm), driver.sent.takeNext())
        driver.inbound.add(SipDriver.Notice.Attached(leg.token, pending.pcm, true))
        driver.inbound.add(SipDriver.Notice.Ended(leg.token))
        assertEquals(Event.SipEnded(1, dialog), listener.events.takeNext())
        assertFalse(adapter.offerPcm(1, dialog, 0, ByteArray(320)))
    }

    @Test fun aDialogIsUsableOnlyWhileItCanCarrySoundAndItsLossIsVisibleBeforeAnyEventAboutIt() = withAdapter {
        fun usable(id: Long, dialog: SipDialog) = adapter.isUsable(id, dialog)
        val leg = invite(1, "office")
        val dialog = SipDialog("office", leg.token)
        driver.inbound.add(SipDriver.Notice.Confirmed(leg.token))
        assertEquals(Event.SipConfirmed(1, dialog), listener.events.takeNext())
        assertFalse(usable(1, dialog))
        driver.inbound.add(SipDriver.Notice.Media(leg.token, true))
        assertEquals(Media(1, dialog, true), listener.events.takeNext())
        assertTrue(usable(1, dialog))
        assertFalse(usable(2, dialog))

        val seen = LinkedBlockingQueue<Boolean>()
        listener.before = { seen.add(usable(1, dialog)) }
        driver.inbound.add(SipDriver.Notice.Media(leg.token, false))
        assertEquals(false, seen.takeNext())
        driver.inbound.add(SipDriver.Notice.Media(leg.token, true))
        assertEquals(true, seen.takeNext())
        driver.inbound.add(SipDriver.Notice.Ended(leg.token))
        assertEquals(false, seen.takeNext())
        listener.events.clear()
        listener.before = {}

        val second = confirm(2, invite(2, "office"))
        assertTrue(adapter.dispatch(Effect.CloseSip(2, second)))
        assertEquals(Hangup(second.id), driver.sent.takeNext())
        assertFalse(usable(2, second))
        assertEquals(Media(2, second, false), listener.events.takeNext())
        val third = confirm(3, invite(3, "office"))
        assertTrue(usable(3, third))
        adapter.close()
        assertFalse(usable(3, third))
    }

    @Test fun whatTheDriverKnowsCountsBeforeAnyNotice() = withAdapter {
        val dialog = confirm(1, invite(1, "office"))
        assertTrue(adapter.isUsable(1, dialog))
        driver.mute += dialog.id
        assertFalse(adapter.isUsable(1, dialog))
        driver.mute -= dialog.id
        assertTrue(adapter.isUsable(1, dialog))
        assertNull(listener.events.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test fun aNewAttemptRevokesThePreviousPendingAttachment() = withAdapter {
        val first = invite(1, "office")
        val old = confirm(1, first)
        assertTrue(adapter.dispatch(Effect.StartAudio(1, old)))
        val pending = driver.sent.takeNext() as Attachment
        assertTrue(adapter.dispatch(Effect.Invite(2, "office")))
        assertEquals(Detachment(first.token, pending.pcm), driver.sent.takeNext())
        val second = driver.sent.takeNext() as Invite
        driver.inbound.add(SipDriver.Notice.Attached(first.token, pending.pcm, true))
        confirm(2, second)
        assertFalse(adapter.offerPcm(1, old, 0, ByteArray(320)))
    }

    @Test fun failedAttachmentReportsFailureAndDiscardsItsPipe() = withAdapter {
        val leg = invite(1, "office")
        val dialog = confirm(1, leg)
        assertTrue(adapter.dispatch(Effect.StartAudio(1, dialog)))
        val pending = driver.sent.takeNext() as Attachment
        driver.inbound.add(SipDriver.Notice.Attached(leg.token, pending.pcm, false))
        assertEquals(Audio(1, dialog, false), listener.events.takeNext())
        assertEquals(Detachment(leg.token, pending.pcm), driver.sent.takeNext())
        assertFalse(adapter.offerPcm(1, dialog, 0, ByteArray(320)))
    }

    @Test fun registrationLossFailsInvitesWithoutAttemptingNetworkOrRetry() = withAdapter {
        driver.inbound.add(SipDriver.Notice.Registration(false))
        assertEquals(false, listener.registrations.takeNext())
        assertFalse(adapter.isRegistered)
        assertTrue(adapter.dispatch(Effect.Invite(1, "office")))
        assertEquals(Event.InviteFailed(1, "office"), listener.events.takeNext())
        driver.inbound.add(SipDriver.Notice.Registration(true))
        assertEquals(true, listener.registrations.takeNext())
        assertTrue(adapter.dispatch(Effect.Invite(1, "office")))
        invite(2, "office") // A duplicate would precede this second attempt in the driver queue.
        assertNull(driver.sent.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test fun shutdownClosesDriverOnItsOwnThreadWithMultipleLiveLegs() = withAdapter {
        invite(1, "desk")
        invite(1, "office")
        adapter.close()
        assertFalse(adapter.start())
        assertFalse(adapter.dispatch(Effect.Invite(2, "office")))
        adapter.termination.toCompletableFuture().get(3, TimeUnit.SECONDS)
        assertEquals(driver.startThread, driver.closeThread)
        assertNotEquals(Thread.currentThread(), driver.closeThread)
        assertEquals(false, listener.registrations.takeNext())
    }

    @Test fun missingFirstRegistrationResultReportsUnavailableWithoutBlockingRecovery() {
        val listener = Listener()
        val driver = Driver(registerOnStart = false)
        val adapter = SipAdapter(SipConfig(File("/unused/test.pem"), "not-a-credential"), listener) { driver }
        try {
            assertTrue(adapter.start())
            assertEquals(false, listener.registrations.poll(15, TimeUnit.SECONDS))
            assertFalse(adapter.isRegistered)
            driver.inbound.add(SipDriver.Notice.Registration(true))
            assertEquals(true, listener.registrations.takeNext())
        } finally {
            adapter.close()
            adapter.termination.toCompletableFuture().get(3, TimeUnit.SECONDS)
        }
    }

    private fun withAdapter(block: Fixture.() -> Unit) {
        val driver = Driver()
        val listener = Listener()
        val adapter = SipAdapter(SipConfig(File("/unused/test.pem"), "not-a-credential"), listener) { driver }
        try {
            assertTrue(adapter.start())
            assertEquals(true, listener.registrations.takeNext())
            Fixture(adapter, listener, driver).block()
        } finally {
            adapter.close()
            adapter.termination.toCompletableFuture().get(3, TimeUnit.SECONDS)
        }
    }

    private data class Fixture(val adapter: SipAdapter, val listener: Listener, val driver: Driver) {
        fun invite(id: Long, recipient: String): Invite {
            assertTrue(adapter.dispatch(Effect.Invite(id, recipient)))
            return driver.sent.takeNext() as Invite
        }
        fun confirm(id: Long, leg: Invite): SipDialog {
            val dialog = SipDialog(leg.recipient, leg.token)
            driver.inbound.add(SipDriver.Notice.Confirmed(leg.token))
            driver.inbound.add(SipDriver.Notice.Media(leg.token, true))
            assertEquals(Event.SipConfirmed(id, dialog), listener.events.takeNext())
            assertEquals(Media(id, dialog, true), listener.events.takeNext())
            return dialog
        }
    }

    private data class Invite(val token: String, val recipient: String)
    private data class Hangup(val token: String)
    private data class Media(val id: Long, val dialog: SipDialog, val ready: Boolean)
    private data class Audio(val id: Long, val dialog: SipDialog, val started: Boolean)
    private data class Attachment(val token: String, val pcm: SipPcm)
    private data class Detachment(val token: String, val pcm: SipPcm)

    private class Listener : SipAdapter.Listener {
        val registrations = LinkedBlockingQueue<Boolean>()
        val events = LinkedBlockingQueue<Any>()
        /** Runs on the SIP thread before each event and media report. */
        @Volatile var before: () -> Unit = {}
        val counters = (1L..4L).associateWith { BridgeAudioCounters() }
        override fun audioCounters(callId: Long) = counters[callId]
        override fun onRegistrationChanged(registered: Boolean) { registrations.add(registered) }
        override fun onEvent(event: Event) {
            before()
            events.add(event)
        }
        override fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean) {
            before()
            events.add(Media(callId, dialog, ready))
        }
        override fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean) {
            events.add(Audio(callId, dialog, started))
        }
    }

    private class Driver(private val registerOnStart: Boolean = true) : SipDriver {
        val sent = LinkedBlockingQueue<Any>()
        val inbound = LinkedBlockingQueue<SipDriver.Notice>()
        var startThread: Thread? = null
        var closeThread: Thread? = null
        override fun start(config: SipConfig) {
            startThread = Thread.currentThread()
            if (registerOnStart) inbound.add(SipDriver.Notice.Registration(true))
        }
        override fun invite(token: String, recipient: String) { sent.add(Invite(token, recipient)) }
        override fun poll(): List<SipDriver.Notice> = buildList {
            inbound.poll(10, TimeUnit.MILLISECONDS)?.let { add(it) }
            inbound.drainTo(this)
        }
        override fun hangup(token: String) { sent.add(Hangup(token)) }
        override fun attach(token: String, pcm: SipPcm) { sent.add(Attachment(token, pcm)) }
        override fun detach(token: String, pcm: SipPcm) { sent.add(Detachment(token, pcm)) }
        val mute = ConcurrentHashMap.newKeySet<String>()
        override fun canCarrySound(token: String) = token !in mute
        override fun close() { closeThread = Thread.currentThread() }
    }

    private companion object {
        fun <T> LinkedBlockingQueue<T>.takeNext(): T = checkNotNull(poll(3, TimeUnit.SECONDS)) { "Missing callback" }
    }
}
