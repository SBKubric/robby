package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.core.bridge.CallBridge.MediaWait

private val mediaHeader = Regex("""#(\d+)\s+(\w+).*""")
private val iceStatus = Regex("""ICE role: ([^,]+), state: ([^,]+), comp_cnt: (\d+)""")

/** PJSUA2 2.18's MediaTransportInfo does not expose ICE-specific info. Call.dump(true, "") does.
 * Read just the selected media section from pjsua_dump.c; never log the diagnostic string. */
private sealed interface Path {
    /** A usable transport; [silence] is the reason to report until the recipient's packets arrive. */
    data class Open(val silence: MediaWait) : Path
    data class Wait(val reason: MediaWait) : Path
}

private fun audioPath(callDump: String, audioIndex: Int): Path {
    var selected = false
    var secure = false
    for (line in callDump.lineSequence().map(String::trim)) {
        val header = mediaHeader.matchEntire(line)
        if (header != null) {
            if (selected) break
            selected = header.groupValues[1].toIntOrNull() == audioIndex && header.groupValues[2] == "audio"
        } else if (selected) {
            if (line.startsWith("SRTP status:")) secure = line.startsWith("SRTP status: Active Crypto-suite:")
            val (_, role, state, components) = iceStatus.matchEntire(line)?.groupValues ?: continue
            if (!secure) return Path.Wait(MediaWait.SRTP_INACTIVE)
            if ((components.toIntOrNull() ?: 0) <= 0) return Path.Wait(MediaWait.ICE_UNEXPECTED)
            return when (role) {
                "Controlled", "Controlling" -> when (state) {
                    "Negotiation Success" -> Path.Open(MediaWait.NO_RTP)
                    "Negotiation In Progress" -> Path.Wait(MediaWait.ICE_RUNNING)
                    "Negotiation Failed" -> Path.Wait(MediaWait.ICE_FAILED)
                    else -> Path.Wait(MediaWait.ICE_UNEXPECTED)
                }
                // In 2.18 set_no_ice() stops the session and restores INIT, not necessarily READY.
                "Unknown" -> when (state) {
                    "Candidate Gathering", "Candidate Gathering Complete" -> Path.Open(MediaWait.NO_RTP_PLAIN)
                    else -> Path.Wait(MediaWait.ICE_UNEXPECTED)
                }
                else -> Path.Wait(MediaWait.ICE_UNEXPECTED)
            }
        }
    }
    return Path.Wait(MediaWait.ICE_ABSENT)
}

/** One confirmed SIP dialog. Neither an ICE state nor packets from early media prove readiness:
 * the recipient's protected audio must arrive after the transport became usable. */
internal class Pjsua2MediaGate {
    private var observed: Pjsua2AudioStream? = null
    private var baseline = 0L

    fun reset() { observed = null }

    /** Returns null when media is ready, otherwise the one reason it is not. */
    fun check(dump: String, stream: Pjsua2AudioStream, received: () -> Long): MediaWait? {
        val path = audioPath(dump, stream.index)
        if (path !is Path.Open) {
            reset()
            return (path as Path.Wait).reason
        }
        val packets = received()
        if (observed != stream || packets < baseline) {
            observed = stream
            baseline = packets
            return path.silence
        }
        return if (packets > baseline) null else path.silence
    }
}
