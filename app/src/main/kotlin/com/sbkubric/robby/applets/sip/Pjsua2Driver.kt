package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.applets.sip.SipDriver.Notice
import com.sbkubric.robby.core.bridge.CallBridge.MediaWait
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import org.pjsip.pjsua2.Account
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.AudioMedia
import org.pjsip.pjsua2.AudioMediaPort
import org.pjsip.pjsua2.AuthCredInfo
import org.pjsip.pjsua2.ByteVector
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.Endpoint
import org.pjsip.pjsua2.EpConfig
import org.pjsip.pjsua2.MediaFormatAudio
import org.pjsip.pjsua2.MediaFrame
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallRedirectedParam
import org.pjsip.pjsua2.OnCallReplaceRequestParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnCallTransferRequestParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.OnRegStateParam
import org.pjsip.pjsua2.OnStreamDestroyedParam
import org.pjsip.pjsua2.OnTransportStateParam
import org.pjsip.pjsua2.TransportConfig
import org.pjsip.pjsua2.pj_ssl_sock_proto.*
import org.pjsip.pjsua2.pjmedia_dir.*
import org.pjsip.pjsua2.pjmedia_format_id.*
import org.pjsip.pjsua2.pjmedia_frame_type.*
import org.pjsip.pjsua2.pjmedia_srtp_keying_method.*
import org.pjsip.pjsua2.pjmedia_srtp_use.*
import org.pjsip.pjsua2.pjmedia_tp_proto.*
import org.pjsip.pjsua2.pjmedia_type.*
import org.pjsip.pjsua2.pjsip_inv_state.*
import org.pjsip.pjsua2.pjsip_redirect_op.*
import org.pjsip.pjsua2.pjsip_status_code.*
import org.pjsip.pjsua2.pjsip_transport_state.*
import org.pjsip.pjsua2.pjsip_transport_type_e.*
import org.pjsip.pjsua2.pjsua_call_media_status.*
import org.pjsip.pjsua2.pjsua_stun_use.*

internal class Pjsua2Driver : SipDriver {
    private var leased = false
    private var endpoint: Endpoint? = null
    private var created = false
    private var account: Account? = null
    private val calls = ConcurrentHashMap<String, Leg>() // Changed by the owner only; read by canCarrySound() and isAlive().
    /** INVITEs that have come so far: the mark of the next one. */
    private var received = 0L
    // Native callbacks defer management/deletion until the owner returns from PJSUA2.
    private val callbacks = ConcurrentLinkedQueue<() -> Unit>()
    private val notices = mutableListOf<Notice>()
    private val registration = Pjsua2Registration(::unbind) { notices += Notice.Registration(it) }
    private var route: Route? = null

    override fun start(config: SipConfig) {
        val ca = config.caFile
        require(ca.isAbsolute && ca.isFile && ca.canRead() && ca.length() > 0) { "Missing SIP trust file" }
        check(inUse.compareAndSet(false, true)) { "PJSUA2 endpoint already running" }
        leased = true
        System.loadLibrary("c++_shared")
        System.loadLibrary("pjsua2")

        val ep = OutboundEndpoint().also { endpoint = it }
        ep.libCreate()
        created = true
        val settings = EpConfig()
        try {
            settings.uaConfig.apply {
                threadCnt = 0
                mainThreadOnly = true
                maxCalls = 32
                userAgent = "Robby"
                stunIgnoreFailure = true
                stunServer.add("$DOMAIN:3478")
            }
            settings.logConfig.apply { msgLogging = 0; level = 0; consoleLevel = 0 }
            settings.medConfig.apply {
                hasIoqueue = false
                threadCnt = 0
                clockRate = 8_000
                sndClockRate = 8_000
                channelCount = 1
                audioFramePtime = 20
                ptime = 20
                noVad = true
                ecTailLen = 0
                sndAutoCloseTime = -1
            }
            ep.libInit(settings)
        } finally { settings.delete() }

        val tlsTransport = TransportConfig()
        val transportId = try {
            tlsTransport.port = 0 // Ephemeral local port; the registrar/proxy port is fixed below.
            tlsTransport.tlsConfig.apply {
                caListFile = ca.absolutePath
                verifyServer = true
                proto = (PJ_SSL_SOCK_PROTO_TLS1_2 or PJ_SSL_SOCK_PROTO_TLS1_3).toLong()
            }
            ep.transportCreate(PJSIP_TRANSPORT_TLS, tlsTransport)
        } finally { tlsTransport.delete() }
        ep.libStart()
        ep.audDevManager().setNullDev()
        enableG711(ep)

        val accSettings = AccountConfig()
        try {
            accSettings.idUri = "sip:robby@$DOMAIN"
            accSettings.regConfig.apply { registrarUri = "sip:$PROXY"; registerOnAdd = false }
            accSettings.sipConfig.apply {
                this.transportId = transportId
                proxies.add("sip:$PROXY;lr")
                val cred = AuthCredInfo("digest", DOMAIN, "robby", 0, config.password)
                try { authCreds.add(cred) } finally { cred.delete() }
            }
            accSettings.natConfig.apply {
                iceEnabled = true
                iceAlwaysUpdate = false
                sipStunUse = PJSUA_STUN_USE_DISABLED
            }
            accSettings.mediaConfig.apply {
                lockCodecEnabled = false
                preserveConfSlot = true
                srtpUse = PJMEDIA_SRTP_MANDATORY
                srtpSecureSignaling = 1 // Verify the TLS next hop; no unencrypted SDES signaling.
                srtpOpt.keyings.apply { clear(); add(PJMEDIA_SRTP_KEYING_SDES) }
                rtcpFbConfig.dontUseAvpf = true
            }
            val outbound = OutboundAccount().also { account = it }
            outbound.create(accSettings, true)
            // Account creation does not propagate an immediate REGISTER failure.
            outbound.setRegistration(true)
        } finally { accSettings.delete() }
    }

