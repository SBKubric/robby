package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.CallBridge.MediaWait
import org.junit.Assert.assertEquals
import org.junit.Test

class Pjsua2IceTest {
    @Test fun nonIceAnswerResetsTransportToInitButRequiresFreshProtectedPackets() {
        val dump = """
              #0 audio PCMU @8kHz, sendrecv, peer=192.0.2.1:1234
                 SRTP status: Active Crypto-suite: AES_CM_128_HMAC_SHA1_80
                 ICE role: Unknown, state: Candidate Gathering, comp_cnt: 2
        """.trimIndent()
        val gate = Pjsua2MediaGate()
        val stream = Pjsua2AudioStream(0, 7)
        assertEquals(MediaWait.NO_RTP_PLAIN, gate.check(dump, stream) { 20L }) // early media alone is not evidence
        assertEquals(MediaWait.NO_RTP_PLAIN, gate.check(dump, stream) { 20L })
        assertEquals(null, gate.check(dump, stream) { 21L })
        assertEquals(MediaWait.NO_RTP_PLAIN, gate.check(dump, stream.copy(slot = 8)) { 22L })
        assertEquals(MediaWait.SRTP_INACTIVE, gate.check(dump.replace("Active", "Not active"), stream) { 23L })
        assertEquals(MediaWait.ICE_UNEXPECTED, gate.check(dump.replace("Unknown", "Controlling"), stream) { 24L })
        assertEquals(
            MediaWait.ICE_UNEXPECTED,
            gate.check(dump.replace("Candidate Gathering", "Negotiation Failed"), stream) { 25L },
        )
        assertEquals(MediaWait.NO_RTP_PLAIN, gate.check(dump, stream) { 26L })
        assertEquals(null, gate.check(dump, stream) { 27L })
        gate.reset()
        assertEquals(MediaWait.NO_RTP_PLAIN, gate.check(dump, stream) { 28L })
    }

    @Test fun everyRefusalNamesItsOwnCauseAndASelectedPairStillNeedsFreshPackets() {
        fun dump(state: String, role: String = "Controlling", components: Int = 2) = """
            [CONFIRMED] To: <sip:recipient@example.invalid>
              #0 audio PCMU @8kHz, sendrecv, peer=192.0.2.1:1234
                 SRTP status: Active Crypto-suite: AES_CM_128_HMAC_SHA1_80
                 ICE role: $role, state: $state, comp_cnt: $components
              #1 audio PCMA @8kHz, sendrecv, peer=192.0.2.2:2345
                 ICE role: Controlled, state: Negotiation Success, comp_cnt: 2
        """.trimIndent()
        val gate = Pjsua2MediaGate()
        fun check(report: String, index: Int = 0, packets: Long = 0) =
            gate.check(report, Pjsua2AudioStream(index, 7)) { packets }
        assertEquals(MediaWait.ICE_RUNNING, check(dump("Negotiation In Progress")))
        assertEquals(MediaWait.ICE_FAILED, check(dump("Negotiation Failed")))
        assertEquals(MediaWait.ICE_UNEXPECTED, check(dump("Negotiation Success", components = 0)))
        // Connectivity checks prove a path, not that the recipient's audio arrives.
        assertEquals(MediaWait.NO_RTP, check(dump("Negotiation Success"), packets = 5))
        assertEquals(MediaWait.NO_RTP, check(dump("Negotiation Success"), packets = 5))
        assertEquals(null, check(dump("Negotiation Success"), packets = 6))
        // A wait caused by ICE itself discards the packet baseline.
        assertEquals(MediaWait.ICE_RUNNING, check(dump("Negotiation In Progress"), packets = 9))
        assertEquals(MediaWait.NO_RTP, check(dump("Negotiation Success"), packets = 9))
        val noSession = dump("Candidate Gathering Complete", role = "Unknown")
        gate.reset()
        assertEquals(MediaWait.NO_RTP_PLAIN, check(noSession))
        assertEquals(null, check(noSession, packets = 3))
        assertEquals(MediaWait.ICE_UNEXPECTED, check(dump("Candidate Gathering Complete")))
        assertEquals(MediaWait.ICE_ABSENT, check(dump("Negotiation Success"), 2))
        assertEquals(MediaWait.ICE_ABSENT, check("  #0 audio PCMU @8kHz, sendrecv"))
        assertEquals(
            MediaWait.SRTP_INACTIVE,
            check(dump("Negotiation Success").replace("SRTP status: Active", "SRTP status: Not active")),
        )
    }
}
