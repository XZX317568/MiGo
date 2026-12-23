package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class RuntimeCapabilitiesTest {
    private val host = RuntimeHostEvidence(100L, true, true, "12:34:56:78:90:AB")
    private fun capture(connected: Boolean = true, identity: Boolean = true, read: Boolean = true,
        evidence: RuntimeHostEvidence = host, address: String = evidence.localAddress) =
        RuntimeCapabilities.capture(connected, identity, read, evidence, address, 200L)

    @Test fun rootlessAacpControlAndReadDoNotRequirePrivilegedHosts() {
        val value = capture(evidence = RuntimeHostEvidence())
        assertTrue(value[RuntimeCapabilities.AACP_CONTROL].available)
        assertTrue(value[RuntimeCapabilities.AACP_READ].available)
        assertFalse(value[RuntimeCapabilities.MULTI_DEVICE].available)
        assertEquals(RuntimeAvailability.UNVERIFIED, value[RuntimeCapabilities.PRECISE_ROUTE].availability)
    }

    @Test fun socketOrRememberedModelAloneNeverAuthorizesControls() {
        assertFalse(capture(identity = false)[RuntimeCapabilities.AACP_CONTROL].available)
        assertFalse(capture(connected = false)[RuntimeCapabilities.AACP_CONTROL].available)
        assertFalse(capture(identity = false)[RuntimeCapabilities.MULTI_DEVICE].available)
    }

    @Test fun readCapabilityWaitsForThisSessionsReadback() {
        val value = capture(read = false)
        assertTrue(value[RuntimeCapabilities.AACP_CONTROL].available)
        assertEquals("awaiting_readback", value[RuntimeCapabilities.AACP_READ].reason)
        assertFalse(capture(connected = false, read = true)[RuntimeCapabilities.AACP_READ].available)
    }

    @Test fun multipointRequiresEveryRuntimeDependencyAndAdmittedIdentity() {
        assertTrue(capture()[RuntimeCapabilities.MULTI_DEVICE].available)
        assertFalse(capture(evidence = host.copy(vendorIdReady = false))[RuntimeCapabilities.MULTI_DEVICE].available)
        assertFalse(capture(evidence = host.copy(preciseRoutingReady = false))[RuntimeCapabilities.MULTI_DEVICE].available)
        assertFalse(capture(address = "02:00:00:00:00:00")[RuntimeCapabilities.MULTI_DEVICE].available)
        assertFalse(capture(identity = false)[RuntimeCapabilities.MULTI_DEVICE].available)
        assertFalse(capture(connected = false)[RuntimeCapabilities.MULTI_DEVICE].available)
    }

    @Test fun negativeEvidenceAndMissingEvidenceRemainDifferent() {
        val rejected = capture(evidence = host.copy(vendorIdReady = false))
        assertEquals(RuntimeAvailability.UNAVAILABLE, rejected[RuntimeCapabilities.VENDOR_ID].availability)
        assertEquals("vendor_hook_unavailable", rejected[RuntimeCapabilities.VENDOR_ID].reason)
        assertEquals(RuntimeAvailability.UNVERIFIED, capture(evidence = RuntimeHostEvidence())[RuntimeCapabilities.VENDOR_ID].availability)
        assertEquals(RuntimeAvailability.UNVERIFIED, rejected["future_unknown_feature"].availability)
    }

    @Test fun unactivatedAndPausedAreNotReportedAsIncompatibleHardware() {
        val gated = host.copy(vendorIdReady = false, preciseRoutingReady = false)
        val locked = RuntimeCapabilities.capture(true, true, true, gated, gated.localAddress, 200L,
            enhancementEntitled = false)
        assertTrue(locked[RuntimeCapabilities.AACP_CONTROL].available)
        assertTrue(locked[RuntimeCapabilities.AACP_READ].available)
        assertEquals(RuntimeAvailability.UNVERIFIED, locked[RuntimeCapabilities.MULTI_DEVICE].availability)
        assertEquals("enhancement_not_enabled", locked[RuntimeCapabilities.VENDOR_ID].reason)
        val paused = RuntimeCapabilities.capture(true, true, true, host, host.localAddress, 200L,
            enhancementsPaused = true, enhancementEntitled = true)
        assertEquals("system_enhancements_paused", paused[RuntimeCapabilities.MULTI_DEVICE].reason)
        assertTrue(paused[RuntimeCapabilities.AACP_CONTROL].available)
        val unentitledWhilePaused = RuntimeCapabilities.capture(true, true, true, host, host.localAddress, 200L,
            enhancementsPaused = true, enhancementEntitled = false)
        assertEquals(RuntimeAvailability.UNVERIFIED, unentitledWhilePaused[RuntimeCapabilities.MULTI_DEVICE].availability)
        assertEquals("enhancement_not_enabled", unentitledWhilePaused[RuntimeCapabilities.MULTI_DEVICE].reason)
    }

    @Test fun knownUnsupportedHardwareWinsEvenWithWorkingTransport() {
        val environment = RuntimeCapability(RuntimeAvailability.AVAILABLE, "confirmed", 17L)
        assertEquals(RuntimeAvailability.UNAVAILABLE,
            RuntimeCapabilities.intersect(false, environment, true).availability)
        assertEquals(RuntimeAvailability.UNVERIFIED,
            RuntimeCapabilities.intersect(null, environment, true).availability)
        assertEquals(RuntimeAvailability.UNVERIFIED,
            RuntimeCapabilities.intersect(true, environment, false).availability)
        assertEquals(environment, RuntimeCapabilities.intersect(true, environment, true))
    }

    @Test fun snapshotExtensionsAreStableAndDoNotExposeLocalAddress() {
        val value = capture()
        assertEquals(1, value.intValues()["runtime_aacp_control_state"])
        assertEquals("100", value.textValues()["runtime_vendor_id_observed_at"])
        assertEquals(RuntimeCapabilities.IDS.size, value.intValues().size)
        assertFalse(value.textValues().values.any { it.contains(host.localAddress) })
        assertFalse(value.textValues().keys.any { it.contains("mac") })
    }

    @Test fun placeholderAddressesCannotAuthorizeMultipoint() {
        for (address in listOf("", "00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "not an address")) {
            assertFalse(address, RuntimeCapabilities.validLocalAddress(address))
            assertFalse(host.copy(localAddress = address).multipointAvailable)
        }
    }
}