    private fun enableG711(ep: Endpoint) {
        val codecs = ep.codecEnum2()
        try {
            val enabled = mutableSetOf<String>()
            for (codec in codecs) {
                val id = codec.codecId
                val priority = when (id) {
                    "PCMU/8000/1" -> 255
                    "PCMA/8000/1" -> 254
                    else -> 0
                }
                if (priority != 0) enabled += id
                ep.codecSetPriority(id, priority.toShort())
            }
            check(enabled.size == 2) { "Required G.711 codecs unavailable" }
        } finally { codecs.delete() }
    }

    override fun invite(token: String, recipient: String) {
        drainCallbacks()
        check(registration.ready) { "Registration transport unavailable" }
        val call = Leg(checkNotNull(account), token)
        calls[token] = call
        val op = CallOpParam(true)
        try {
            op.opt.apply { audioCount = 1; videoCount = 0; textCount = 0 }
            call.makeCall("sip:$recipient@$PROXY", op)
        } catch (e: Exception) {
            calls.remove(token)
            call.delete()
            throw e
        } finally { op.delete() }
    }

    override fun hangup(token: String) {
        // A PJSUA slot can exist before an INVITE is sent (e.g. while gathering ICE).
        val call = calls[token]?.takeIf { !it.ended && it.id >= 0 } ?: return
        val op = CallOpParam()
        try { call.hangup(op) } finally { op.delete() }
    }

    override fun answer(token: String, status: Int): Boolean {
        drainCallbacks()
        val call = calls[token]?.takeIf { it.incoming && !it.ended && it.id >= 0 } ?: return false
        // 180 and 200 go only to the caller whom the current registration's connection has brought.
        if (status < PJSIP_SC_MULTIPLE_CHOICES && (call.unbound || call.carrier?.let(registration::isCurrent) != true)) return false
        val op = CallOpParam(status < PJSIP_SC_MULTIPLE_CHOICES)
        return try {
            op.statusCode = status
            if (status < PJSIP_SC_MULTIPLE_CHOICES) {
                op.opt.apply { audioCount = 1; videoCount = 0; textCount = 0 }
                call.answer(op)
            } else {
                call.hangup(op) // Before a final answer of ours this is the refusal with that status.
            }
            true
        } catch (_: Exception) {
            false
        } finally { op.delete() }
    }

    override fun isAlive(token: String): Boolean = calls[token]?.let { it.incoming && !it.ended && !it.unbound } == true

    /**
     * The registration's connection is not what it was: the calls that it has brought are nobody's from this moment,
     * though the stack still has them. Their owner is told once and lets them go.
     */
    private fun unbind() {
        for (call in calls.values) {
            if (!call.incoming || call.unbound || call.carrier == null) continue
            call.unbound = true
            notices += Notice.Unbound(call.token)
        }
    }

    override fun poll(): List<Notice> {
        check(checkNotNull(endpoint).libHandleEvents(POLL_MS) >= 0) { "SIP event processing failed" }
        drainCallbacks()
        val now = System.nanoTime()
        for (call in calls.values) call.pollMedia(now)
        checkRoute(now)
        return notices.toList().also { notices.clear() }
    }

    private fun drainCallbacks() {
        while (true) (callbacks.poll() ?: break)()
    }

