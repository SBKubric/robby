package com.sbkubric.robby.applets.sip

/**
 * Registration events after copying values out of the native callbacks. SIP owner thread only.
 *
 * [moved] is called whenever what a connection has carried so far is over: the registration has moved to another
 * connection, is lost or has come back, or its connection can no longer be told from another one.
 */
internal class Pjsua2Registration(private val moved: () -> Unit = {}, private val publish: (Boolean) -> Unit) {
    /** The TLS connection of one registration: what a request came over. Good for as long as [isCurrent] says so. */
    data class Carrier(private val handle: Long, private val generation: Long)

    private val peers = mutableMapOf<Long, String>()
    private var registeredHandle: Long? = null
    private var reported: Boolean? = null
    /** Grows with every call of [moved]: a carrier of an earlier generation is over for good. */
    private var generation = 0L
    val ready: Boolean get() = registeredHandle != null

    /**
     * The connection of the current registration if a request from [source] can only have come over it. PJSUA2 gives
     * the source address of a request, not its transport: with a second connection to the same endpoint, or none
     * registered, nothing is guessed.
     */
    fun carrier(source: String?): Carrier? {
        val handle = registeredHandle ?: return null
        if (source == null || peers[handle] != source || !isOnly(handle)) return null
        return Carrier(handle, generation)
    }

    /**
     * Whether the registration is still the one, over the same connection, that [carrier] was taken from, and that
     * connection has been the only one to its address ever since.
     */
    fun isCurrent(carrier: Carrier): Boolean {
        val handle = registeredHandle ?: return false
        return Carrier(handle, generation) == carrier && isOnly(handle)
    }

    /** No other connection has the address of this one. */
    private fun isOnly(handle: Long): Boolean = peers[handle]?.let { peer -> peers.values.count { it == peer } == 1 } == true

    fun transport(handle: Long, connectedPeer: String?) {
        if (connectedPeer != null) {
            peers[handle] = connectedPeer
            // A second connection to the registrar's address: from now on an answer could go over either of them.
            if (registeredHandle?.let { it != handle && peers[it] == connectedPeer } == true) invalidate()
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
        val changed = registeredHandle != handle
        registeredHandle = handle
        if (changed) invalidate()
        if (reported != ready) {
            reported = ready
            publish(ready)
        }
    }

    private fun invalidate() {
        generation++
        moved()
    }
}
