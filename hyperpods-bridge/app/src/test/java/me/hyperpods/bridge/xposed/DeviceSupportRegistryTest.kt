package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class DeviceSupportRegistryTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private fun registry() = DeviceSupportRegistry { it == "A3049" }
    private fun DeviceSupportRegistry.accept(sequence: Long = 1, session: Long = 7,
        active: Boolean = true, invalidate: Boolean = false, at: Long = 100, now: Long = at,
        leaseAt: Long = at, publisher: Long = 3, target: String = address, model: String = "A3049") =
        receive(target, model, session, active, invalidate, publisher, sequence, at, now, leaseAt)

    @Test fun authorityExpiresAtThirtySecondsWhileIdentityRemains() {
        val state = registry()
        assertTrue(state.accept())
        assertTrue(state.isActive(address.lowercase(), 30_099))
        assertEquals(1L, state.remaining(30_099))
        assertNull(state.lease(30_100))
        assertEquals("A3049", state.model(address))
        assertFalse(state.isActive(address, 99))
    }
    @Test fun replayKeepsOriginalDeadlineAndOnlyHeartbeatExtendsIt() {
        val state = registry()
        assertTrue(state.accept())
        assertTrue(state.accept(sequence = 2, at = 20_000, leaseAt = 100))
        assertEquals(10_100L, state.remaining(20_000))
        assertFalse(state.accept(sequence = 3, at = 30_100, leaseAt = 100))
        assertTrue(state.accept(sequence = 4, at = 30_100))
        assertEquals(30_000L, state.remaining(30_100))
    }
    @Test fun invalidUnknownFutureAndExpiredMessagesCannotGrantOwnership() {
        val state = registry()
        for (target in listOf("", "unknown", "00:00:00:00:00:00", "AA:BB:CC:DD:EE"))
            assertFalse(state.accept(target = target))
        for (model in listOf("", "A2096", "A2566", "Beats", "unknown"))
            assertFalse(state.accept(model = model))
        assertFalse(state.accept(at = 101, now = 100))
        assertFalse(state.accept(at = 100, now = 30_100))
        assertFalse(state.accept(leaseAt = 101))
        assertNull(state.lease(100))
    }
    @Test fun replayAndOldSessionsCannotReactivateInvalidatedIdentity() {
        val state = registry()
        assertTrue(state.accept())
        assertFalse(state.accept())
        assertFalse(state.accept(sequence = 2, session = 6))
        assertTrue(state.accept(sequence = 3, active = false, invalidate = true))
        assertNull(state.model(address))
        assertFalse(state.accept(sequence = 4))
        assertTrue(state.accept(sequence = 5, session = 8))
        assertEquals(8L, state.lease(100)?.session)
        assertFalse(state.accept(sequence = 999, publisher = 2, session = 99))
        assertTrue(state.accept(publisher = 4, session = 1))
        assertEquals(1L, state.lease(100)?.session)
    }
    @Test fun switchingAndStoppingWithdrawOnlyTheMatchingTarget() {
        val state = registry()
        assertTrue(state.accept())
        assertTrue(state.accept(sequence = 2, target = other))
        assertFalse(state.isActive(address, 100))
        assertTrue(state.isActive(other, 100))
        assertTrue(state.accept(sequence = 3, active = false))
        assertTrue(state.isActive(other, 100))
        assertTrue(state.accept(sequence = 4, target = other, active = false))
        assertNull(state.lease(100))
    }
    @Test fun diskIdentityNeverRestoresControlAuthority() {
        val state = registry()
        state.restore(address, "A3049")
        state.restore(other, "A2096")
        assertEquals("A3049", state.model(address))
        assertNull(state.model(other))
        assertNull(state.lease(100))
        assertEquals(0L, state.remaining(100))
    }
    @Test fun rememberedGenerationSurvivesConnectButNotRevocationAndReverification() {
        val state = registry()
        state.restore(address, "A3049")
        val remembered = state.remembered(address)
        assertNotNull(remembered)
        assertNull(state.lease(100))
        assertTrue(state.accept(active = false))
        assertEquals(remembered, state.remembered(address))
        assertTrue(state.accept(sequence = 2))
        assertEquals(remembered, state.remembered(address))
        assertTrue(state.accept(sequence = 3, invalidate = true, active = false))
        assertNull(state.remembered(address))
        assertTrue(state.accept(sequence = 4, session = 8, active = false))
        assertNotEquals(remembered, state.remembered(address))
        assertNull(state.lease(100))
    }
}
