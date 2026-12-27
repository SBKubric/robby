package com.sbkubric.robby.applets.sip

import com.sbkubric.robby.applets.sip.Pjsua2MediaState.Transition.*
import org.junit.Assert.*
import org.junit.Test

class Pjsua2MediaStateTest {
    private val first = Pjsua2AudioStream(0, 3)
    private val replacement = Pjsua2AudioStream(0, 7)

    @Test fun replacementWithinGraceKeepsAdvertisedMediaAndChangesPort() {
        val state = Pjsua2MediaState(100)
        assertEquals(READY, state.update(first, 0))
        assertEquals(NONE, state.update(replacement, 10))
        assertEquals(replacement, state.current)
        assertEquals(PAUSE, state.update(null, 20))
        assertNull(state.current)
        assertTrue(state.advertised)
        assertEquals(NONE, state.update(first, 119))
        assertEquals(first, state.current)
        assertTrue(state.advertised)
    }

    @Test fun soundFlowsOnlyWhileThereIsAStreamWhateverTheGracePeriod() {
        val state = Pjsua2MediaState(100)
        assertFalse(state.flows)
        state.update(first, 0)
        assertTrue(state.flows)
        assertEquals(PAUSE, state.update(null, 10))
        assertFalse(state.flows)
        assertEquals(NONE, state.update(replacement, 20))
        assertTrue(state.flows)
        state.update(null, 30)
        assertEquals(LOST, state.update(null, 130))
        assertFalse(state.flows)
        state.update(first, 140)
        assertTrue(state.flows)
    }

    @Test fun theEndOfTheCallStopsTheSoundAtOnceAndForGood() {
        val state = Pjsua2MediaState(100)
        state.update(first, 0)
        state.end()
        assertFalse(state.flows)
        state.update(replacement, 10)
        assertFalse(state.flows)
    }

    @Test fun unrecoveredLossIsReportedOnceAfterGrace() {
        val state = Pjsua2MediaState(100)
        assertEquals(READY, state.update(first, 0))
        assertEquals(PAUSE, state.update(null, 10))
        assertEquals(NONE, state.update(null, 109))
        assertEquals(LOST, state.update(null, 110))
        assertFalse(state.advertised)
        assertEquals(NONE, state.update(null, 120))
        assertEquals(READY, state.update(replacement, 130))
    }
}
