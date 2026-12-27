package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.BytePipe
import com.sbkubric.robby.applets.module.ContractModule
import com.sbkubric.robby.applets.module.ModuleLink
import com.sbkubric.robby.applets.sip.Pjsua2AudioStream
import com.sbkubric.robby.applets.sip.Pjsua2MediaState
import com.sbkubric.robby.applets.sip.Pjsua2MediaState.Transition
import com.sbkubric.robby.applets.sip.SipAdapter
import com.sbkubric.robby.applets.sip.SipConfig
import com.sbkubric.robby.applets.sip.SipDriver
import com.sbkubric.robby.applets.sip.SipPcm
import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.applets.CallWatch
import com.sbkubric.robby.core.applets.CallWatchStore
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import com.sbkubric.robby.core.bridge.BridgeAudioCounters
import com.sbkubric.robby.core.bridge.BridgeSession
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.engine.LiveStart
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunAction
import com.sbkubric.robby.core.log.RunStatus
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The right to answer GSM, from the SIP stack to the module: both real adapters and the session between them. Events
 * wait in a queue, as they do in [ServerBridge]; here only the test delivers them.
 */
class AnswerRightTest {
    private val now = AtomicLong(100)
    private val watch = CallWatch(object : CallWatchStore {
        private var saved: CallWatch.Ringing? = null
        override fun load() = saved
        override fun save(ringing: CallWatch.Ringing?) { saved = ringing }
    }) { null }
    private val run = Run(
        "home", "Дом", Instant.EPOCH, RunStatus.FAILED, null, id = 19,
        actions = listOf(RunAction(ExternalModuleApplet.BRIDGE, mapOf(ExternalModuleApplet.RECIPIENTS to "all"))),
    )
    private val token = byteArrayOf(0x12, 0x34, 0x56, 0x78)
    private val stream = Pjsua2AudioStream(0, 3)
    private val events = LinkedBlockingQueue<() -> Unit>()
    private val results = mutableListOf<Run>()
    private val moduleReady = CountDownLatch(1)
    private val registered = CountDownLatch(1)
    /** The SIP adapter has told about the end or the silence of the winner; whether anyone has listened is another matter. */
    private val lossReported = CountDownLatch(1)
    private val toModule = BytePipe().apply { timeoutMillis = 2_000 }
    private val toPhone = BytePipe()
    private val module = ContractModule(toModule.input, toPhone.output)
    private val driver = object : SipDriver {
        val invited = LinkedBlockingQueue<String>()
        val inbound = LinkedBlockingQueue<SipDriver.Notice>()
        override fun start(config: SipConfig) { inbound.add(SipDriver.Notice.Registration(true)) }
        override fun invite(token: String, recipient: String) { invited.add(token) }
        override fun poll() = listOfNotNull(inbound.poll(5, TimeUnit.MILLISECONDS))
        override fun hangup(token: String) = Unit
        override fun attach(token: String, pcm: SipPcm) { inbound.add(SipDriver.Notice.Attached(token, pcm, true)) }
        override fun detach(token: String, pcm: SipPcm) = Unit
        /** The state that the real driver keeps for a call; a test moves it as the native stack would. */
        val media = Pjsua2MediaState(1_000)
        override fun canCarrySound(token: String) = media.flows
        override fun close() = Unit
    }
    private val sip = SipAdapter(SipConfig(File("/unused/test.pem"), "not-a-credential"), object : SipAdapter.Listener {
        override fun onRegistrationChanged(registered: Boolean) = this@AnswerRightTest.registered.countDown()
        override fun onEvent(event: Event) {
            events.add { session.onEvent(event) }
            if (event is Event.SipEnded) lossReported.countDown()
        }
        override fun onMediaReady(callId: Long, dialog: SipDialog, ready: Boolean) {
            events.add { session.sipMedia(callId, dialog, ready) }
            if (!ready) lossReported.countDown()
        }
        override fun onAudioStarted(callId: Long, dialog: SipDialog, started: Boolean) {
            events.add { session.sipStarted(callId, dialog, started) }
        }
        override fun audioCounters(callId: Long): BridgeAudioCounters? = null
    }) { driver }
    private val link = ModuleLink(
        toPhone.input, toModule.output, { toModule.close(); toPhone.close() }, now::get,
        onReady = { if (it) moduleReady.countDown() }, onEvent = { events.add { session.onEvent(it) } },
        mayAnswer = { session.mayAnswer(it) }, maxWaitMillis = 5,
        onMediaReady = { id, ready -> events.add { session.moduleMedia(id, ready) } },
        onAudioStarted = { id, started -> events.add { session.moduleStarted(id, started) } },
    )
    private val session: BridgeSession = BridgeSession(
        SipDirectory(listOf(SipAccount("office", "Офис"))), 25_000, now::get, watch::isCurrent,
        { sip.isRegistered }, sip::isUsable, { link.isReady }, link::bind, link::release, sip::dispatch, link::dispatch,
        schedule = {}, complete = { results += it },
    )

    @AfterTest
    fun stop() {
        link.close()
        sip.close()
        sip.termination.toCompletableFuture().get(3, TimeUnit.SECONDS)
    }

    private fun deliverNext() = assertNotNull(events.poll(2, TimeUnit.SECONDS), "Missing event").invoke()

