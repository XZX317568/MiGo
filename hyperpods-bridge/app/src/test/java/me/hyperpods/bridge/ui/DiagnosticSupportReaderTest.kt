package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test

class DiagnosticSupportReaderTest {
    private fun snapshot(at: Long, states: Map<String, Int> = emptyMap(), reasons: Map<String, String> = emptyMap()) =
        ControlUiSnapshot(1, at, "AA:BB:CC:DD:EE:FF", true, 0, textValues = reasons, intValues = states)

    @Test fun absentLegacyCapabilityFieldsRemainUnverified() {
        val values = DiagnosticSupportReader.capabilities(snapshot(1_000), 1_000)
        assertEquals(SupportCapability.entries.size, values.size)
        assertTrue(values.all { it.availability == SupportAvailability.UNVERIFIED && it.reason == SupportReason.NOT_OBSERVED })
    }

    @Test fun readsOnlyDocumentedCapabilityFields() {
        val state = snapshot(1_000, mapOf("runtime_aacp_control_state" to 1, "runtime_aacp_read_state" to 2),
            mapOf("runtime_aacp_control_reason" to "handshake_and_model_confirmed", "serial" to "private-serial"))
        val values = DiagnosticSupportReader.capabilities(state, 1_500)
        assertEquals(SupportAvailability.AVAILABLE, values.single { it.capability == SupportCapability.CONTROL }.availability)
        assertEquals(SupportAvailability.UNAVAILABLE, values.single { it.capability == SupportCapability.READBACK }.availability)
        assertFalse(values.toString().contains("private-serial"))
        assertFalse(values.toString().contains(state.deviceAddress))
    }

    @Test fun staleAndFutureSnapshotsCannotClaimCurrentAvailability() {
        val fresh = snapshot(1_000, mapOf("runtime_aacp_control_state" to 1))
        for (now in listOf(999L, 16_001L)) {
            assertTrue(DiagnosticSupportReader.capabilities(fresh, now).all {
                it.availability == SupportAvailability.UNVERIFIED && it.reason == SupportReason.SNAPSHOT_EXPIRED
            })
        }
        assertTrue(DiagnosticSupportReader.isFresh(fresh, 16_000))
    }

    @Test fun unknownAvailabilityAndReasonDoNotBecomePermissionOrFreeText() {
        val values = DiagnosticSupportReader.capabilities(snapshot(1_000,
            mapOf("runtime_aacp_control_state" to 99),
            mapOf("runtime_aacp_control_reason" to "notification-private-content")), 1_000)
        val control = values.single { it.capability == SupportCapability.CONTROL }
        assertEquals(SupportAvailability.UNVERIFIED, control.availability)
        assertEquals(SupportReason.NOT_OBSERVED, control.reason)
    }
}
