package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.DialRules
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.bridge.SipEnd
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The incoming SIP call of the reverse bridge, as the SIP owner sees it: who is let in, what is answered and what the
 * bridge is told. The driver is a fake; the messages are read by the real [SipInvite]. Numbers are fixtures nobody owns.
 */
class SipIncomingTest {
    private val domain = "sip.example.test"
    private val number = "+73000000000"
    private val sid = 0x4000000000000001L
    private val time: Instant = Instant.parse("2026-12-01T10:00:00Z")

    private val directory = SipDirectory(
        listOf(SipAccount("office", "Офис", canCallViaSim = true), SipAccount("desk", "Стол", true), SipAccount("mobile", "Мобильный")),
    )
    private val rules = DialRules(denyExact = listOf("+79000000000"))

    private fun message(from: String? = "<sip:office@$domain>;tag=1", asked: String? = "83000000000"): String =
        (listOf("INVITE sip:robby@$domain SIP/2.0", "Via: SIP/2.0/TLS 192.0.2.1:5061;branch=z9hG4bK-1") +
            listOfNotNull(from?.let { "From: $it" }, asked?.let { "X-Robby-Number: $it" }) +
            listOf("To: <sip:robby@$domain>", "Call-ID: private-call-id@192.0.2.7", "CSeq: 20 INVITE"))
            .joinToString("\r\n") + "\r\n\r\nv=0\r\n"

    private data class Answer(val token: String, val status: Int)
    private data class Hangup(val token: String)
    private data class Invite(val token: String, val recipient: String)
    private data class Attachment(val token: String, val pcm: SipPcm)
    private data class Reply(val dialog: SipDialog, val status: Int, val sent: Boolean, val atMs: Long)
    private data class Ended(val dialog: SipDialog, val reason: SipEnd, val atMs: Long)
    private data class Media(val id: Long, val dialog: SipDialog, val ready: Boolean)
    private data class Audio(val id: Long, val dialog: SipDialog, val started: Boolean)

