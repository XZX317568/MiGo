package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

class CurrentAdaptiveStrengthTest {
    private fun snapshot(phase: String, confirmed: String? = null, target: String? = null) =
        ControlUiSnapshot(17, 200, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("setting_adaptive_strength_state" to phase) +
                listOfNotNull(confirmed?.let { "setting_adaptive_strength_confirmed" to it },
                    target?.let { "setting_adaptive_strength_target" to it }).toMap(),
            intValues = mapOf("adaptive_strength" to 50, "strength_value" to 50))

    @Test fun requestFailureAndReportRemainDistinct() {
        val requested = CurrentAdaptiveStrength.from(snapshot("requested", "25", "75"))!!
        assertEquals(75, requested.value)
        assertEquals(25, requested.confirmed)
        assertTrue(requested.requested)
        val failed = CurrentAdaptiveStrength.from(snapshot("failed", "25", "75"))!!
        assertEquals(25, failed.value)
        assertTrue(failed.failed)
        assertFalse(failed.requested)
        assertNull(CurrentAdaptiveStrength.from(snapshot("failed", target = "75"))!!.value)
        val report = CurrentAdaptiveStrength.from(snapshot("confirmed", "75"))!!
        assertEquals(75, report.confirmed)
        assertFalse(report.requested)
    }

    @Test fun historyMalformedMetadataAndDisconnectedSessionsNeverBecomeCurrentValues() {
        val reported = snapshot("confirmed", "75")
        val invalid = listOf(snapshot("remembered", "75"), snapshot("local", "75"),
            snapshot("unknown"), snapshot("confirmed", "101"), snapshot("requested", "25", "bad"),
            reported.copy(connected = false), reported.copy(sessionId = 0), reported.copy(deviceAddress = ""))
        invalid.forEach { assertNull(CurrentAdaptiveStrength.from(it)!!.value) }
        assertNull(CurrentAdaptiveStrength.from(reported.copy(textValues = emptyMap())))
    }

    @Test fun editorValueFallsBackToRememberedOrDefaultWhileConnected() {
        assertEquals(75, CurrentAdaptiveStrength.editorValue(snapshot("confirmed", "75")))
        val remembered = snapshot("remembered", "75").let {
            it.copy(textValues = it.textValues + ("setting_adaptive_strength_recalled" to "d"))
        }
        assertEquals(75, CurrentAdaptiveStrength.editorValue(remembered))
        assertEquals(50, CurrentAdaptiveStrength.editorValue(snapshot("unknown")))
        assertNull(CurrentAdaptiveStrength.editorValue(snapshot("confirmed", "75").copy(connected = false)))
        assertNull(CurrentAdaptiveStrength.editorValue(snapshot("confirmed", "75").copy(sessionId = 0)))
    }
}
