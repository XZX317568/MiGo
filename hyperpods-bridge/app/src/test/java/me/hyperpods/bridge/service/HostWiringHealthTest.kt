package me.hyperpods.bridge.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OI-K167：宿主接线健康的状态机（纯函数）。 */
class HostWiringHealthTest {

    private val day = 24L * 60L * 60L * 1000L

    @Test fun neverReportedIsNever() {
        assertEquals(HostWiringHealth.State.NEVER, HostWiringHealth.state(false, 0L, 1_000L))
        assertEquals(HostWiringHealth.State.NEVER, HostWiringHealth.state(true, -5L, 1_000L))
    }

    @Test fun freshReportSaysOkOrDegraded() {
        assertEquals(HostWiringHealth.State.OK, HostWiringHealth.state(true, 1_000L, 2_000L))
        assertEquals(HostWiringHealth.State.DEGRADED, HostWiringHealth.state(false, 1_000L, 2_000L))
    }

    @Test fun oldReportIsStaleNotOk() {
        assertEquals(HostWiringHealth.State.STALE, HostWiringHealth.state(true, 1_000L, 1_000L + day + 1L))
        assertEquals(HostWiringHealth.State.OK, HostWiringHealth.state(true, 1_000L, 1_000L + day))
    }

    @Test fun clockGoingBackwardsKeepsLastVerdict() {
        assertEquals(HostWiringHealth.State.OK, HostWiringHealth.state(true, 9_000L, 1_000L))
    }

    @Test fun detailIsTrimmedAndBounded() {
        assertEquals("  a b  ".trim(), HostWiringHealth.truncateDetail("  a b  "))
        assertEquals(HostWiringHealth.MAX_DETAIL, HostWiringHealth.truncateDetail("x".repeat(500)).length)
        assertTrue(HostWiringHealth.truncateDetail("fragment=true wearHooks=2").startsWith("fragment"))
    }

    @Test fun gateClosedIsItsOwnStateNotDegraded() {
        assertEquals(HostWiringHealth.State.GATED, HostWiringHealth.state(false, 1_000L, 2_000L, gated = true))
        // 旧记录过期时仍先判 STALE：不能拿「闸门关着」把长期没上报洗成正常。
        assertEquals(HostWiringHealth.State.STALE, HostWiringHealth.state(false, 1_000L, 1_000L + day + 1L, gated = true))
    }

    @Test fun anOtaInvalidatesTheOldGreen() {
        // OI-K176/L5：升级前上报的「正常」不能拿来给新系统继续装绿灯。
        assertEquals(
            HostWiringHealth.State.STALE,
            HostWiringHealth.state(true, 1_000L, 2_000L, fingerprintChanged = true)
        )
    }

    @Test fun wiringVerdictNeedsAtLeastOneEvidence() {
        assertTrue(HostWiringHealth.wired(true, false))
        assertTrue(HostWiringHealth.wired(false, true))
        assertFalse("两条证据都没有 = 未接线", HostWiringHealth.wired(false, false))
    }
}
