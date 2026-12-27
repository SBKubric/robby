package com.sbkubric.robby.applets.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class Pjsua2RegistrationTest {
    @Test fun onlyRegisteredTlsLossRevokesReadinessUntilAnotherRegisterSucceeds() {
        val changes = mutableListOf<Boolean>()
        val registration = Pjsua2Registration { changes += it }
        val registrar = "192.0.2.1:5061"
        registration.transport(10, registrar)
        registration.transport(20, "192.0.2.2:5061")
        registration.response(true, registrar)
        registration.transport(20, null)
        assertEquals(listOf(true), changes)
        registration.transport(10, null)
        assertEquals(listOf(true, false), changes)
        registration.response(true, registrar) // Reply from the now-disconnected peer.
        registration.transport(11, registrar)
        assertEquals(listOf(true, false), changes)
        registration.response(true, registrar)
        assertEquals(listOf(true, false, true), changes)
    }
}