    override fun attach(token: String, pcm: SipPcm) {
        check(route == null) { "Audio already routed" }
        val call = checkNotNull(calls[token])
        check(!call.ended && call.confirmed && call.media.advertised) { "SIP stream unavailable" }
        route = Route(token, pcm)
        call.requestMediaProbe()
    }

    override fun detach(token: String, pcm: SipPcm) {
        val old = route?.takeIf { it.token == token && it.pcm === pcm } ?: return
        route = null
        old.dispose()
    }

    override fun canCarrySound(token: String): Boolean = calls[token]?.media?.flows == true

    private fun checkRoute(now: Long) {
        val path = route?.takeUnless { it.failed } ?: return
        val call = calls[path.token] ?: return
        val spec = call.media.current ?: return
        val port = path.port
        if (port == null || path.spec != spec) {
            linkRoute(path, call, spec, now)
            return
        }
        val resumed = path.suspended
        if (resumed) {
            path.suspended = false
            path.deadline = now + CONNECT_NS
        }
        if (!resumed && path.connected && now - path.nextCheck < 0) return
        path.nextCheck = now + RECHECK_NS
        val present = try {
            val ours = port.portId
            connected(ours, spec.slot) && connected(spec.slot, ours)
        } catch (_: Exception) { false }
        if (present) {
            if (!path.connected || resumed) {
                path.connected = true
                if (path.announced) path.pcm.open()
                else {
                    path.announced = true
                    notices += Notice.Attached(path.token, path.pcm, true)
                }
            }
        } else if (path.connected) {
            // A replacement may have removed edges even if the numeric slot did not change.
            linkRoute(path, call, spec, now)
        } else if (now - path.deadline >= 0) {
            failRoute(path)
        }
    }

    private fun linkRoute(path: Route, call: Leg, spec: Pjsua2AudioStream, now: Long) {
        path.pcm.pause()
        try {
            path.removePort()
            path.spec = spec
            path.connected = false
            path.suspended = false
            path.deadline = now + CONNECT_NS
            val stream = call.getAudioMedia(spec.index)
            try {
                check(stream.portId == spec.slot)
                val port = PcmPort(path.pcm).also { path.port = it }
                port.register()
                port.startTransmit(stream)
                stream.startTransmit(port)
            } finally { stream.delete() }
        } catch (_: Exception) { failRoute(path) }
    }

    private fun failRoute(path: Route) {
        path.failed = true
        path.pcm.close()
        notices += Notice.Attached(path.token, path.pcm, false)
    }

    private fun connected(source: Int, sink: Int): Boolean {
        val info = AudioMedia.getPortInfoFromId(source)
        return try { sink in info.listeners } finally { info.delete() }
    }

    override fun close() {
        if (!leased) return
        var failed = false
        fun cleanup(block: () -> Unit) {
            try { block() } catch (_: Exception) { failed = true }
        }
        route?.let { cleanup(it::dispose) }
        route = null
        val ep = endpoint
        if (ep != null) {
            if (created) {
                cleanup(ep::hangupAllCalls)
                cleanup(::drainCallbacks)
                for (call in calls.values) cleanup(call::delete)
                calls.clear()
                // libDestroy sends unregistration and drains native transactions on the owning thread.
                cleanup { ep.libDestroy() }
                cleanup(::drainCallbacks)
                cleanup { account?.delete() }
            }
            cleanup(ep::delete)
        }
        account = null
        endpoint = null
        callbacks.clear()
        notices.clear()
        leased = false
        if (!failed) inUse.set(false)
        check(!failed) { "PJSUA2 teardown failed" }
    }

    private inner class OutboundEndpoint : Endpoint() {
        override fun onTransportState(prm: OnTransportStateParam) {
            if (!prm.type.startsWith("TLS", ignoreCase = true)) return
            val handle = prm.hnd
            when (prm.state) {
                PJSIP_TP_STATE_CONNECTED -> {
                    val tls = prm.tlsInfo
                    if (!tls.established || tls.verifyStatus != 0L) return
                    val peer = tls.remoteAddr.takeIf { it.isNotEmpty() } ?: return
                    callbacks.add { registration.transport(handle, peer) }
                }
                PJSIP_TP_STATE_DISCONNECTED, PJSIP_TP_STATE_SHUTDOWN, PJSIP_TP_STATE_DESTROY ->
                    callbacks.add { registration.transport(handle, null) }
            }
        }
    }

