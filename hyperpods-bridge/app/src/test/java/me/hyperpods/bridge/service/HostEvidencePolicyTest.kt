package me.hyperpods.bridge.service

import org.junit.Assert.*
import org.junit.Test

class HostEvidencePolicyTest {
    @Test fun delayedHostReportCannotSurvivePauseAndResume() {
        assertTrue(HostEvidencePolicy.accepts(100, 120, 90, false))
        assertFalse(HostEvidencePolicy.accepts(100, 120, 90, true))
        assertFalse(HostEvidencePolicy.accepts(100, 120, 110, false))
        assertTrue(HostEvidencePolicy.accepts(115, 120, 110, false))
    }

    @Test fun futureAndExpiredObservationsCannotBecomeCurrentEvidence() {
        assertFalse(HostEvidencePolicy.accepts(0, 100, 0, false))
        assertFalse(HostEvidencePolicy.accepts(101, 100, 0, false))
        assertFalse(HostEvidencePolicy.accepts(1, 60_002, 0, false))
        assertTrue(HostEvidencePolicy.accepts(1, 60_001, 0, false))
    }

    @Test fun pauseOverridesPositiveEvidenceAndVersionChangeMakesItUnknown() {
        assertEquals(1, HostEvidencePolicy.state(10, 20, true, true, false))
        assertEquals(2, HostEvidencePolicy.state(10, 20, true, true, true))
        assertEquals(0, HostEvidencePolicy.state(10, 20, true, false, false))
        assertEquals(2, HostEvidencePolicy.state(10, 20, false, true, false))
        assertEquals(0, HostEvidencePolicy.state(10, 9, true, true, false))
        assertEquals(0, HostEvidencePolicy.state(10, 11 + HostEvidencePolicy.MAX_AGE_MS, true, true, false))
    }
}
