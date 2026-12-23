package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.service.HostWiringHealth

class EnhancementDiagnosticTest {
    @Test fun deliberatePauseIsNeutralEvenWhenPreviousHostReportWasBad() {
        for (wired in listOf(true, false)) for (unlocked in listOf(true, false))
            assertEquals(StatusTone.NEUTRAL,
                HostWiringStatus.tone(HostWiringHealth.State.PAUSED, wired, false, unlocked))
    }

    @Test fun eachHostHasItsOwnExportIdAndPauseReason() {
        assertEquals(3, SupportCapability.entries.count { it.wireId in
            setOf("native_settings", "native_hub", "official_widget") })
        assertEquals(SupportReason.SYSTEM_ENHANCEMENTS_PAUSED, SupportReason.fromWire("system_enhancements_paused"))
        assertEquals(SupportReason.HOST_WIRING_OBSERVED, SupportReason.fromWire("host_wiring_observed"))
        assertEquals(SupportReason.NATIVE_CARD_WIRING_OBSERVED, SupportReason.fromWire("native_card_wiring_observed"))
    }
}
