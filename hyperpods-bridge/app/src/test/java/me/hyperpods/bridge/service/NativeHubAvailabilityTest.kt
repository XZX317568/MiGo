package me.hyperpods.bridge.service

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeHubAvailabilityTest {
    @Test fun onlyFreshMatchingPositiveEvidenceOpensTheNativeCard() {
        assertEquals(1, NativeHubAvailability.state(100, 200, true, true))
        assertEquals(2, NativeHubAvailability.state(100, 200, false, true))
        assertEquals(0, NativeHubAvailability.state(0, 200, true, true))
        assertEquals(0, NativeHubAvailability.state(100, 200, true, false))
        assertEquals(0, NativeHubAvailability.state(200, 100, true, true))
        assertEquals(0, NativeHubAvailability.state(100, 100 + 86_400_001, true, true))
    }
}
