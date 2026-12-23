package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Connection requests and battery probes share a channel, not ownership of its lifetime. */
class ConnectionProbeLifecycleTest {
    private fun ControlConnectionPolicy.canOpenAt(now: Long): Boolean = canOpen(true, false, now)

    private fun probe(): ControlConnectionPolicy = ControlConnectionPolicy().also {
        it.observeSystemLink(true, 0L)
        assertTrue(it.requestProbe(120_000L))
    }

    @Test fun repeatedOfflineObservationsPreserveTheExplicitRequestDeadline() {
        val policy = ControlConnectionPolicy()
        policy.observeSystemLink(false, 1_000L)
        policy.request(2_000L)
        for (now in listOf(2_001L, 3_000L, 10_000L, 21_999L)) {
            policy.observeSystemLink(false, now)
            assertTrue("repeated false must not erase the offline request at $now", policy.canOpenAt(now))
        }
        assertFalse("the original deadline is not renewed", policy.canOpenAt(22_000L))
    }

    /**
     * 撤销用户请求的是 [ControlConnectionPolicy.cancel]（主动断开/让出），不是 ACL 边沿。
     *
     * ACL 掉线的常见成因恰恰是这次重连尝试本身，所以它不能反过来撤销刚刚表达的意图；
     * 窗口仍由 requestWindowMs 限死，不会变成常开。
     */
    @Test fun anExplicitCancelRevokesTheRequestButAnAclEdgeDoesNot() {
        val policy = ControlConnectionPolicy()
        policy.observeSystemLink(true, 1_000L)
        policy.request(2_000L)
        policy.observeSystemLink(false, 2_001L)
        assertTrue("ACL 掉一下不能撤销用户刚点下的重连", policy.canOpenAt(2_002L))
        assertFalse("窗口本身仍然有界", policy.canOpenAt(22_001L))
        // 用户主动断开/让出才是真正的撤销。
        policy.request(23_000L)
        policy.cancel()
        assertFalse("cancel 之后必须等新的授权", policy.canOpenAt(23_001L))
        // 离线状态下重新请求仍然有效（connect 负责把 ACL 拉起来）。
        policy.request(24_000L)
        policy.observeSystemLink(false, 24_001L)
        assertTrue(policy.canOpenAt(24_002L))
    }

    @Test fun observationKeepsCompletedOrExpiredRetirementPendingUntilOneCommit() {
        for (received in listOf(false, true)) {
            val policy = probe()
            if (received) policy.noteBatteryReceived(121_000L)
            repeat(3) { assertTrue(policy.shouldCloseProbeSession(136_000L + it, preservePending = true)) }
            assertTrue(policy.shouldCloseProbeSession(136_004L))
            assertFalse(policy.shouldCloseProbeSession(136_005L))
        }
    }

    @Test fun promotingARetainedCompletedProbePermanentlyRemovesItsCloseToken() {
        for (promotion in 0..2) {
            val policy = probe()
            policy.noteBatteryReceived(121_000L)
            assertTrue(policy.shouldCloseProbeSession(121_001L, preservePending = true))
            when (promotion) {
                0 -> policy.request(121_002L)
                1 -> policy.observeInUse(true, 121_002L)
                else -> policy.noteControlRequested(121_002L)
            }
            assertFalse(policy.shouldCloseProbeSession(121_003L, preservePending = true))
            policy.observeInUse(false, 121_004L)
            assertFalse(policy.shouldCloseProbeSession(200_000L))
        }
    }

    @Test fun aNewUserRequestPermanentlyPromotesTheProbe() {
        val policy = probe()
        policy.request(121_000L)
        policy.noteAttemptSucceeded(122_000L)
        policy.noteBatteryReceived(123_000L)
        assertFalse(policy.shouldCloseProbeSession(123_001L))
        assertFalse("expired user request cannot resurrect the old probe", policy.shouldCloseProbeSession(150_000L))
    }

    @Test fun foregroundUsePromotesTheProbeEvenAfterThePageCloses() {
        val policy = probe()
        policy.observeInUse(true, 121_000L)
        policy.noteBatteryReceived(122_000L)
        policy.observeInUse(false, 123_000L)
        assertFalse(policy.shouldCloseProbeSession(123_001L))
        assertFalse(policy.shouldCloseProbeSession(200_000L))
    }

    @Test fun anAcceptedControlPromotesTheProbeWithoutGrantingReconnectPermission() {
        val policy = probe()
        policy.noteControlRequested(121_000L)
        policy.noteBatteryReceived(122_000L)
        assertFalse(policy.shouldCloseProbeSession(122_001L))
        assertFalse("a setter must not authorize a new connection", policy.canOpenAt(140_000L))
    }

