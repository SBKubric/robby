package com.sbkubric.robby.core.applets

/** Process-local identity of an incoming call. [sinceMillis] is monotonic time at the first RINGING. */
class LiveCall internal constructor(val id: Long, private val elapsedMillis: () -> Long) {
    val sinceMillis: Long = elapsedMillis()

    internal fun isFresh(): Boolean = elapsedMillis() - sinceMillis in 0..CallWatch.RINGING_LIMIT.toMillis()
}
