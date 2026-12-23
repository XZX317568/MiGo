package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class RuntimeEnhancementPauseTest {
    @Test fun pausePreservesAacpAndRevokesEveryPrivilegedCapability() {
        val host = RuntimeHostEvidence(100, true, true, "12:34:56:78:90:AB")
        val value = RuntimeCapabilities.capture(true, true, true, host, host.localAddress, 200,
            enhancementsPaused = true)
        assertTrue(value[RuntimeCapabilities.AACP_CONTROL].available)
        assertTrue(value[RuntimeCapabilities.AACP_READ].available)
        for (id in listOf(RuntimeCapabilities.LOCAL_ADDRESS, RuntimeCapabilities.VENDOR_ID,
                RuntimeCapabilities.PRECISE_ROUTE, RuntimeCapabilities.MULTI_DEVICE)) {
            assertEquals(id, RuntimeAvailability.UNAVAILABLE, value[id].availability)
            assertEquals(id, "system_enhancements_paused", value[id].reason)
        }
    }

    @Test fun resumeWithInvalidatedEvidenceDoesNotRestoreOldHostPermission() {
        val value = RuntimeCapabilities.capture(true, true, true, RuntimeHostEvidence(), "", 200,
            enhancementsPaused = false)
        assertTrue(value[RuntimeCapabilities.AACP_CONTROL].available)
        assertFalse(value[RuntimeCapabilities.MULTI_DEVICE].available)
        assertEquals(RuntimeAvailability.UNVERIFIED, value[RuntimeCapabilities.VENDOR_ID].availability)
    }
}
