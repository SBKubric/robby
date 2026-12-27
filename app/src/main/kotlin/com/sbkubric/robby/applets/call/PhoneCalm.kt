package com.sbkubric.robby.applets.call

import android.annotation.SuppressLint
import android.content.Context
import android.telecom.TelecomManager
import com.sbkubric.robby.core.applet.CallState

/** Whether the phone certainly has no call, not even one of another app. Without the permission to know the answer is no. */
@SuppressLint("MissingPermission") // Without it Android throws, which is a no.
internal fun phoneCalm(context: Context): Boolean =
    phoneCalm(TelephonyCallState(context)::callState) { context.getSystemService(TelecomManager::class.java).isInCall }

internal fun phoneCalm(state: () -> CallState?, inCall: () -> Boolean): Boolean = try {
    state() == CallState.IDLE && !inCall()
} catch (_: RuntimeException) {
    false
}
