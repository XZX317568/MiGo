package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class EnhancementGateStateTest {
    @Test fun coldHostStaysNativeUntilPreferenceIsKnown() {
        val gate = EnhancementGateState()
        assertFalse(gate.enabled())
        assertFalse(gate.acceptRead(gate.beginRead(), null))
        assertTrue(gate.acceptRead(gate.beginRead(), false))
        assertTrue(gate.enabled())
    }

    @Test fun lateProviderReplyCannotUndoAnExplicitPauseOrResume() {
        val gate = EnhancementGateState()
        val old = gate.beginRead()
        gate.acceptUserState(true)
        assertFalse(gate.acceptRead(old, false))
        assertFalse(gate.enabled())
        val pausedRead = gate.beginRead()
        gate.acceptUserState(false)
        assertFalse(gate.acceptRead(pausedRead, true))
        assertTrue(gate.enabled())
    }

    @Test fun failedCurrentReadRevokesEnhancementsUntilEvidenceReturns() {
        val gate = EnhancementGateState()
        gate.acceptUserState(false)
        assertTrue(gate.acceptRead(gate.beginRead(), null))
        assertFalse(gate.enabled())
        assertTrue(gate.acceptRead(gate.beginRead(), false))
        assertTrue(gate.enabled())
    }

    @Test fun oldFailureCannotRevokeNewAuthenticatedState() {
        val gate = EnhancementGateState()
        val token = gate.beginRead()
        gate.acceptUserState(false)
        assertFalse(gate.acceptRead(token, null))
        assertTrue(gate.enabled())
    }
}
