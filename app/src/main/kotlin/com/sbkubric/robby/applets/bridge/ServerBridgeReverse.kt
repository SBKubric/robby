package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.LiveSip
import com.sbkubric.robby.core.bridge.ReverseCall
import com.sbkubric.robby.core.bridge.ReverseSession
import com.sbkubric.robby.core.bridge.ReverseSession.Target
import com.sbkubric.robby.core.bridge.SipEnd
import com.sbkubric.robby.core.engine.Event as TriggerEvent
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

/** Who may call which number from the phone; both adapters judge by the same revision of the settings. */
internal class ReverseRights(val mayCall: (String) -> Boolean, val canonical: (String) -> String?, val allowed: (String) -> Boolean)

/** What a reverse bridge needs of the module's channel. Nothing waits. */
internal interface ReverseModule {
    val ready: Boolean
    fun quiet(): Boolean
    fun bind(): Target?
    fun release(target: Target)
    fun dispatch(channel: Long, effect: Effect): Boolean
    fun holdsBack(channel: Long, deadline: Long): Boolean
}

/** What it needs of SIP. Nothing waits. */
internal interface ReverseSip {
    fun reply(dialog: SipDialog, sid: Long?, status: Int): Boolean
    fun close(dialog: SipDialog)
    fun isLive(dialog: SipDialog): Boolean
    fun dispatch(effect: Effect): Boolean
}

/**
 * Calls from the phone among the adapters of one [ServerBridge]: puts everything that happens into the bridge's one queue
 * [events] and keeps the timers.
 */
internal class ServerBridgeReverse(
    private val scope: CoroutineScope, private val events: SendChannel<() -> Unit>, private val module: ReverseModule, private val sip: ReverseSip,
    private val updates: FirmwareUpdate, private val rights: ReverseRights, private val configured: () -> Boolean, private val calm: () -> Boolean,
    private val clock: () -> Long, private val handle: suspend (TriggerEvent) -> List<Run>, private val add: suspend (Run) -> Run,
    private val complete: (Run) -> Unit,
    /** How long a timer may sleep without looking at [clock]. */
    private val maxWaitMillis: Long = 250,
) : ReverseSession.Ports {
    val session = ReverseSession(this, clock, Instant::now)

    override fun configured() = configured.invoke()
    override fun mayCall(login: String) = rights.mayCall(login)
    override fun canonical(number: String) = rights.canonical(number)
    override fun allowed(canonical: String) = rights.allowed(canonical)
    override fun phoneCalm() = calm()
    override fun reserve(owner: Long) = updates.reserveReverse(owner)
    override fun free(owner: Long) = updates.bridgeOver(owner)
    override fun limit(owner: Long, until: Long) = updates.limitReverse(until, owner)
    override fun moduleReady() = module.ready
    override fun moduleQuiet() = module.quiet()
    override fun dialling() = updates.dialling()
    override fun bind() = module.bind()
    override fun release(target: Target) = module.release(target)
    override fun toModule(channel: Long, effect: Effect) = module.dispatch(channel, effect)
    override fun toSip(effect: Effect) = sip.dispatch(effect)
    override fun reply(dialog: SipDialog, sid: Long?, status: Int) = sip.reply(dialog, sid, status)
    override fun close(dialog: SipDialog) = sip.close(dialog)
    override fun isLive(dialog: SipDialog) = sip.isLive(dialog)
    override fun update(run: Run) = complete(run)

    override fun schedule(channel: Long?, deadline: Long) {
        scope.launch {
            // Android's clock goes on while the processor sleeps and delay() does not.
            while (true) delay((deadline - clock()).takeIf { it > 0 }?.coerceAtMost(maxWaitMillis) ?: break)
            // Whatever the module has said in time goes first: then it is in the queue already, before this.
            while (channel != null && module.holdsBack(channel, deadline)) delay(HELD_BACK_MS)
            post { session.wake(deadline) }
        }
    }

    override fun decide(offer: LiveSip) {
        scope.launch {
            var runs = emptyList<Run>()
            try {
                val values = mapOf("sip.caller" to offer.caller, "sip.number" to offer.number)
                runs = handle(TriggerEvent("sip.incoming", values, Instant.now(), liveSip = offer))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No row has come of it, so the call gets its own.
            } finally {
                post { session.decided(offer.dialog, runs) }
            }
        }
    }

    override fun record(run: Run) {
        // Even if the bridge is closing: this is all that is left of the call.
        scope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) { runCatching { add(run) } }
        }
    }

    fun onIncoming(offer: LiveSip) = post { session.offer(offer) }
    fun onReply(dialog: SipDialog, status: Int, sent: Boolean, at: Long) = post { session.replied(dialog, status, sent, at) }
    fun onEnded(dialog: SipDialog, reason: SipEnd, at: Long) = post { session.sipEnded(dialog, reason, at) }
    fun onEvent(channel: Long, event: Event) = post { session.onEvent(channel, event) }
    fun onLost(channel: Long) {
        session.limitLost(channel) // Not in the queue, which may hang.
        post { session.moduleLost(channel) }
    }
    fun onMediaReady(target: Target, ready: Boolean) = post { session.moduleMedia(target, ready) }
    fun onAudioStarted(target: Target, started: Boolean) = post { session.moduleStarted(target, started) }

    /** At once: from now on a call keeps the line only for the module's own hangup, whatever hangs here. */
    fun limitLease() = updates.limitReverse(clock() + ReverseCall.DRAIN_MS)

    /** For a bridge that closes: ends the present call and gives it the time for that. */
    suspend fun retire() {
        limitLease() // Again, for a call that has come since. The first limit of a call stays.
        session.cancel()
        // A call from the phone may take the module longer to end; the session keeps the time.
        withTimeoutOrNull(RETIRE_MS) { session.awaitTold() }
        withTimeoutOrNull(SIP_END_MS) { session.awaitSipOver() }
    }

    private fun post(action: () -> Unit) { events.trySend(action) }

    private companion object {
        const val HELD_BACK_MS = 5L
        const val RETIRE_MS = 34_000L
        const val SIP_END_MS = 1_000L
    }
}
