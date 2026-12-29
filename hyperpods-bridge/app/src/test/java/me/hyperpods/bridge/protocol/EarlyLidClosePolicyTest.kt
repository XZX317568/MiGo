package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EarlyLidClosePolicyTest {
    private val target = "AA:BB:CC:DD:EE:FF"

    private fun should(
        sameTarget: Boolean = true,
        sessionReady: Boolean = true,
        caseConnected: Boolean = true,
        lidOpen: Boolean = false,
        leftInCase: Boolean = true,
        rightInCase: Boolean = true,
        musicActive: Boolean = false,
        inCall: Boolean = false,
        observedAtMs: Long = 10_000L,
        nowMs: Long = 10_500L,
        sessionStartedAtMs: Long = 5_000L,
    ) = EarlyLidClosePolicy.shouldDisconnect(
        sameTarget, sessionReady, caseConnected, lidOpen, leftInCase, rightInCase,
        musicActive, inCall, observedAtMs, nowMs, sessionStartedAtMs
    )

    @Test fun bothBudsInCaseAndClosedLidIdleTriggersDisconnect() {
        assertTrue(should())
    }

    @Test fun singleBudWornClosingEmptyCaseNeverDisconnects() {
        assertFalse(should(leftInCase = false, rightInCase = true))
        assertFalse(should(leftInCase = true, rightInCase = false))
        assertFalse(should(leftInCase = false, rightInCase = false))
    }

    @Test fun activeMusicOrCallNeverDisconnects() {
        assertFalse(should(musicActive = true))
        assertFalse(should(inCall = true))
    }

    @Test fun openLidOrDifferentTargetOrNoCaseNeverDisconnects() {
        assertFalse(should(lidOpen = true))
        assertFalse(should(sameTarget = false))
        assertFalse(should(caseConnected = false))
        assertFalse(should(sessionReady = false))
    }

    @Test fun staleOrPreSessionObservationNeverDisconnects() {
        assertFalse(should(observedAtMs = 4_999L, sessionStartedAtMs = 5_000L))
        assertFalse(should(observedAtMs = 10_000L, nowMs = 15_001L))
        assertFalse(should(observedAtMs = 0L))
        assertTrue(should(observedAtMs = 10_000L, nowMs = 15_000L))
    }

    @Test fun budInCaseRequiresChargingOrCaseLatched() {
        val worn = EarWearPolicy.Bud(raw = 0x00, caseLatched = false, worn = true)
        val desk = EarWearPolicy.Bud(raw = 0x02, caseLatched = false, worn = false)
        val latched = EarWearPolicy.Bud(raw = 0x00, caseLatched = true, worn = false)
        assertFalse(EarlyLidClosePolicy.budInCase(worn, charging = false))
        assertFalse(EarlyLidClosePolicy.budInCase(desk, charging = false))
        assertTrue(EarlyLidClosePolicy.budInCase(latched, charging = false))
        assertTrue(EarlyLidClosePolicy.budInCase(worn, charging = true))
        val sleepingInCase = EarWearPolicy.Bud(raw = 0x03, caseLatched = false, worn = false)
        assertTrue(EarlyLidClosePolicy.budInCase(sleepingInCase, charging = false, chargingKnown = false))
        assertFalse(EarlyLidClosePolicy.budInCase(worn, charging = false, chargingKnown = false))
        assertFalse(EarlyLidClosePolicy.budInCase(desk, charging = false, chargingKnown = false))
    }

    @Test fun evaluateReportsSpecificRejectionReason() {
        assertEquals("ok", EarlyLidClosePolicy.evaluate(true, true, true, false, true, true, false, false, 10_000L, 10_500L, 5_000L))
        assertEquals("left_out", EarlyLidClosePolicy.evaluate(true, true, true, false, false, true, false, false, 10_000L, 10_500L, 5_000L))
        assertEquals("lid_open", EarlyLidClosePolicy.evaluate(true, true, true, true, true, true, false, false, 10_000L, 10_500L, 5_000L))
        assertEquals("no_case", EarlyLidClosePolicy.evaluate(true, true, false, false, true, true, false, false, 10_000L, 10_500L, 5_000L))
    }

    @Test fun caseSleepRequiresRaw03WithBothBudsInCaseAndIdle() {
        val inCaseOpen = EarWearPolicy.Bud(raw = 0x02)
        val inCaseSleep = EarWearPolicy.Bud(raw = 0x03)
        val worn = EarWearPolicy.Bud(raw = 0x00, worn = true)
        assertTrue(EarlyLidClosePolicy.caseSleepCandidate(true, true, inCaseSleep, inCaseOpen, true, true, true, true, false, false))
        assertTrue(EarlyLidClosePolicy.caseSleepCandidate(true, true, inCaseSleep, inCaseOpen, false, true, false, true, false, false))
        assertFalse(EarlyLidClosePolicy.caseSleepCandidate(true, true, inCaseOpen, inCaseOpen, true, true, true, true, false, false))
        assertFalse(EarlyLidClosePolicy.caseSleepCandidate(true, true, worn, inCaseSleep, false, true, true, true, false, false))
        assertFalse(EarlyLidClosePolicy.caseSleepCandidate(true, true, inCaseSleep, inCaseOpen, true, true, true, true, true, false))
        assertFalse(EarlyLidClosePolicy.caseSleepCandidate(true, true, inCaseSleep, inCaseOpen, true, true, true, true, false, true))
        assertFalse(EarlyLidClosePolicy.caseSleepCandidate(true, false, inCaseSleep, inCaseOpen, true, true, true, true, false, false))
    }

    @Test fun holdWindowMatchesTargetAndExpiresCleanly() {
        assertTrue(EarlyLidClosePolicy.isHoldActive(target, target.lowercase(), 20_000L, 19_999L))
        assertFalse(EarlyLidClosePolicy.isHoldActive(target, target, 20_000L, 20_000L))
        assertFalse(EarlyLidClosePolicy.isHoldActive(target, "BB:BB:CC:DD:EE:FF", 20_000L, 10_000L))
        assertFalse(EarlyLidClosePolicy.isHoldActive("", target, 20_000L, 10_000L))
    }
}