    @Test fun aSatisfiedProbeCanStillBePromotedBeforeTheCloseTick() {
        val policy = probe()
        policy.noteBatteryReceived(121_000L)
        policy.noteControlRequested(121_001L)
        assertFalse(policy.shouldCloseProbeSession(121_002L))
        assertFalse(policy.probeRecentlyFinished(121_002L))
    }

    @Test fun foregroundAndExplicitRequestDoNotGiveProbeCloseOwnership() {
        val foreground = ControlConnectionPolicy()
        foreground.observeSystemLink(true, 0L)
        foreground.observeInUse(true, 100_000L)
        assertFalse(foreground.requestProbe(120_000L))
        foreground.noteBatteryReceived(121_000L)
        foreground.observeInUse(false, 122_000L)
        assertFalse(foreground.shouldCloseProbeSession(150_000L))

        val explicit = ControlConnectionPolicy()
        explicit.request(120_000L)
        assertFalse(explicit.requestProbe(121_000L))
        assertFalse(explicit.shouldCloseProbeSession(150_000L))
    }

    @Test fun disconnectedTimeoutStartsCooldownWithoutANewerEventOrSuccessfulConnection() {
        val policy = probe()
        assertFalse(policy.shouldCloseProbeSession(134_999L))
        assertTrue(policy.shouldCloseProbeSession(135_000L))
        assertFalse("timeout is not a successful battery read", policy.probeRecentlyFinished(135_001L))
        assertFalse(policy.shouldCloseProbeSession(135_001L))
        assertFalse(policy.requestProbe(180_000L))
        assertFalse(policy.requestProbe(314_999L))
        assertTrue(policy.requestProbe(315_000L))
    }

    @Test fun aNewProbeEventCannotRenewAnExpiredUnsettledWindow() {
        val policy = probe()
        assertFalse("finish the expired probe and enter cooldown first", policy.requestProbe(180_000L))
        assertTrue(policy.shouldCloseProbeSession(180_001L))
        assertFalse(policy.canOpenAt(180_002L))
        assertFalse(policy.requestProbe(314_999L))
        assertTrue(policy.requestProbe(315_000L))
    }

    @Test fun aRealSystemDisconnectAlsoRetiresTheProbeIntoCooldown() {
        val policy = probe()
        policy.observeSystemLink(false, 121_000L)
        assertFalse(policy.requestProbe(180_000L))
        assertFalse(policy.shouldCloseProbeSession(180_001L))
        assertFalse(policy.probeRecentlyFinished(121_001L))
        assertTrue(policy.requestProbe(301_000L))
    }

    @Test fun probeEofCannotBorrowOrdinaryRecoveryGraceBeyondItsDeadline() {
        val policy = probe()
        policy.noteControlDropped(LinkDropReason.CONTROL_EOF, 121_000L)
        assertTrue(policy.canOpenAt(134_999L))
        assertFalse(policy.canOpenAt(135_000L))
        assertTrue(policy.shouldCloseProbeSession(135_000L))
        assertEquals("close also removes the probe's old drop grace", 0L, policy.lastDropAtMs())
        assertFalse(policy.canOpenAt(140_000L))
    }

    @Test fun aSatisfiedProbeCannotBorrowAnEarlierDropGraceEither() {
        val policy = probe()
        policy.noteControlDropped(LinkDropReason.CONTROL_EOF, 121_000L)
        policy.noteBatteryReceived(122_000L)
        assertFalse(policy.canOpenAt(122_001L))
        assertTrue(policy.shouldCloseProbeSession(122_002L))
        assertFalse(policy.canOpenAt(122_003L))
    }

    @Test fun ordinaryControlEofStillHasItsRecoveryGrace() {
        val policy = ControlConnectionPolicy()
        policy.observeSystemLink(true, 0L)
        policy.noteControlDropped(LinkDropReason.CONTROL_EOF, 120_000L)
        assertTrue(policy.canOpenAt(180_000L))
        assertFalse(policy.canOpenAt(180_001L))
    }

    @Test fun aScreenEventCannotShortenAnOrdinaryRecoveryWindow() {
        val policy = ControlConnectionPolicy()
        policy.observeSystemLink(true, 0L)
        policy.noteControlDropped(LinkDropReason.CONTROL_EOF, 120_000L)
        assertFalse(policy.requestProbe(121_000L))
        assertFalse(policy.shouldCloseProbeSession(136_000L))
        assertTrue(policy.canOpenAt(180_000L))
        assertFalse(policy.canOpenAt(180_001L))
        assertTrue("a later idle probe is still allowed", policy.requestProbe(180_001L))
    }

