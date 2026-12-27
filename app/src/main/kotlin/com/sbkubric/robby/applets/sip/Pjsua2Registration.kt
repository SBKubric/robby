package com.sbkubric.robby.applets.sip

/** Registration events after copying values out of the native callbacks. SIP owner thread only. */
internal class Pjsua2Registration(private val publish: (Boolean) -> Unit) {
    private val peers = mutableMapOf<Long, String>()
    private var registeredHandle: Long? = null
    private var reported: Boolean? = null
    val ready: Boolean get() = registeredHandle != null

    fun transport(handle: Long, connectedPeer: String?) {
        if (connectedPeer != null) {
            peers[handle] = connectedPeer
        } else {
            peers.remove(handle)
            if (registeredHandle == handle) update(null)
        }
    }

    fun response(success: Boolean, peer: String?) {
        // PJSUA2 exposes the source address of the REGISTER response, not its transport handle.
        // Do not guess if the matching TLS connection has gone away or is ambiguous.
        update(if (success) peers.entries.singleOrNull { it.value == peer }?.key else null)
    }

    private fun update(handle: Long?) {
        registeredHandle = handle
        if (reported != ready) {
            reported = ready
            publish(ready)
        }
    }
}
