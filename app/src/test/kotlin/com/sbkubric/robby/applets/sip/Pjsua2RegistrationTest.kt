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

    @Test fun aRequestIsTrustedOnlyIfItCanOnlyHaveComeOverTheConnectionOfTheCurrentRegistration() {
        val registration = Pjsua2Registration { }
        val registrar = "192.0.2.1:5061"
        assertEquals(null, registration.carrier(registrar))
        registration.transport(10, registrar)
        registration.transport(20, "192.0.2.2:5061")
        assertEquals(null, registration.carrier(registrar)) // Connected, not registered yet.
        registration.response(true, registrar)

        val carrier = registration.carrier(registrar)
        assertEquals(true, carrier != null && registration.isCurrent(carrier))
        assertEquals(null, registration.carrier("192.0.2.2:5061")) // Another verified connection is not the registration's.
        assertEquals(null, registration.carrier("192.0.2.1:5060"))
        assertEquals(null, registration.carrier("192.0.2.1"))
        assertEquals(null, registration.carrier(""))
        assertEquals(null, registration.carrier(null))

        // A second connection with the same endpoint: which one brought the request is unknown.
        registration.transport(30, registrar)
        assertEquals(null, registration.carrier(registrar))
        registration.transport(30, null)
        assertEquals(true, registration.carrier(registrar)?.let(registration::isCurrent))
    }

    @Test fun aSecondConnectionToTheSameAddressEndsWhatTheRegistrationsConnectionHasBroughtForGood() {
        var moved = 0
        val registration = Pjsua2Registration({ moved++ }) { }
        val registrar = "192.0.2.1:5061"
        registration.transport(10, registrar)
        registration.response(true, registrar)
        val carrier = checkNotNull(registration.carrier(registrar))
        registration.transport(20, "192.0.2.2:5061") // Another address takes nothing away.
        registration.transport(10, registrar) // Nor does the same connection reported again.
        registration.response(true, registrar) // Nor a refresh.
        assertEquals(true, registration.isCurrent(carrier))
        assertEquals(1, moved) // Only the registration itself, before any call could come.

        // From now on an answer could go to either of the two: the call that came before is not answered.
        registration.transport(30, registrar)
        assertEquals(false, registration.isCurrent(carrier))
        assertEquals(true, registration.ready) // The registration itself is not lost by this.
        assertEquals(2, moved) // The owner of the calls is told at once.

        // And not when the other connection goes away: what happened while there were two is not known.
        registration.transport(30, null)
        assertEquals(false, registration.isCurrent(carrier))
        val next = checkNotNull(registration.carrier(registrar))
        assertEquals(true, registration.isCurrent(next))
        assertEquals(false, next == carrier)
    }

    @Test fun whatAConnectionCarriedIsNotAnsweredAfterTheRegistrationHasMovedOrGone() {
        val events = mutableListOf<String>()
        val registration = Pjsua2Registration({ events += "moved" }) { events += "ready=$it" }
        val registrar = "192.0.2.1:5061"
        registration.transport(10, registrar)
        registration.response(true, registrar)
        val carrier = checkNotNull(registration.carrier(registrar))
        registration.response(true, registrar) // A refresh over the same connection changes nothing.
        assertEquals(true, registration.isCurrent(carrier))

        registration.response(false, null)
        // The calls are told before anybody hears that the registration is lost.
        assertEquals(listOf("moved", "ready=true", "moved", "ready=false"), events)
        assertEquals(false, registration.isCurrent(carrier))
        assertEquals(null, registration.carrier(registrar))
        registration.response(true, registrar) // Registered again over the very same connection: another generation.
        assertEquals(false, registration.isCurrent(carrier))
        val next = checkNotNull(registration.carrier(registrar))
        assertEquals(true, registration.isCurrent(next))

        registration.transport(10, null)
        assertEquals(false, registration.isCurrent(next))
        registration.transport(11, registrar)
        registration.response(true, registrar) // The same address, another connection.
        assertEquals(false, registration.isCurrent(next))
        assertEquals(true, registration.isCurrent(checkNotNull(registration.carrier(registrar))))
    }
}
