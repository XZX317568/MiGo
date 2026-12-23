package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

class RememberedDevicePresentationTest {
    @Test fun selectingAnotherDeviceCannotBorrowTheLastVerifiedModel() {
        assertEquals(RememberedDevicePresentation(), RememberedDevicePresentation.select(
            "BB", "AA", "My AirPods", "A3049", null, null))
    }
    @Test fun retainedIdentityIsScopedToItsDeviceAcrossRestarts() {
        assertEquals(RememberedDevicePresentation("My AirPods", "A3049"),
            RememberedDevicePresentation.select("aa", "AA", "My AirPods", "A3049", null, null))
        assertEquals(RememberedDevicePresentation("Other", "A2032"),
            RememberedDevicePresentation.select("BB", "AA", "My AirPods", "A3049", "Other", "A2032"))
    }
    @Test fun emptySelectionCannotShowHistoricalIdentity() {
        assertEquals(RememberedDevicePresentation(), RememberedDevicePresentation.select(
            "", "AA", "My AirPods", "A3049", "Other", "A2032"))
    }
}