    private inner class OutboundAccount : Account() {
        override fun onRegState(prm: OnRegStateParam) {
            val ready = prm.status == 0 && prm.code in 200..299 && prm.expiration > 0
            val peer = if (ready) prm.rdata.srcAddress else null
            callbacks.add { registration.response(ready, peer) }
        }

        override fun onIncomingCall(prm: OnIncomingCallParam) {
            // The mark of this INVITE. The stack's slot number is reused, and the SIP Call-ID is the caller's to choose.
            val token = SipAdapter.RECEIVED_PREFIX + ++received
            val call = Leg(this, token, prm.callId)
            calls[token] = call
            // Who calls, the number asked for and where the packet came from are copied out here and now;
            // the message itself, its body and the native data are not kept.
            var invite = SipInvite.UNREADABLE
            var source: String? = null
            try {
                val rdata = prm.rdata
                invite = SipInvite.read(rdata.wholeMsg, DOMAIN)
                source = rdata.srcAddress
            } catch (_: Exception) {
                // Nobody, then: the owner refuses the call.
            }
            callbacks.add {
                // After every change of the connections that the stack reported before this INVITE.
                call.carrier = registration.carrier(source)
                notices += Notice.Incoming(token, invite, call.carrier != null)
            }
        }
    }

    /** A call of either direction: its state, its sound and its end are the same. */
    private inner class Leg : Call {
        val token: String
        /** A call that came to Robby, not one that it rings out. */
        val incoming: Boolean
        /** The registration's connection that brought an incoming call, if it did; the owner thread only. */
        var carrier: Pjsua2Registration.Carrier? = null
        /** That connection is the registration's no more. Set by the owner thread, read by any, never unset. */
        @Volatile var unbound = false

        constructor(account: Account, token: String) : super(account) {
            this.token = token
            incoming = false
        }

        constructor(account: Account, token: String, callId: Int) : super(account, callId) {
            this.token = token
            incoming = true
        }

        var confirmed = false
            private set
        val media = Pjsua2MediaState(RENEGOTIATION_NS)
        val ended: Boolean get() = media.ended
        private val gate = Pjsua2MediaGate()
        private var mediaDirty = true
        private var lastWait: MediaWait? = null
        private var nextMediaProbe = System.nanoTime()

        override fun onCallState(prm: OnCallStateParam) {
            // In DISCONNECTED the native association can disappear as soon as the callback returns.
            val info = try { info } catch (_: Exception) { return }
            // Only keep the numeric status. Reason phrases and SIP headers may contain private data.
            val (state, status) = try { info.state to info.lastStatusCode } finally { info.delete() }
            if (state == PJSIP_INV_STATE_DISCONNECTED) media.end()
            callbacks.add {
                if (calls[token] === this) {
                    when (state) {
                        PJSIP_INV_STATE_EARLY -> notices += Notice.Provisional(token)
                        PJSIP_INV_STATE_CONFIRMED -> {
                            confirmed = true
                            notices += Notice.Confirmed(token)
                            requestMediaProbe()
                        }
                        PJSIP_INV_STATE_DISCONNECTED -> {
                            route?.takeIf { it.token == token }?.pcm?.close()
                            calls.remove(token)
                            delete()
                            notices += Notice.Ended(token, status)
                        }
                    }
                }
            }
        }

        override fun onCallMediaState(prm: OnCallMediaStateParam) {
            callbacks.add { requestMediaProbe() }
        }

        override fun onStreamDestroyed(prm: OnStreamDestroyedParam) {
            callbacks.add { gate.reset(); requestMediaProbe() }
        }

        override fun onCallRedirected(prm: OnCallRedirectedParam): Int = PJSIP_REDIRECT_STOP
        override fun onCallTransferRequest(prm: OnCallTransferRequestParam) { prm.statusCode = PJSIP_SC_FORBIDDEN }
        override fun onCallReplaceRequest(prm: OnCallReplaceRequestParam) { prm.statusCode = PJSIP_SC_FORBIDDEN }

        fun requestMediaProbe() {
            mediaDirty = true
        }

        fun pollMedia(now: Long) {
            // PJSUA2's onCallMediaState only promises an ICE failure notification.
            if (!confirmed || ended || (!mediaDirty && (media.current != null || now - nextMediaProbe < 0))) return
            mediaDirty = false
            nextMediaProbe = now + MEDIA_PROBE_NS
            when (media.update(readAudio(), now)) {
                Pjsua2MediaState.Transition.READY -> notices += Notice.Media(token, true)
                Pjsua2MediaState.Transition.PAUSE -> route?.takeIf { it.token == token }?.let {
                    it.suspended = true
                    it.pcm.pause()
                }
                Pjsua2MediaState.Transition.LOST -> {
                    route?.takeIf { it.token == token }?.pcm?.close()
                    notices += Notice.Media(token, false)
                }
                Pjsua2MediaState.Transition.NONE -> Unit
            }
        }

        private fun pending(reason: MediaWait, keepGate: Boolean = false): Pjsua2AudioStream? {
            // The gate owns its packet baseline; only a wait decided outside it invalidates that baseline.
            if (!keepGate) gate.reset()
            if (lastWait != reason) notices += Notice.Pending(token, reason)
            lastWait = reason
            return null
        }

        private fun readAudio(): Pjsua2AudioStream? = try {
            val ci = info
            try {
                val media = ci.media
                var reason = MediaWait.STREAM
                val stream = (0 until media.size).mapNotNull { i ->
                    val entry = media[i]
                    if (entry.type != PJMEDIA_TYPE_AUDIO || entry.status != PJSUA_CALL_MEDIA_ACTIVE ||
                        entry.dir != PJMEDIA_DIR_ENCODING_DECODING || entry.audioConfSlot < 0
                    ) return@mapNotNull null
                    val details = getStreamInfo(entry.index)
                    try {
                        if (details.proto and PJMEDIA_TP_PROFILE_SRTP == 0) {
                            reason = MediaWait.SRTP
                            return@mapNotNull null
                        }
                        if (details.codecClockRate != 8_000L || details.codecName !in listOf("PCMU", "PCMA")) {
                            reason = MediaWait.CODEC
                            return@mapNotNull null
                        }
                        Pjsua2AudioStream(entry.index.toInt(), entry.audioConfSlot)
                    } finally { details.delete() }
                }.singleOrNull()
                if (stream == null) pending(reason) else {
                    val wait = gate.check(dump(true, ""), stream) {
                        val stats = getStreamStat(stream.index.toLong())
                        try { stats.rtcp.rxStat.pkt } finally { stats.delete() }
                    }
                    if (wait != null) pending(wait, keepGate = true) else stream.also { lastWait = null }
                }
            } finally { ci.delete() }
        } catch (_: Exception) { pending(MediaWait.PROBE) }
    }

