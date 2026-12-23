package me.hyperpods.bridge.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OI-K167：上报节流策略（状态变化必须立刻报，否则先报的「未接线」会挂一分钟假红）。 */
class HostWiringReportPolicyTest {

    @Test fun firstReportAlwaysGoesOut() {
        assertTrue(HostWiringReportPolicy.shouldSend(0L, null, 1_000L, false))
        assertTrue(HostWiringReportPolicy.shouldSend(0L, null, 1_000L, true))
    }

    @Test fun sameStateWithinTheMinuteIsSkipped() {
        assertFalse(HostWiringReportPolicy.shouldSend(1_000L, true, 30_000L, true))
        assertFalse(HostWiringReportPolicy.shouldSend(1_000L, false, 30_000L, false))
    }

    @Test fun aStateFlipBypassesTheThrottle() {
        assertTrue(HostWiringReportPolicy.shouldSend(1_000L, false, 2_000L, true))
        assertTrue(HostWiringReportPolicy.shouldSend(1_000L, true, 2_000L, false))
    }

    @Test fun sameStateAfterTheIntervalGoesOut() {
        assertTrue(HostWiringReportPolicy.shouldSend(1_000L, true, 61_000L, true))
    }
}