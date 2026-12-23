package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class LidEventStateTest {
    private val owner = Any()
    private val state = LidEventState()
    private fun open(verified: Boolean = true) = state.open(owner, "target", "rpa1", verified)

    @Test fun onlyAnActiveSameTargetOpeningIsPreservedOnIdentityRecovery() {
        assertFalse(state.hasOpeningFor("target"))
        val event = open(false)
        state.defer(event, 90_000)
        assertTrue(state.hasOpeningFor("TARGET"))
        assertFalse(state.hasOpeningFor("other"))
        assertTrue(state.close(owner, "rpa1", false))
        assertFalse(state.hasOpeningFor("target"))
    }

    @Test fun closeCancelsUnlockAndQueuedWorkAcrossVerifiedRpa() {
        val event = open()
        state.defer(event, 90_000)
        assertTrue(state.close(owner, "rpa2", true))
        assertNull(state.resume(owner, "target", 1000))
        assertFalse(state.valid(event, owner, "target"))
    }
    @Test fun neighbourCannotCancelVerifiedOpening() {
        val event = open()
        assertFalse(state.close(owner, "rpa1", false))
        assertTrue(state.valid(event, owner, "target"))
    }
    @Test fun provisionalCloseOnlyCancelsItsOwnSource() {
        val event = open(false)
        assertFalse(state.close(owner, "neighbour", false))
        assertTrue(state.valid(event, owner, "target"))
        assertTrue(state.close(owner, "rpa1", false))
        assertFalse(state.valid(event, owner, "target"))
    }
    @Test fun unlockIsTargetBoundAndOneShot() {
        val event = open()
        state.defer(event, 90_000)
        assertNull(state.resume(owner, "other", 1000))
        assertFalse(state.valid(event, owner, "target"))
    }
    @Test fun unlockForSameTargetIsOneShot() {
        val event = open()
        state.defer(event, 90_000)
        assertEquals(event, state.resume(owner, "target", 1000))
        assertNull(state.resume(owner, "target", 1000))
    }
    @Test fun expiryAndHostDestructionRevokeWork() {
        val event = open()
        state.defer(event, 1000)
        assertNull(state.resume(owner, "target", 1001))
        assertFalse(state.destroy(Any()))
        assertTrue(state.destroy(owner))
        assertFalse(state.valid(event, owner, "target"))
    }
    @Test fun newOpeningInvalidatesOldCallbackEvenOnSameTarget() {
        val event = open()
        val next = open()
        assertFalse(state.valid(event, owner, "target"))
        assertTrue(state.valid(next, owner, "target"))
        state.cancel()
        assertFalse(state.valid(next, owner, "target"))
    }
    @Test fun cancellingLidConnectCannotResurfaceAtClientRegistration() {
        val request = LidConnectRequest(15000)
        request.remember("target", 1000)
        request.cancel()
        assertNull(request.take(1001))
    }
}
