package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningProbeGateTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val other = "12:34:56:78:90:AB"
    private val policy = ControlConnectionPolicy()
    private val gate = OpeningProbeGate(policy)

    private fun open(at: Long, now: Long = at) = gate.receive(address, at, false, now, true)
    private fun cancel(at: Long, now: Long) = gate.receive(address, at, true, now, false)
    private fun read(now: Long) = gate.consume(address, now, true, true, false)

    @Test fun threeMoreOpeningsDuringOrdinaryCooldownUseOnlyTheirRemainingBudget() {
        policy.observeSystemLink(true, 1000L)
        assertTrue(policy.requestProbe(1000L))
        policy.noteBatteryReceived(1500L)
        for (at in listOf(5000L, 9000L, 13000L)) {
            gate.disconnect(at - 100L)
            policy.observeSystemLink(false, at - 100L)
            assertFalse(open(at))
            assertTrue(gate.connected(address, at + 100L))
            policy.observeSystemLink(true, at + 100L)
            assertFalse(policy.requestProbe(at + 200L))
            assertFalse(policy.canOpen(true, false, at + 200L))
            assertTrue(read(at + 300L))
            assertTrue(policy.canOpen(true, false, at + 300L))
            assertFalse(gate.connected(address, at + 400L))
            assertFalse(open(at, at + 500L))
            assertFalse(read(at + 600L))
            assertEquals(14_400L, policy.probeConnectBudgetMs(at + 600L))
            policy.noteBatteryReceived(at + 700L)
            assertFalse(policy.requestProbe(at + 800L))
        }
    }

    @Test fun eventFirstStillNeedsFreshPositiveReadAndExpiresFromOpening() {
        assertFalse(gate.connected(address, 2000L))
        assertTrue(open(1000L, 3000L))
        assertFalse(gate.consume(address, 3100L, null, true, false))
        assertFalse(gate.consume(address, 3200L, false, true, false))
        assertTrue(read(15_999L))
        assertEquals(1L, policy.probeConnectBudgetMs(15_999L))
        assertTrue(policy.shouldCloseProbeSession(16_000L))
        assertFalse(read(16_001L))
    }

    @Test fun unrelatedOldDuplicateOrMissingLinkAndBadTimesCannotStartAProbe() {
        assertFalse(open(0L, 100L))
        assertFalse(open(5000L, 1000L))
        assertFalse(open(1000L))
        assertFalse(read(1100L))
        assertFalse(gate.connected(other, 1200L))
        assertFalse(read(1300L))
        gate.disconnect(1400L)
        gate.connected(address, 1500L)
        assertFalse(open(1600L))
        assertFalse(gate.connected(address, 1700L))
        assertFalse(read(1800L))
        gate.disconnect(1900L)
        open(2000L)
        gate.connected(address, 2100L)
        assertFalse(gate.consume(other, 2200L, true, true, false))
        assertFalse(read(17_000L))
        assertFalse(open(2000L, 17_000L))
        assertNull(policy.probeConnectBudgetMs(17_000L))
    }

    @Test fun cancellationBeforeDeliveryAndAfterReplacementIsScoped() {
        cancel(1000L, 1100L)
        open(1000L, 1200L)
        assertFalse(gate.connected(address, 1300L))
        assertFalse(read(1400L))
        gate.disconnect(1500L)
        open(2000L)
        cancel(2000L, 2100L)
        assertFalse(gate.connected(address, 2200L))
        assertFalse(read(2300L))
        gate.disconnect(2400L)
        open(3000L)
        gate.connected(address, 3100L)
        assertTrue(read(3200L))
        assertFalse(cancel(2000L, 3300L))
        assertFalse(gate.receive(other, 3000L, true, 3400L, false))
        assertTrue(cancel(3000L, 3500L))
        assertEquals(0L, policy.probeConnectBudgetMs(3500L))
        assertFalse(open(3000L, 3600L))
        assertFalse(policy.probeRecentlyFinished(3600L))
    }

    @Test fun lateCancelCannotRetireANewerOpeningOnTheSameDevice() {
        open(1000L)
        gate.connected(address, 1100L)
        assertTrue(read(1200L))
        gate.disconnect(1300L)
        open(2000L)
        gate.connected(address, 2200L)
        assertTrue(read(2300L))
        assertFalse(cancel(1000L, 2400L))
        assertFalse(open(1000L, 2500L))
        assertEquals(14_500L, policy.probeConnectBudgetMs(2500L))
        policy.noteControlRequested(2600L)
        assertFalse(cancel(2000L, 2700L))
        assertFalse(policy.shouldCloseProbeSession(18_000L))
    }

    @Test fun refusedRequestCannotBeReplayedAfterSettingsChange() {
        assertFalse(gate.receive(address, 1000L, false, 1000L, false))
        assertFalse(gate.connected(address, 1100L))
        assertFalse(open(1000L, 1200L))
        assertFalse(read(1300L))
    }

    @Test fun normalProbeInFlightIsNotExtendedOrCancelledByTheOpening() {
        assertTrue(policy.requestProbe(1000L))
        open(2000L)
        gate.connected(address, 2100L)
        assertFalse(read(2200L))
        assertFalse(cancel(2000L, 2300L))
        gate.disconnect(2400L)
        assertEquals(13_600L, policy.probeConnectBudgetMs(2400L))
    }

    @Test fun userPromotionPermanentlyRemovesLidCloseAuthority() {
        open(1000L)
        gate.connected(address, 1100L)
        assertTrue(read(1200L))
        policy.request(1300L)
        assertFalse(cancel(1000L, 1400L))
        assertNull(policy.probeConnectBudgetMs(1500L))
        assertFalse(policy.shouldCloseProbeSession(30_000L))
    }

    @Test fun busyRevokedOrYieldedCannotDeferWorkToAnotherSession() {
        open(1000L)
        gate.connected(address, 1100L, busy = true)
        assertFalse(read(1200L))
        gate.disconnect(1300L)
        open(2000L)
        gate.connected(address, 2100L)
        assertFalse(gate.consume(address, 2200L, true, false, false))
        assertFalse(read(2300L))
        gate.disconnect(2400L)
        open(3000L)
        policy.cancel(LinkDropReason.YIELDED)
        gate.connected(address, 3100L)
        assertFalse(read(3200L))
        assertTrue(policy.isCancelled())
    }
}
