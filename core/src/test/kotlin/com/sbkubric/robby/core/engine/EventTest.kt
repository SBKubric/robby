package com.sbkubric.robby.core.engine

import com.sbkubric.robby.core.applets.LiveCall
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.bridge.LiveSip
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** An event carries what its trigger saw: numbers, logins, texts. None of it may be printed. Numbers are fixtures. */
class EventTest {
    private val time: Instant = Instant.parse("2026-12-01T10:00:00Z")

    @Test
    fun `an event prints its trigger and the names of its values, never the values or the call`() {
        val sip = Event(
            "sip.incoming", mapOf("sip.caller" to "office", "sip.number" to "+73000000000"), time,
            liveSip = LiveSip(SipDialog("office", "rx:7"), receivedAtMs = 5_000, caller = "office", number = "+73000000000"),
        )
        val sms = Event("sms.in", mapOf("sms.from" to "+70000000000", "sms.text" to "Код 1234"), time)
        val call = Event("call.incoming", mapOf("call.number" to "+70000000000", "call.name" to "Иван"), time, liveCall = LiveCall(3) { 0 })
        val boot = Event("system.boot", emptyMap(), time)

        assertEquals("Event(sip.incoming, values=[sip.caller, sip.number])", sip.toString())
        assertEquals("Event(sms.in, values=[sms.from, sms.text])", "$sms")
        assertEquals("[Event(call.incoming, values=[call.number, call.name]), Event(system.boot, values=[])]", listOf(call, boot).toString())
        for (secret in listOf("office", "+73000000000", "rx:7", "+70000000000", "Код", "Иван", "5000")) {
            assertFalse(secret in "$sip $sms $call", secret)
        }
    }

    @Test
    fun `events are still compared by what they carry`() {
        val event = Event("sms.in", mapOf("sms.text" to "Код 1234"), time)
        assertEquals(event, event.copy())
        assertEquals(event.hashCode(), event.copy().hashCode())
        assertNotEquals(event, event.copy(values = mapOf("sms.text" to "Код 4321")), "Though both print the same")
        assertEquals(event.toString(), event.copy(values = mapOf("sms.text" to "Код 4321")).toString())
    }
}