    /** Up to the module's consent to ATA: it is the next event in the queue. */
    private fun checked(): Pair<Long, String> {
        assertTrue(sip.start())
        assertTrue(registered.await(2, TimeUnit.SECONDS))
        thread(isDaemon = true) { link.serve() }
        module.shake()
        module.send("call", 0, ByteArray(6))
        module.send("call", 0, byteArrayOf(1) + token + byteArrayOf(0))
        module.send("hfp", 0, byteArrayOf(1))
        assertTrue(moduleReady.await(2, TimeUnit.SECONDS))
        val ring = runBlocking {
            watch.receive(CallState.RINGING, null, Instant.EPOCH, numberExpected = false, elapsedMillis = now::get)()
        }.single()
        assertEquals(LiveStart.Accepted, session.tryStart(ring, run))
        val leg = assertNotNull(driver.invited.poll(2, TimeUnit.SECONDS))
        driver.inbound.add(SipDriver.Notice.Confirmed(leg))
        assertEquals(Transition.READY, driver.media.update(stream, 0))
        driver.inbound.add(SipDriver.Notice.Media(leg, true))
        repeat(2) { deliverNext() }
        val id = assertNotNull(ring.liveCall).id
        assertContentEquals(token, module.expect("check", id))
        return id to leg
    }

    /** A confirmation of someone's sound occupies the writer, so a command has to wait. */
    private fun occupyWriter() {
        toModule.held = true
        module.sendSound(99, 0, ByteArray(160))
        while (!toPhone.empty) Thread.sleep(2)
        Thread.sleep(30) // The reader notes the time of the arrival.
        now.addAndGet(100)
        toModule.awaitWork()
    }

    private fun SipDriver.Notice.isKnownToTheAdapterOnly() {
        driver.inbound.add(this)
        assertTrue(lossReported.await(2, TimeUnit.SECONDS))
    }

    private fun expectNoAnswer() {
        toModule.timeoutMillis = 150
        assertFailsWith<SocketTimeoutException>("ATA was sent") { module.control() }
        assertNull(link.closure, "Nothing was encoded, so the channel has nothing to lose")
    }

    @Test
    fun `an answer that waited for the writer is sent while its right stands`() {
        val (id) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        toModule.held = false
        assertContentEquals(token, module.expect("answer", id))
    }

    @Test
    fun `the winner's hangup stops an answer that waits, before the bridge hears about it`() {
        val (id, leg) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        SipDriver.Notice.Ended(leg).isKnownToTheAdapterOnly()
        toModule.held = false
        expectNoAnswer()
        while (events.isNotEmpty()) deliverNext()
        assertEquals("Звонок завершён до подключения моста.", results.single().message)
    }

    @Test
    fun `the winner's silence stops an answer that waits as well`() {
        val (id, leg) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        SipDriver.Notice.Media(leg, false).isKnownToTheAdapterOnly()
        toModule.held = false
        expectNoAnswer()
    }

    @Test
    fun `an answer that waits is not sent while the sound is paused`() {
        val (id) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        assertEquals(Transition.PAUSE, driver.media.update(null, 10)) // No notice: the grace period has only begun.
        toModule.held = false
        expectNoAnswer()
    }

    @Test
    fun `an answer that waits is sent if the sound is back by then`() {
        val (id) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        driver.media.update(null, 10)
        assertEquals(false, session.mayAnswer(id))
        driver.media.update(stream, 20)
        assertTrue(session.mayAnswer(id))
        toModule.held = false
        assertContentEquals(token, module.expect("answer", id))
    }

    @Test
    fun `a hangup that only the driver knows about stops an answer that waits`() {
        val (id) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        driver.media.end()
        toModule.held = false
        expectNoAnswer()
        assertEquals(1, lossReported.count, "The adapter has not heard of it yet")
    }

    @Test
    fun `a pause after the answer ends the call no sooner than before`() {
        fun deliverUntil(condition: () -> Boolean) {
            val end = System.nanoTime() + 2_000_000_000
            while (!condition()) {
                assertTrue(System.nanoTime() < end)
                events.poll(5, TimeUnit.MILLISECONDS)?.invoke()
            }
        }
        val (id, leg) = checked()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        module.expect("answer", id)
        module.send("call", 0, byteArrayOf(2) + token + byteArrayOf(1))
        module.send("ack", id, byteArrayOf(5) + token)
        val waits = thread { module.expect("audio_start", id); module.send("ack", id, byteArrayOf(7) + token) }
        deliverUntil { session.audioDialog(id) != null }
        waits.join()

        assertEquals(Transition.PAUSE, driver.media.update(null, 10))
        assertEquals(Transition.NONE, driver.media.update(null, 1_009))
        Thread.sleep(60) // Several rounds of either side.
        while (events.isNotEmpty()) deliverNext()
        assertNotNull(session.audioDialog(id), "The call goes on during the grace period")
        assertTrue(results.isEmpty())
        assertEquals(Transition.LOST, driver.media.update(null, 1_010))
        driver.inbound.add(SipDriver.Notice.Media(leg, false))
        deliverUntil { session.audioDialog(id) == null }
    }

    @Test
    fun `the module's consent delivered before the hangup does not start an answer`() {
        val (id, leg) = checked()
        module.send("ack", id, byteArrayOf(10) + token)
        while (events.isEmpty()) Thread.sleep(2)
        SipDriver.Notice.Ended(leg).isKnownToTheAdapterOnly()
        deliverNext() // The consent. The hangup is the next one.
        expectNoAnswer()
    }

    @Test
    fun `a cancelled call and an expired one lose the right at once`() {
        val (id) = checked()
        occupyWriter()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        assertTrue(session.mayAnswer(id))
        session.cancel()
        toModule.held = false
        expectNoAnswer()
    }

    @Test
    fun `the end of the setup time needs no event either`() {
        val (id) = checked()
        module.send("ack", id, byteArrayOf(10) + token)
        deliverNext()
        module.expect("answer", id)
        assertTrue(session.mayAnswer(id))
        now.addAndGet(5_000)
        assertEquals(false, session.mayAnswer(id))
    }
}
