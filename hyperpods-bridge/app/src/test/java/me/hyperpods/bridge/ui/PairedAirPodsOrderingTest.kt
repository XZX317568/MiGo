package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class PairedAirPodsOrderingTest {
    @Test fun currentThenVerifiedDevicesComeFirstRegardlessOfTheirNames() {
        val namedOnly = PairedAirPodsDevice("AirPods Pro", "11:22:33:44:55:66")
        val unknown = PairedAirPodsDevice("AAA Headphones", "22:22:33:44:55:66")
        val verified = PairedAirPodsDevice("旅行耳机", "33:22:33:44:55:66", "A3049")
        val current = PairedAirPodsDevice("ZZZ", "44:22:33:44:55:66", current = true)
        assertFalse("A name is not model proof", namedOnly.previouslyVerified)
        assertTrue(verified.previouslyVerified)
        assertEquals(listOf(current, verified, unknown, namedOnly),
            PairedAirPodsOrdering.sorted(listOf(namedOnly, unknown, verified, current)))
    }

    @Test fun suffixExpandsOnlyWhenTwoAddressesActuallyCollide() {
        val first = PairedAirPodsDevice("旅行耳机", "11:22:33:44:55:66")
        val second = PairedAirPodsDevice("旅行耳机", "22:22:33:44:55:77")
        assertEquals("55:66", PairedAirPodsOrdering.addressSuffix(first, listOf(first, second)))
        val collision = second.copy(address = "22:22:33:44:55:66")
        assertEquals(first.address, PairedAirPodsOrdering.addressSuffix(first, listOf(first, collision)))
    }
}