    @Test fun probeConnectBudgetDistinguishesExpirySatisfactionAndUserOwnership() {
        val policy = probe()
        assertEquals(15_000L, policy.probeConnectBudgetMs(120_000L))
        assertEquals(1L, policy.probeConnectBudgetMs(134_999L))
        assertEquals(0L, policy.probeConnectBudgetMs(135_000L))
        policy.request(135_001L)
        assertEquals(null, policy.probeConnectBudgetMs(135_002L))

        val satisfied = probe()
        satisfied.noteBatteryReceived(121_000L)
        assertEquals(0L, satisfied.probeConnectBudgetMs(121_001L))
        satisfied.observeInUse(true, 121_002L)
        assertEquals(null, satisfied.probeConnectBudgetMs(121_003L))
    }

    @Test fun retainedProbeUsesOnlinePollWithoutRestoringConnectBudget() {
        for (received in listOf(false, true)) {
            val policy = ControlConnectionPolicy()
            assertTrue(policy.requestProbe(120_000L))
            assertEquals(17L, policy.probeWaitBudgetMs(134_983L, true))
            if (received) policy.noteBatteryReceived(134_990L)
            val now = 135_001L
            repeat(2) {
                assertTrue(policy.shouldCloseProbeSession(now, preservePending = true))
                assertEquals(0L, policy.probeConnectBudgetMs(now))
                assertEquals(8_000L, ConnectionWaitPolicy.nextWaitMs(8_000L, true, policy.probeWaitBudgetMs(now, true)))
            }
            assertEquals(0L, policy.probeWaitBudgetMs(now, false))
            assertTrue(policy.shouldCloseProbeSession(now))
            assertFalse(policy.shouldCloseProbeSession(now))
        }
    }

    @Test fun cancelStillWinsAndARealReconnectDoesNotAuthorizeTheProbe() {
        val policy = probe()
        policy.cancel(LinkDropReason.YIELDED)
        policy.observeSystemLink(false, 121_000L)
        policy.observeSystemLink(true, 122_000L)
        assertFalse(policy.requestProbe(123_000L))
        assertFalse(policy.canOpenAt(123_000L))
        assertFalse(policy.shouldCloseProbeSession(123_000L))
    }

    @Test fun onlyAReceivedBatteryPacketCanReportProbeSuccess() {
        val success = probe()
        success.noteBatteryReceived(121_000L)
        assertTrue(success.shouldCloseProbeSession(121_001L))
        assertTrue(success.probeRecentlyFinished(121_002L))
        success.cancel()
        assertFalse("user disconnect clears the successful-probe status", success.probeRecentlyFinished(121_003L))

        val expired = probe()
        assertFalse(expired.requestProbe(180_000L))
        assertTrue(expired.shouldCloseProbeSession(180_001L))
        assertFalse("a later event cannot call the expired probe successful", expired.probeRecentlyFinished(180_002L))
    }

    @Test fun handshakeFailureKeepsTheOriginalExplicitDeadlineUntilReadiness() {
        val policy = ControlConnectionPolicy()
        policy.observeSystemLink(true, 1_000L)
        policy.request(120_000L)
        policy.noteControlDropped(LinkDropReason.CONNECT_FAILED, 121_000L)
        policy.noteAttemptFailed(121_000L)
        assertTrue(policy.hasControlRequest(139_999L))
        assertFalse(policy.hasControlRequest(140_000L))
        assertTrue(policy.canOpenAt(121_000L))
        assertEquals(1, policy.recoveryAttempts())
        policy.noteAttemptSucceeded(122_000L)
        assertFalse(policy.hasControlRequest(122_001L))
        assertEquals(0, policy.recoveryAttempts())
    }

    @Test fun probeHandshakeFailureStaysInsideItsOwnBudget() {
        val policy = probe()
        policy.noteControlDropped(LinkDropReason.CONNECT_FAILED, 121_000L)
        policy.noteAttemptFailed(121_000L)
        assertTrue(policy.canOpenAt(134_999L))
        assertFalse(policy.canOpenAt(135_000L))
        assertTrue(policy.shouldCloseProbeSession(135_000L))
        assertFalse(policy.canOpenAt(140_000L))
        assertFalse(policy.requestProbe(140_000L))
    }

}