    private class Route(val token: String, val pcm: SipPcm) {
        var spec: Pjsua2AudioStream? = null
        var port: PcmPort? = null
        var connected = false
        var announced = false
        var suspended = false
        var failed = false
        var deadline = 0L
        var nextCheck = 0L

        fun removePort() {
            // Removing our own port removes both edges without touching any reused call slot.
            port?.dispose()
            port = null
        }

        fun dispose() {
            pcm.close()
            removePort()
        }
    }

    private class PcmPort(private val pcm: SipPcm) : AudioMediaPort() {
        private val outgoing = ByteVector(SipPcm.FRAME_BYTES, 0.toShort())
        private val tx = ByteArray(SipPcm.FRAME_BYTES)
        private val rx = ByteArray(SipPcm.FRAME_BYTES)

        fun register() {
            val format = MediaFormatAudio()
            try {
                format.init(PJMEDIA_FORMAT_PCM.toLong(), 8_000, 1, 20_000, 16)
                createPort("robby-bridge", format)
            } finally { format.delete() }
        }

        override fun onFrameRequested(frame: MediaFrame) {
            // frame.size is the native destination capacity on entry.
            if (frame.size != SipPcm.FRAME_BYTES.toLong()) {
                frame.size = 0
                frame.type = PJMEDIA_FRAME_TYPE_NONE
                return
            }
            pcm.readForSip(tx)
            for (i in tx.indices) outgoing[i] = (tx[i].toInt() and 0xff).toShort()
            frame.buf = outgoing
            frame.size = SipPcm.FRAME_BYTES.toLong()
            frame.type = PJMEDIA_FRAME_TYPE_AUDIO
        }

        override fun onFrameReceived(frame: MediaFrame) {
            if (frame.type != PJMEDIA_FRAME_TYPE_AUDIO || frame.size != SipPcm.FRAME_BYTES.toLong()) return
            val buf = frame.buf
            if (buf.size != SipPcm.FRAME_BYTES) return
            for (i in rx.indices) rx[i] = buf[i].toByte()
            pcm.offerFromSip(rx)
        }

        fun dispose() {
            detachCallbacks() // Synchronizes with the native media clock before destroying Java data.
            delete()
            outgoing.delete()
            tx.fill(0)
            rx.fill(0)
        }
    }

    private companion object {
        val inUse = AtomicBoolean()
        const val DOMAIN = "sip.sbkubric.com"
        const val PROXY = "$DOMAIN:5061;transport=tls"
        const val POLL_MS = 10L
        const val MEDIA_PROBE_NS = 100_000_000L
        const val RENEGOTIATION_NS = 1_000_000_000L
        const val CONNECT_NS = 1_000_000_000L
        const val RECHECK_NS = 40_000_000L
    }
}