    private class Listener : SipAdapter.Listener {
        val registrations = LinkedBlockingQueue<Boolean>()
        val events = LinkedBlockingQueue<Any>()
        override fun onRegistrationChanged(registered: Boolean) { registrations.add(registered) }
        override fun onEvent(event: Event) { events.add(event) }
        override fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean) { events.add(Media(callId, dialog, ready)) }
        override fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean) { events.add(Audio(callId, dialog, started)) }
        override fun audioCounters(callId: Long): BridgeAudioCounters? = null
        override fun onIncoming(offer: LiveSip) { events.add(offer) }
        override fun onIncomingEnded(dialog: SipDialog, reason: SipEnd, atMs: Long) { events.add(Ended(dialog, reason, atMs)) }
        override fun onIncomingReply(dialog: SipDialog, status: Int, sent: Boolean, atMs: Long) { events.add(Reply(dialog, status, sent, atMs)) }
    }

    private class Driver : SipDriver {
        val sent = LinkedBlockingQueue<Any>()
        val inbound = LinkedBlockingQueue<SipDriver.Notice>()
        /** Calls that the native stack has already ended, ahead of any notice about it. */
        val dead = ConcurrentHashMap.newKeySet<String>()
        /** Answers that the stack will not send: the call is gone or the registration's connection has changed. */
        val unsendable = ConcurrentHashMap.newKeySet<Int>()
        /** Runs on the SIP thread, right before the next notices are handed over. */
        @Volatile var beforeNotices: () -> Unit = {}
        @Volatile var failing = false
        override fun start(config: SipConfig) { inbound.add(SipDriver.Notice.Registration(true)) }
        override fun invite(token: String, recipient: String) { sent.add(Invite(token, recipient)) }
        override fun poll(): List<SipDriver.Notice> {
            check(!failing) { "Synthetic failure of the SIP stack" }
            val first = inbound.poll(10, TimeUnit.MILLISECONDS) ?: return emptyList()
            beforeNotices()
            return buildList { add(first); inbound.drainTo(this) }
        }
        override fun hangup(token: String) { sent.add(Hangup(token)) }
        override fun attach(token: String, pcm: SipPcm) { sent.add(Attachment(token, pcm)) }
        override fun detach(token: String, pcm: SipPcm) = Unit
        override fun canCarrySound(token: String) = token !in dead
        override fun answer(token: String, status: Int): Boolean {
            sent.add(Answer(token, status))
            return token !in dead && status !in unsendable
        }
        /** Calls whose connection is no longer the registration's: the stack still has them, but nobody is let in by them. */
        val unbound = ConcurrentHashMap.newKeySet<String>()
        override fun isAlive(token: String) = token !in dead && token !in unbound
        override fun close() = Unit
    }

    private class Fixture(val adapter: SipAdapter, val listener: Listener, val driver: Driver) {
        val journal = LinkedBlockingQueue<Run>()
        val configured = AtomicBoolean(true)
        val clock = AtomicLong(10_000)
        @Volatile var recording: () -> Unit = {}
    }

    private fun withAdapter(block: Fixture.() -> Unit) {
        val driver = Driver()
        val listener = Listener()
        lateinit var fixture: Fixture
        val adapter = SipAdapter(
            SipConfig(File("/unused/test.pem"), "not-a-credential"), listener, directory, rules,
            configured = { fixture.configured.get() },
            record = { run -> fixture.recording(); run.copy(id = 1).also(fixture.journal::add) },
            elapsedMs = { fixture.clock.get() }, now = { time },
        ) { driver }
        fixture = Fixture(adapter, listener, driver)
        try {
            assertTrue(adapter.start())
            assertEquals(true, listener.registrations.takeNext())
            fixture.block()
        } finally {
            adapter.close()
            adapter.termination.toCompletableFuture().handle { _, _ -> }.get(3, TimeUnit.SECONDS)
        }
    }

    private fun <T> LinkedBlockingQueue<T>.takeNext(): T = checkNotNull(poll(3, TimeUnit.SECONDS)) { "Missing callback" }
    private fun LinkedBlockingQueue<*>.assertQuiet() = assertNull(poll(60, TimeUnit.MILLISECONDS))

    private var received = 0

    /** The driver's notice of a new INVITE, read by the real parser; [bound]: it came over the registration's connection. */
    private fun Fixture.incoming(message: String = message(), bound: Boolean = true, token: String = "rx:${++received}"): String {
        driver.inbound.add(SipDriver.Notice.Incoming(token, SipInvite.read(message, domain), bound))
        return token
    }

    private fun Fixture.offered(message: String = message()): SipDialog {
        val token = incoming(message)
        val offer = listener.events.takeNext() as LiveSip
        assertEquals(token, offer.dialog.id)
        return offer.dialog
    }

    private fun Fixture.ring(dialog: SipDialog, wireSid: Long = sid) {
        assertTrue(adapter.replyIncoming(dialog, wireSid, 180))
        assertEquals(Answer(dialog.id, 180), driver.sent.takeNext())
        assertEquals(Reply(dialog, 180, true, clock.get()), listener.events.takeNext())
    }

    private fun Fixture.answer(dialog: SipDialog, wireSid: Long = sid) {
        assertTrue(adapter.replyIncoming(dialog, wireSid, 200))
        assertEquals(Answer(dialog.id, 200), driver.sent.takeNext())
        assertEquals(Reply(dialog, 200, true, clock.get()), listener.events.takeNext())
    }

    @Test
    fun `a call of an account with the right to an allowed number is offered once, with its own dialog and the canonical number`() = withAdapter {
        clock.set(12_345)
        val token = incoming()

        val offer = listener.events.takeNext()
        assertEquals(LiveSip(SipDialog("office", token), receivedAtMs = 12_345, caller = "office", number = number), offer)
        assertEquals("rx:1", token, "A local mark, not the Call-ID of the message")
        assertTrue(adapter.isIncomingLive(SipDialog("office", token)))
        driver.sent.assertQuiet()
        journal.assertQuiet()
        listener.events.assertQuiet()
    }

    @Test
    fun `refusals come in order - who calls, the right, the number - each with 403 and one line of the log, and no offer`() = withAdapter {
        val office = "<sip:office@$domain>;tag=1"
        val unknown = "Личность звонящего не подтверждена."
        val noRight = "Учётке запрещено звонить через телефон-сервер."
        val badNumber = "Номер не разрешён."
        data class Case(val what: String, val message: String, val bound: Boolean, val expected: String)
        val cases = listOf(
            Case("not over the registration's connection", message(), false, "не установлен → $number; 0 с. $unknown"),
            Case("anonymous", message("<sip:anonymous@$domain>;tag=1"), true, "не установлен → $number; 0 с. $unknown"),
            Case("Robby itself", message("<sip:robby@$domain>;tag=1"), true, "не установлен → $number; 0 с. $unknown"),
            Case("another domain", message("<sip:office@sip.example.org>;tag=1"), true, "не установлен → $number; 0 с. $unknown"),
            Case("two From", message("<sip:office@$domain>\r\nFrom: <sip:desk@$domain>"), true, "не установлен → $number; 0 с. $unknown"),
            Case("no From and no number", message(null, null), true, "не установлен → не указан; 0 с. $unknown"),
            Case("nobody, no right and a bad number: who calls comes first", message("<sip:anonymous@$domain>", "sip:x"), true, "не установлен → не указан; 0 с. $unknown"),
            Case("a message that cannot be read", "INVITE", true, "не установлен → не указан; 0 с. $unknown"),
            Case("not in the directory", message("<sip:guest@$domain>;tag=1"), true, "guest → $number; 0 с. $noRight"),
            Case("in the directory without the right", message("<sip:mobile@$domain>;tag=1"), true, "mobile → $number; 0 с. $noRight"),
            Case("no right and a bad number: the right comes first", message("<sip:mobile@$domain>", "sip:x"), true, "mobile → не указан; 0 с. $noRight"),
            Case("no number", message(office, null), true, "office → не указан; 0 с. $badNumber"),
            Case("an empty number", message(office, ""), true, "office → не указан; 0 с. $badNumber"),
            Case("two numbers", message(office, "$number\r\nX-Robby-Number: $number"), true, "office → не указан; 0 с. $badNumber"),
            Case("not a number", message(office, "sip:+73000000000@evil.test"), true, "office → не указан; 0 с. $badNumber"),
            Case("a short number", message(office, "112"), true, "office → не указан; 0 с. $badNumber"),
            Case("neither a plus nor an 8", message(office, "73000000000"), true, "office → не указан; 0 с. $badNumber"),
            Case("the vector number of the codec", message(office, "+70000000000"), true, "office → +70000000000; 0 с. $badNumber"),
            Case("Kazakhstan", message(office, "+77000000000"), true, "office → +77000000000; 0 с. $badNumber"),
            Case("another country", message(office, "+4400000000"), true, "office → +4400000000; 0 с. $badNumber"),
            Case("denied exactly", message(office, "89000000000"), true, "office → +79000000000; 0 с. $badNumber"),
        )
        for (case in cases) {
            val token = incoming(case.message, case.bound)

            assertEquals(Answer(token, 403), driver.sent.takeNext(), case.what)
            assertEquals(
                Run("reverse-bridge", "Обратный мост", time, RunStatus.FAILED, "Обратный мост: ${case.expected}", id = 1),
                journal.takeNext(), case.what,
            )
            assertFalse(adapter.isIncomingLive(SipDialog("office", token)), case.what)
            // The refused call ends in the stack; that is nobody's business any more.
            driver.inbound.add(SipDriver.Notice.Ended(token, 403))
        }
        listener.events.assertQuiet()
        journal.assertQuiet()
        driver.sent.assertQuiet()
    }

    @Test
    fun `a raw number that is not one reaches neither the log nor the bridge`() = withAdapter {
        for (raw in listOf("sip:+73000000000@evil.test", "+7 300 000-00-00", "73000000000", "1234", "%2B73000000000")) {
            incoming(message(asked = raw))
            val line = journal.takeNext().message.orEmpty()
            assertEquals("Обратный мост: office → не указан; 0 с. Номер не разрешён.", line, raw)
        }
        listener.events.assertQuiet()
    }

    @Test
    fun `a bridge whose settings are no longer in force lets nobody in - 480, and who calls is still checked first`() = withAdapter {
        configured.set(false)

        val token = incoming()
        assertEquals(Answer(token, 480), driver.sent.takeNext())
        assertEquals(
            Run("reverse-bridge", "Обратный мост", time, RunStatus.FAILED, "Обратный мост: office → $number; 0 с. Мост выключен или не настроен.", id = 1),
            journal.takeNext(),
        )
        val stranger = incoming(message("<sip:anonymous@$domain>"))
        assertEquals(Answer(stranger, 403), driver.sent.takeNext())
        assertTrue(journal.takeNext().message.orEmpty().endsWith("Личность звонящего не подтверждена."))
        val denied = incoming(message(asked = "+77000000000"))
        assertEquals(Answer(denied, 403), driver.sent.takeNext())
        assertTrue(journal.takeNext().message.orEmpty().endsWith("Номер не разрешён."))
        listener.events.assertQuiet()
    }

    @Test
    fun `one mark for an INVITE - a repeated or an older notice changes nothing`() = withAdapter {
        val first = offered()
        val second = offered(message("<sip:desk@$domain>;tag=2"))
        assertEquals(listOf("rx:1", "rx:2"), listOf(first.id, second.id))

        incoming(token = "rx:2")
        incoming(message("<sip:anonymous@$domain>"), token = "rx:1")
        incoming(message("<sip:anonymous@$domain>"), token = "rx:0")
        incoming(token = "another-mark")
        incoming(token = "rx:x")

        listener.events.assertQuiet()
        driver.sent.assertQuiet()
        journal.assertQuiet()
        assertTrue(adapter.isIncomingLive(first) && adapter.isIncomingLive(second))
        assertEquals("rx:3", offered().id, "The next INVITE is a new one")
    }

    @Test
    fun `180 once with the line's id, 200 after it with the same id, then the sound of the confirmed dialog and the caller's BYE`() = withAdapter {
        val dialog = offered()

        assertFalse(adapter.replyIncoming(dialog, sid, 200), "No answer before ringing")
        assertFalse(adapter.replyIncoming(dialog, null, 180), "Ringing needs the id of the line")
        assertFalse(adapter.replyIncoming(dialog, 0, 180))
        clock.set(10_100)
        ring(dialog)
        assertFalse(adapter.replyIncoming(dialog, sid, 180), "Once")
        assertFalse(adapter.replyIncoming(dialog, sid + 1, 180))
        assertFalse(adapter.replyIncoming(dialog, sid + 1, 200), "Another line's id")
        assertFalse(adapter.replyIncoming(dialog, null, 200))
        assertFalse(adapter.isUsable(sid, dialog))
        clock.set(10_900)
        answer(dialog)
        assertFalse(adapter.replyIncoming(dialog, sid, 200))
        assertFalse(adapter.replyIncoming(dialog, sid, 480), "After 200 the dialog is closed, not refused")
        assertTrue(adapter.isIncomingLive(dialog))

        // Sound is the confirmed dialog's only: an ACK and a stream, as for a call that Robby makes.
        driver.inbound.add(SipDriver.Notice.Media(dialog.id, true))
        listener.events.assertQuiet()
        driver.inbound.add(SipDriver.Notice.Confirmed(dialog.id))
        assertEquals(Media(sid, dialog, true), listener.events.takeNext())
        assertTrue(adapter.isUsable(sid, dialog))
        assertFalse(adapter.isUsable(sid + 1, dialog))
        assertTrue(adapter.dispatch(Effect.StartAudio(sid, dialog)))
        val attachment = driver.sent.takeNext() as Attachment
        assertEquals(dialog.id, attachment.token)
        driver.inbound.add(SipDriver.Notice.Attached(dialog.id, attachment.pcm, true))
        assertEquals(Audio(sid, dialog, true), listener.events.takeNext())
        assertTrue(adapter.offerPcm(sid, dialog, 0, ByteArray(320)))

        clock.set(70_000)
        driver.dead += dialog.id
        assertFalse(adapter.isIncomingLive(dialog), "The stack knows before any notice")
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 200))
        assertEquals(Media(sid, dialog, false), listener.events.takeNext())
        assertEquals(Ended(dialog, SipEnd.REMOTE_BYE, 70_000), listener.events.takeNext())
        assertFalse(adapter.offerPcm(sid, dialog, 1, ByteArray(320)))
        assertFalse(adapter.replyIncoming(dialog, sid, 486) || adapter.closeIncoming(dialog) || adapter.isIncomingLive(dialog))
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 200))
        listener.events.assertQuiet()
    }

    @Test
    fun `the line's id of a reverse call does not make calls that Robby rings out stale`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        answer(dialog)

        assertTrue(adapter.dispatch(Effect.Invite(7, "desk")))
        val out = driver.sent.takeNext() as Invite
        assertEquals("desk", out.recipient)
        driver.inbound.add(SipDriver.Notice.Provisional(out.token))
        assertEquals(Event.SipProvisional(7, "desk"), listener.events.takeNext())
        assertTrue(adapter.isIncomingLive(dialog))
    }

    @Test
    fun `only the six answers of the contract are taken`() = withAdapter {
        val dialog = offered()
        for (status in listOf(0, 100, 181, 183, 199, 201, 302, 400, 401, 487, 488, 500, 503, 600, 603, -180)) {
            assertFalse(adapter.replyIncoming(dialog, null, status), "$status")
            assertFalse(adapter.replyIncoming(dialog, sid, status), "$status")
        }
        assertFalse(adapter.replyIncoming(SipDialog("office", "rx:9"), null, 404), "A dialog that was never offered")
        assertFalse(adapter.replyIncoming(SipDialog("desk", dialog.id), null, 404), "Another caller under the same mark")
        driver.sent.assertQuiet()
        assertTrue(adapter.isIncomingLive(dialog))
    }

    @Test
    fun `a refusal before the line is bound carries no id, is the only answer and ends the call as a local end`() = withAdapter {
        for (status in listOf(403, 404, 480, 486)) {
            val dialog = offered()
            assertFalse(adapter.replyIncoming(dialog, sid, status), "No line was bound: $status")
            clock.set(11_000L + status)

            assertTrue(adapter.replyIncoming(dialog, null, status))

            assertFalse(adapter.isIncomingLive(dialog), "$status: from the moment it is asked for")
            assertFalse(adapter.replyIncoming(dialog, null, status) || adapter.replyIncoming(dialog, sid, 180), "$status")
            assertEquals(Answer(dialog.id, status), driver.sent.takeNext())
            assertEquals(Reply(dialog, status, true, 11_000L + status), listener.events.takeNext())
            driver.inbound.add(SipDriver.Notice.Ended(dialog.id, status))
            assertEquals(Ended(dialog, SipEnd.LOCAL_END, 11_000L + status), listener.events.takeNext())
        }
        listener.events.assertQuiet()
        journal.assertQuiet()
    }

    @Test
    fun `a refusal after ringing carries the id of the line that was bound`() = withAdapter {
        val dialog = offered()
        ring(dialog)

        assertFalse(adapter.replyIncoming(dialog, null, 480))
        assertFalse(adapter.replyIncoming(dialog, sid + 1, 480))
        assertTrue(adapter.replyIncoming(dialog, sid, 486))

        assertEquals(Answer(dialog.id, 486), driver.sent.takeNext())
        assertEquals(Reply(dialog, 486, true, clock.get()), listener.events.takeNext())
        assertFalse(adapter.replyIncoming(dialog, sid, 200), "The first outcome is the only one")
    }

    @Test
    fun `a CANCEL between 180 and 200 ends the attempt before any queued answer - nothing is sent after it`() = withAdapter {
        val dialog = offered()
        ring(dialog)

        // The stack's callback comes first: from this moment no answer is even queued.
        driver.dead += dialog.id
        assertFalse(adapter.isIncomingLive(dialog))
        assertFalse(adapter.replyIncoming(dialog, sid, 200))
        clock.set(15_000)
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 487))

        assertEquals(Ended(dialog, SipEnd.CANCEL_BEFORE_200, 15_000), listener.events.takeNext())
        driver.sent.assertQuiet()
        listener.events.assertQuiet()
        assertFalse(adapter.closeIncoming(dialog))
    }

    @Test
    fun `a 200 that was queued when the CANCEL came is reported as not sent, before the one end, and is never sent later`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        // On the SIP thread, between the stack's callback and the notice about it.
        val queued = LinkedBlockingQueue<Boolean>()
        driver.beforeNotices = {
            driver.beforeNotices = {}
            queued.add(adapter.replyIncoming(dialog, sid, 200))
        }
        clock.set(15_000)
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 487))

        assertEquals(true, queued.takeNext())
        assertEquals(Reply(dialog, 200, false, 15_000), listener.events.takeNext())
        assertEquals(Ended(dialog, SipEnd.CANCEL_BEFORE_200, 15_000), listener.events.takeNext())
        driver.sent.assertQuiet()
        listener.events.assertQuiet()
    }

    @Test
    fun `a 200 that the stack can no longer send is not sent, and the end is still the caller's cancel`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        driver.unsendable += 200

        assertTrue(adapter.replyIncoming(dialog, sid, 200))

        assertEquals(Answer(dialog.id, 200), driver.sent.takeNext())
        assertEquals(Reply(dialog, 200, false, clock.get()), listener.events.takeNext())
        driver.inbound.add(SipDriver.Notice.Confirmed(dialog.id))
        driver.inbound.add(SipDriver.Notice.Media(dialog.id, true))
        listener.events.assertQuiet()
        assertFalse(adapter.isUsable(sid, dialog), "No answer was sent: there is no dialog to carry sound")
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 487))
        assertEquals(Ended(dialog, SipEnd.CANCEL_BEFORE_200, clock.get()), listener.events.takeNext())
    }

    @Test
    fun `180 and 200 are not sent once the settings are no longer in force`() = withAdapter {
        val dialog = offered()
        configured.set(false)
        assertTrue(adapter.replyIncoming(dialog, sid, 180))
        assertEquals(Reply(dialog, 180, false, clock.get()), listener.events.takeNext())
        assertFalse(adapter.replyIncoming(dialog, sid, 200), "It never rang")
        driver.sent.assertQuiet()

        // A refusal is still sent: the caller is not left waiting.
        assertTrue(adapter.replyIncoming(dialog, sid, 480))
        assertEquals(Answer(dialog.id, 480), driver.sent.takeNext())
        assertEquals(Reply(dialog, 480, true, clock.get()), listener.events.takeNext())

        configured.set(true)
        val next = offered()
        ring(next)
        configured.set(false)
        assertTrue(adapter.replyIncoming(next, sid, 200))
        assertEquals(Reply(next, 200, false, clock.get()), listener.events.takeNext())
        driver.sent.assertQuiet()
    }

    @Test
    fun `a 180 that the stack does not send binds nothing to answer`() = withAdapter {
        val dialog = offered()
        driver.unsendable += 180

        assertTrue(adapter.replyIncoming(dialog, sid, 180))
        assertEquals(Answer(dialog.id, 180), driver.sent.takeNext())
        assertEquals(Reply(dialog, 180, false, clock.get()), listener.events.takeNext())
        assertFalse(adapter.replyIncoming(dialog, sid, 200))
        assertTrue(adapter.isIncomingLive(dialog), "Until the bridge refuses or closes it")
        assertTrue(adapter.closeIncoming(dialog))
        assertEquals(Answer(dialog.id, 480), driver.sent.takeNext())
    }

    @Test
    fun `closing is one action for this call only - 480 before an answer, a BYE after it - and may be repeated`() = withAdapter {
        val waiting = offered()
        val other = offered(message("<sip:desk@$domain>;tag=2"))
        assertFalse(adapter.closeIncoming(SipDialog("office", "rx:9")))

        assertTrue(adapter.closeIncoming(waiting))
        assertFalse(adapter.isIncomingLive(waiting))
        assertTrue(adapter.closeIncoming(waiting), "Idempotent")
        assertFalse(adapter.replyIncoming(waiting, sid, 180) || adapter.replyIncoming(waiting, null, 404))
        assertEquals(Answer(waiting.id, 480), driver.sent.takeNext())
        driver.sent.assertQuiet()
        assertTrue(adapter.isIncomingLive(other))
        clock.set(20_000)
        driver.inbound.add(SipDriver.Notice.Ended(waiting.id, 480))
        assertEquals(Ended(waiting, SipEnd.LOCAL_END, 20_000), listener.events.takeNext())
        assertFalse(adapter.closeIncoming(waiting), "It is over")

        ring(other)
        answer(other)
        driver.inbound.add(SipDriver.Notice.Confirmed(other.id))
        driver.inbound.add(SipDriver.Notice.Media(other.id, true))
        assertEquals(Media(sid, other, true), listener.events.takeNext())
        assertTrue(adapter.closeIncoming(other))
        assertTrue(adapter.closeIncoming(other))
        assertEquals(Hangup(other.id), driver.sent.takeNext())
        assertEquals(Media(sid, other, false), listener.events.takeNext(), "Sound is withdrawn before anything else")
        assertFalse(adapter.isUsable(sid, other))
        driver.inbound.add(SipDriver.Notice.Ended(other.id, 200))
        assertEquals(Ended(other, SipEnd.LOCAL_END, 20_000), listener.events.takeNext())
        driver.sent.assertQuiet()
        listener.events.assertQuiet()
    }

    @Test
    fun `the bridge's old way of closing a dialog works for this call as well`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        answer(dialog)

        assertTrue(adapter.dispatch(Effect.CloseSip(sid + 1, dialog)))
        assertTrue(adapter.dispatch(Effect.CloseSip(sid, dialog)))

        assertEquals(Hangup(dialog.id), driver.sent.takeNext())
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 200))
        assertEquals(Ended(dialog, SipEnd.LOCAL_END, clock.get()), listener.events.takeNext())
        driver.sent.assertQuiet()
    }

    @Test
    fun `a close that crosses the caller's cancel or BYE does not hide who ended the call`() = withAdapter {
        val waiting = offered()
        driver.beforeNotices = {
            driver.beforeNotices = {}
            adapter.closeIncoming(waiting)
        }
        driver.inbound.add(SipDriver.Notice.Ended(waiting.id, 487))
        assertEquals(Ended(waiting, SipEnd.CANCEL_BEFORE_200, clock.get()), listener.events.takeNext())
        driver.sent.assertQuiet()
    }

    @Test
    fun `a call that is lost with its connection ends once as a loss of the transport`() = withAdapter {
        for (status in listOf(408, 503)) {
            val waiting = offered()
            ring(waiting)
            driver.inbound.add(SipDriver.Notice.Ended(waiting.id, status))
            assertEquals(Ended(waiting, SipEnd.TRANSPORT_LOST, clock.get()), listener.events.takeNext(), "$status before the answer")

            val talking = offered()
            ring(talking)
            answer(talking)
            driver.inbound.add(SipDriver.Notice.Ended(talking.id, status))
            assertEquals(Ended(talking, SipEnd.TRANSPORT_LOST, clock.get()), listener.events.takeNext(), "$status after the answer")
        }
        val unexplained = offered()
        driver.inbound.add(SipDriver.Notice.Ended(unexplained.id, 500))
        assertEquals(Ended(unexplained, SipEnd.TRANSPORT_LOST, clock.get()), listener.events.takeNext())
        listener.events.assertQuiet()
    }

    @Test
    fun `stopping the adapter ends every call that is still there exactly once`() {
        lateinit var first: SipDialog
        lateinit var second: SipDialog
        lateinit var seen: LinkedBlockingQueue<Any>
        lateinit var adapter: SipAdapter
        withAdapter {
            first = offered()
            second = offered(message("<sip:desk@$domain>;tag=2"))
            ring(second)
            seen = listener.events
            adapter = this.adapter
        }
        val ends = listOf(seen.takeNext(), seen.takeNext()).filterIsInstance<Ended>()
        assertEquals(setOf(first to SipEnd.LOCAL_END, second to SipEnd.LOCAL_END), ends.map { it.dialog to it.reason }.toSet())
        assertNull(seen.poll(60, TimeUnit.MILLISECONDS))
        assertFalse(adapter.isIncomingLive(first) || adapter.replyIncoming(first, sid, 180) || adapter.closeIncoming(second))
    }

    @Test
    fun `a failure of the SIP stack ends the call as a loss of the transport`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        driver.failing = true
        assertEquals(false, listener.registrations.takeNext())
        assertEquals(Ended(dialog, SipEnd.TRANSPORT_LOST, clock.get()), listener.events.takeNext())
        assertFalse(adapter.isIncomingLive(dialog))
    }

    @Test
    fun `a slow activity log holds back neither the SIP thread nor the next refusal`() = withAdapter {
        val release = CountDownLatch(1)
        recording = { release.await(5, TimeUnit.SECONDS) }
        try {
            val first = incoming(message("<sip:anonymous@$domain>"))
            val second = incoming(message("<sip:guest@$domain>"))
            assertEquals(Answer(first, 403), driver.sent.takeNext())
            assertEquals(Answer(second, 403), driver.sent.takeNext())
            val dialog = offered()
            ring(dialog)
            assertNull(journal.poll(60, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
        }
        assertTrue(journal.takeNext().message.orEmpty().endsWith("Личность звонящего не подтверждена."))
        assertTrue(journal.takeNext().message.orEmpty().endsWith("Учётке запрещено звонить через телефон-сервер."), "In order")
    }

    // --- The registration's connection ---------------------------------------------------------------------------------

    @Test
    fun `a registration that moves after the 180 ends the call at once as a loss of the transport - no 200 is taken or sent`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        // The registration's connection is no longer the one that brought the call. The stack still has the call.
        driver.unbound += dialog.id
        assertFalse(adapter.isIncomingLive(dialog), "Ahead of any notice: nobody dials a number for this call now")
        assertFalse(adapter.replyIncoming(dialog, sid, 200))
        clock.set(16_000)
        driver.inbound.add(SipDriver.Notice.Unbound(dialog.id))

        assertEquals(Ended(dialog, SipEnd.TRANSPORT_LOST, 16_000), listener.events.takeNext())
        assertEquals(Answer(dialog.id, 480), driver.sent.takeNext(), "The stack lets the call go")
        // Whatever the stack says of that call afterwards, it has ended once.
        driver.inbound.add(SipDriver.Notice.Unbound(dialog.id))
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 480))
        driver.inbound.add(SipDriver.Notice.Registration(false))
        assertEquals(false, listener.registrations.takeNext())
        listener.events.assertQuiet()
        driver.sent.assertQuiet()
        assertFalse(adapter.closeIncoming(dialog) || adapter.replyIncoming(dialog, sid, 486) || adapter.isIncomingLive(dialog))
    }

    @Test
    fun `a 200 in the queue when the registration moves is reported as not sent, then comes the one end`() = withAdapter {
        val dialog = offered()
        ring(dialog)
        val queued = LinkedBlockingQueue<Boolean>()
        driver.beforeNotices = {
            driver.beforeNotices = {}
            queued.add(adapter.replyIncoming(dialog, sid, 200))
            driver.unbound += dialog.id
        }
        driver.inbound.add(SipDriver.Notice.Unbound(dialog.id))

        assertEquals(true, queued.takeNext())
        assertEquals(Reply(dialog, 200, false, clock.get()), listener.events.takeNext())
        assertEquals(Ended(dialog, SipEnd.TRANSPORT_LOST, clock.get()), listener.events.takeNext())
        assertEquals(Answer(dialog.id, 480), driver.sent.takeNext())
        driver.sent.assertQuiet()
        listener.events.assertQuiet()
    }

    @Test
    fun `losing the registration ends every incoming call once as a loss of the transport - a talking one too`() = withAdapter {
        val ringing = offered()
        ring(ringing)
        val talking = offered(message("<sip:desk@$domain>;tag=2"))
        ring(talking, sid + 1)
        answer(talking, sid + 1)
        driver.inbound.add(SipDriver.Notice.Confirmed(talking.id))
        driver.inbound.add(SipDriver.Notice.Media(talking.id, true))
        assertEquals(Media(sid + 1, talking, true), listener.events.takeNext())
        // A call that Robby rings out is not an incoming one: it goes on as before.
        assertTrue(adapter.dispatch(Effect.Invite(7, "mobile")))
        val out = driver.sent.takeNext() as Invite

        clock.set(30_000)
        driver.inbound.add(SipDriver.Notice.Registration(false))

        assertEquals(false, listener.registrations.takeNext())
        assertEquals(Ended(ringing, SipEnd.TRANSPORT_LOST, 30_000), listener.events.takeNext())
        assertEquals(Media(sid + 1, talking, false), listener.events.takeNext(), "Sound is withdrawn first")
        assertEquals(Ended(talking, SipEnd.TRANSPORT_LOST, 30_000), listener.events.takeNext())
        assertFalse(adapter.isIncomingLive(ringing) || adapter.isIncomingLive(talking) || adapter.isUsable(sid + 1, talking))
        assertEquals(listOf<Any>(Answer(ringing.id, 480), Hangup(talking.id)), listOf(driver.sent.takeNext(), driver.sent.takeNext()))
        assertFalse(adapter.replyIncoming(ringing, sid, 200) || adapter.closeIncoming(talking))

        for (dialog in listOf(ringing, talking)) {
            driver.inbound.add(SipDriver.Notice.Unbound(dialog.id))
            driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 503))
        }
        driver.inbound.add(SipDriver.Notice.Provisional(out.token))
        assertEquals(Event.SipProvisional(7, "mobile"), listener.events.takeNext())
        listener.events.assertQuiet()
        driver.sent.assertQuiet()
    }

    @Test
    fun `a call that Robby has refused itself is not turned into a loss of the transport`() = withAdapter {
        val dialog = offered()
        assertTrue(adapter.replyIncoming(dialog, null, 486))
        assertEquals(Answer(dialog.id, 486), driver.sent.takeNext())
        assertEquals(Reply(dialog, 486, true, clock.get()), listener.events.takeNext())

        driver.inbound.add(SipDriver.Notice.Unbound(dialog.id))

        assertEquals(Ended(dialog, SipEnd.LOCAL_END, clock.get()), listener.events.takeNext())
        driver.sent.assertQuiet()
    }

    // --- Answers in the queue ------------------------------------------------------------------------------------------

    /** Asks for [status] and for the close back to back, before the SIP thread gets to either. */
    private fun Fixture.replyThenClose(dialog: SipDialog, wireSid: Long?, status: Int) {
        val asked = LinkedBlockingQueue<Pair<Boolean, Boolean>>()
        driver.beforeNotices = {
            driver.beforeNotices = {}
            asked.add(adapter.replyIncoming(dialog, wireSid, status) to adapter.closeIncoming(dialog))
        }
        driver.inbound.add(SipDriver.Notice.Registration(true)) // Nothing new: it only lets the SIP thread run the above.
        assertEquals(true to true, asked.takeNext())
    }

    @Test
    fun `a 200 still in the queue when the call is closed is never sent - the call is refused, not answered and hung up`() = withAdapter {
        val dialog = offered()
        ring(dialog)

        replyThenClose(dialog, sid, 200)

        assertEquals(Reply(dialog, 200, false, clock.get()), listener.events.takeNext())
        assertEquals(Answer(dialog.id, 480), driver.sent.takeNext())
        driver.sent.assertQuiet()
        driver.inbound.add(SipDriver.Notice.Confirmed(dialog.id))
        driver.inbound.add(SipDriver.Notice.Media(dialog.id, true))
        driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 480))
        assertEquals(Ended(dialog, SipEnd.LOCAL_END, clock.get()), listener.events.takeNext())
        listener.events.assertQuiet()
        driver.sent.assertQuiet()
    }

    @Test
    fun `closing gives up a 180 and a refusal in the queue as well, and says so`() = withAdapter {
        val fresh = offered()
        replyThenClose(fresh, sid, 180)
        assertEquals(Reply(fresh, 180, false, clock.get()), listener.events.takeNext())
        assertEquals(Answer(fresh.id, 480), driver.sent.takeNext())

        val rung = offered()
        ring(rung)
        replyThenClose(rung, sid, 486)
        assertEquals(Reply(rung, 486, false, clock.get()), listener.events.takeNext())
        assertEquals(Answer(rung.id, 480), driver.sent.takeNext())

        for (dialog in listOf(fresh, rung)) {
            driver.inbound.add(SipDriver.Notice.Ended(dialog.id, 480))
            assertEquals(Ended(dialog, SipEnd.LOCAL_END, clock.get()), listener.events.takeNext())
        }
        driver.sent.assertQuiet()
        listener.events.assertQuiet()
    }

    // --- The log of refusals -------------------------------------------------------------------------------------------

    private fun lostRefusals(count: Int) = Run(
        "reverse-bridge", "Обратный мост", time, RunStatus.FAILED,
        "Обратный мост: отклонено входящих вызовов — $count; записать подробности не удалось.", id = 1,
    )

    @Test
    fun `refusals that do not fit while the log is stuck are counted and told in one line once it writes again`() = withAdapter {
        val release = CountDownLatch(1)
        recording = { release.await(5, TimeUnit.SECONDS) }
        try {
            // One is being written, the queue holds 64 more, and 5 do not fit.
            repeat(70) { assertEquals(Answer(incoming(message("<sip:guest@$domain>;tag=$it")), 403), driver.sent.takeNext(), "The SIP thread never waits: $it") }
            journal.assertQuiet()
        } finally {
            release.countDown()
        }

        val detail = "Обратный мост: guest → $number; 0 с. Учётке запрещено звонить через телефон-сервер."
        assertEquals(detail, journal.takeNext().message)
        assertEquals(lostRefusals(5), journal.takeNext(), "Neither who called nor what number: there is nowhere to take them from")
        repeat(64) { assertEquals(detail, journal.takeNext().message, "$it") }
        journal.assertQuiet()

        // The count starts anew.
        incoming(message("<sip:guest@$domain>"))
        assertEquals(detail, journal.takeNext().message)
        journal.assertQuiet()
    }

    @Test
    fun `a refusal that the log does not take is counted too and told with the next line that it takes`() = withAdapter {
        val attempts = CountDownLatch(2)
        recording = {
            attempts.countDown()
            error("Synthetic: the log is not there")
        }
        repeat(2) { assertEquals(Answer(incoming(message("<sip:anonymous@$domain>")), 403), driver.sent.takeNext()) }
        assertTrue(attempts.await(3, TimeUnit.SECONDS))
        journal.assertQuiet()

        recording = {}
        incoming(message("<sip:guest@$domain>"))

        assertTrue(journal.takeNext().message.orEmpty().endsWith("Учётке запрещено звонить через телефон-сервер."))
        assertEquals(lostRefusals(2), journal.takeNext())
        journal.assertQuiet()
    }

    @Test
    fun `a From whose parameter is given twice is nobody`() = withAdapter {
        val token = incoming(message("<sip:office@$domain>;tag=1;tag=2"))

        assertEquals(Answer(token, 403), driver.sent.takeNext())
        assertEquals("Обратный мост: не установлен → $number; 0 с. Личность звонящего не подтверждена.", journal.takeNext().message)
        listener.events.assertQuiet()
    }

    @Test
    fun `nothing of a call is written to logcat or the console, and the SIP stack's own log stays off`() {
        val sources = File("src/main/kotlin/com/sbkubric/robby/applets/sip").listFiles().orEmpty().toList() +
            listOf("bridge/DialRules.kt", "bridge/SipDirectory.kt", "applets/SipApplet.kt", "applets/ExternalModuleApplet.kt")
                .map { File("../core/src/main/kotlin/com/sbkubric/robby/core", it) } +
            listOf("applets/bridge/CallSettings.kt", "applets/bridge/CallSettingsStore.kt", "ui/settings/CallSettingsScreen.kt", "ui/editor/EditorScreen.kt")
                .map { File("src/main/kotlin/com/sbkubric/robby", it) }
        assertTrue(sources.size > 12 && sources.all { it.isFile }, sources.filterNot { it.isFile }.toString())
        val printing = Regex("""\bLog\.[a-z]+\(|\bprintln\(|printStackTrace|System\.(out|err)|\bTimber\b|android\.util\.Log""")
        for (file in sources) assertEquals(null, printing.find(file.readText())?.value, file.name)

        val driver = File("src/main/kotlin/com/sbkubric/robby/applets/sip/Pjsua2Driver.kt").readText()
        assertTrue("msgLogging = 0; level = 0; consoleLevel = 0" in driver)
        // The message is read where it arrives and is not kept: no field or queue holds it.
        assertEquals(1, Regex("""wholeMsg""").findAll(driver).count())
        assertFalse("pjRxData" in driver || "lastReason" in driver || "remoteUri" in driver || "callIdString" in driver)
    }

    @Test
    fun `the adapter's README names no script that the tree does not have`() {
        val scripts = Regex("""tools/sip/[\w.-]+\.sh""").findAll(File("../tools/sip/README.md").readText()).map { it.value }.toSet()
        for (script in scripts) assertTrue(File("..", script).isFile, script)
    }

    @Test
    fun `what the adapter keeps of a call prints neither the login nor the number`() {
        val invite = SipInvite.read(message(), domain)
        val notice = SipDriver.Notice.Incoming("rx:1", invite, true)
        for (text in listOf(invite.toString(), notice.toString(), rules.toString())) {
            assertFalse("office" in text || "3000000000" in text || "9000000000" in text, text)
        }
    }

    @Test
    fun `a listener of the previous version needs no new methods, and an adapter without settings lets nobody in`() {
        val old = object : SipAdapter.Listener {
            override fun onRegistrationChanged(registered: Boolean) = Unit
            override fun onEvent(event: Event) = Unit
            override fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean) = Unit
            override fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean) = Unit
            override fun audioCounters(callId: Long): BridgeAudioCounters? = null
        }
        val driver = Driver()
        val adapter = SipAdapter(SipConfig(File("/unused/test.pem"), "not-a-credential"), old) { driver }
        try {
            assertTrue(adapter.start())
            driver.inbound.add(SipDriver.Notice.Incoming("rx:1", SipInvite.read(message(), domain), true))
            assertEquals(Answer("rx:1", 403), driver.sent.poll(3, TimeUnit.SECONDS))
        } finally {
            adapter.close()
            adapter.termination.toCompletableFuture().get(3, TimeUnit.SECONDS)
        }
    }
}
