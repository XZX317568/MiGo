package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DiagnosticExportTest {
    @After fun clear() = DiagnosticEventHistory.clear()

    private fun snapshot() = DiagnosticExportSnapshot(
        "0.2.0+test", "Xiaomi", "Redmi Turbo 4 Pro", "17", 37, "OS4-test", "2026-10-01", "A3049", true,
        SupportConnection.CONTROL_READY,
        listOf(SupportCapabilityState(SupportCapability.CONTROL, SupportAvailability.AVAILABLE,
            SupportReason.HANDSHAKE_AND_MODEL_CONFIRMED)),
        emptyList(), emptyList(), 100_000L
    )

    @Test fun reportUsesFixedFieldsAndNeverClaimsPhysicalValidation() {
        val text = DiagnosticExport.render(snapshot())
        assertTrue(text.contains("headphone_model=A3049"))
        assertTrue(text.contains("aacp_control=available; reason=handshake_and_model_confirmed"))
        assertTrue(text.contains("multi_device=unverified; reason=not_observed"))
        assertTrue(text.contains("physical_acceptance=pending"))
        assertTrue(text.contains("clean_rootless_rom_acceptance=pending"))
    }

    @Test fun arbitraryDiagnosticExtraNeverEntersTheReport() {
        val sensitive = "AA:BB:CC:DD:EE:FF serial123 notification body 0123456789abcdef0123456789abcdef"
        val item = DiagnosticItem(DiagnosticKind.HOST, R.string.row_host_wiring,
            DiagnosticLevel.ISSUE, R.string.diag_read_unknown, extra = sensitive)
        val text = DiagnosticExport.render(snapshot().copy(checks = listOf(DiagnosticSupportReader.safeCheck(item))))
        assertTrue(text.contains("host=issue; reason=host_unavailable"))
        for (secret in sensitive.split(' ')) assertFalse(text.contains(secret))
    }

    @Test fun unknownWireReasonCannotCarryArbitraryTextIntoReport() {
        assertEquals(SupportReason.NOT_OBSERVED, SupportReason.fromWire("IRK=0123456789abcdef0123456789abcdef"))
        assertEquals(SupportReason.AWAITING_READBACK, SupportReason.fromWire("awaiting_readback"))
    }

    @Test fun metadataIsBoundedAndCannotInjectFieldsOrAddresses() {
        val text = DiagnosticExport.render(snapshot().copy(
            phoneModel = "AA:BB:CC:DD:EE:FF\nforged=value", appVersion = "0123456789abcdef0123456789abcdef",
            headphoneModel = "A3049\nserial123", securityPatch = "private-value"))
        assertFalse(text.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(text.contains("0123456789abcdef0123456789abcdef"))
        assertFalse(text.contains("\nforged="))
        assertTrue(text.contains("headphone_model=unknown"))
        assertTrue(text.contains("security_patch=unknown"))
        assertTrue(DiagnosticExport.safeMetadata("x".repeat(1000)).length <= 96)
    }

    @Test fun addressesAreRedactedEvenWhenTheyCrossTheMetadataLimit() {
        val prefix = "Synthetic model ".padEnd(88, 'x')
        for (separator in listOf(":", "-")) {
            val address = listOf("A2", "b3", "C4", "d5", "E6", "f7").joinToString(separator)
            val report = DiagnosticExport.render(snapshot().copy(phoneModel = prefix + address))
            // Only eight characters fit, so even the replacement must be truncated.
            assertEquals("phone_model=$prefix[redacte", report.lineSequence().single { it.startsWith("phone_model=") })
        }
    }

    @Test fun longHexIsRedactedWhenFewerThan24DigitsFitBeforeTheLimit() {
        val prefix = "Synthetic build ".padEnd(73, 'x')
        val report = DiagnosticExport.render(snapshot().copy(systemBuild = prefix + "0123456789abcdEF01234567"))
        assertEquals("system_build=$prefix[redacted]", report.lineSequence().single { it.startsWith("system_build=") })
    }

    @Test fun ordinaryMetadataRemainsReadableAtAndBelowTheLimit() {
        val model = "Synthetic Phone Model 17 Pro ".padEnd(95, 'x')
        val version = "2.4.1+preview ".padEnd(96, 'v')
        val report = DiagnosticExport.render(snapshot().copy(phoneModel = model, appVersion = version))
        assertEquals("phone_model=$model", report.lineSequence().single { it.startsWith("phone_model=") })
        assertEquals("app_version=$version", report.lineSequence().single { it.startsWith("app_version=") })
    }

    @Test fun eventHistoryIsBoundedDeduplicatedAndContainsNoFreeText() {
        repeat(50) { index ->
            DiagnosticEventHistory.observe(if (index % 2 == 0) SupportConnection.OFFLINE else SupportConnection.CONTROL_READY,
                index * 1000L)
        }
        DiagnosticEventHistory.observe(SupportConnection.CONTROL_READY, 50_000L)
        assertEquals(32, DiagnosticEventHistory.snapshot().size)
        assertEquals(18_000L, DiagnosticEventHistory.snapshot().first().elapsedMs)
        val text = DiagnosticExport.render(snapshot().copy(events = DiagnosticEventHistory.snapshot()))
        assertTrue(text.contains("51s_ago=control_ready"))
        DiagnosticEventHistory.observe(SupportConnection.UNKNOWN, 1L)
        assertEquals(1, DiagnosticEventHistory.snapshot().size)
    }

    @Test fun failuresUseTypedCategoriesWithoutRawExceptionMessages() {
        DiagnosticEventHistory.record(SupportEventKind.CONNECTION_REQUESTED, 90_000)
        DiagnosticEventHistory.record(SupportEventKind.CONNECTION_TIMEOUT, 99_000)
        val text = DiagnosticExport.render(snapshot().copy(events = DiagnosticEventHistory.snapshot()))
        assertTrue(text.contains("10s_ago=connection_requested"))
        assertTrue(text.contains("1s_ago=connection_timeout"))
    }
}
