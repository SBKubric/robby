package com.sbkubric.robby.core.bridge

import com.sbkubric.robby.core.bridge.CallBridge.SipDialog

/** An incoming SIP call that asks for a GSM call. It stays in this process. [receivedAtMs]: monotonic. */
data class LiveSip(val dialog: SipDialog, val receivedAtMs: Long, val caller: String, val number: String) {
    override fun toString() = "LiveSip(${dialog.id})"
}

/** [LOCAL_END]: Robby itself has ended or refused it. */
enum class SipEnd { CANCEL_BEFORE_200, REMOTE_BYE, TRANSPORT_LOST, LOCAL_END }
