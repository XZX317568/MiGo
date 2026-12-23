package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorPreferenceStateTest {
    @Test fun missingPreferenceRemainsDisabled() {
        val state = VendorPreferenceState()
        assertFalse(state.enabled())
        state.seed(null)
        assertFalse(state.enabled())
        state.beginRead()
        assertFalse(state.enabled())
    }

    @Test fun newerDisableRejectsOlderEnableRead() {
        val state = VendorPreferenceState()
        val older = state.beginRead()
        val newer = state.beginRead()
        assertTrue(state.accept(newer, false))
        assertFalse(state.accept(older, true))
        assertFalse(state.enabled())
    }

    @Test fun changeInvalidatesPriorAuthorizationBeforeReadCompletes() {
        val state = VendorPreferenceState()
        state.seed(true)
        assertTrue(state.enabled())
        val token = state.beginRead()
        assertFalse(state.enabled())
        assertTrue(state.accept(token, true))
        assertTrue(state.enabled())
    }

    @Test fun knownPreferenceInvalidatesPendingRead() {
        val state = VendorPreferenceState()
        val token = state.beginRead()
        state.seed(false)
        assertFalse(state.current(token))
        assertFalse(state.accept(token, true))
    }
}
