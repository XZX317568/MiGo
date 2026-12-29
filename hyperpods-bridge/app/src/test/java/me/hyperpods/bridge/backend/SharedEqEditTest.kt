package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

class SharedEqEditTest {
    private val edit = SharedEqEdit("AA:BB:CC:DD:EE:FF", 17L, SharedEqValue.RECOMMENDED,
        SharedEqValue(true, 0, 50, 100))

    private fun snapshot(): ControlUiSnapshot {
        val fields = linkedMapOf<String, String>()
        for ((id, value) in mapOf("eq_enabled" to "false", "eq_low" to "50", "eq_mid" to "50", "eq_high" to "50")) {
            fields["setting_${id}_state"] = "confirmed"
            fields["setting_${id}_confirmed"] = value
        }
        return ControlUiSnapshot(17, 1, edit.address, true, 0, textValues = fields,
            booleanValues = mapOf("eq_enabled" to true), intValues = mapOf("eq_low" to 99))
    }

    @Test fun projectionUsesOneScopedSettledReadbackAndNeverLegacyValues() {
        val snapshot = snapshot()
        assertEquals(SharedEqSnapshot(edit.address, 17, SharedEqValue.RECOMMENDED), SharedEqSnapshot.from(snapshot))
        assertEquals(edit, SharedEqSnapshot.from(snapshot)!!.edit(edit.target))
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues = emptyMap())))
        assertNull(SharedEqSnapshot.from(snapshot.copy(connected = false)))
        assertNull(SharedEqSnapshot.from(snapshot.copy(sessionId = 0)))
        assertNull(SharedEqSnapshot.from(snapshot.copy(deviceAddress = "")))
    }

    @Test fun sameDeviceSavedAndRecalledEqStayEditableWhileUnknownPendingFailClosed() {
        val snapshot = snapshot()
        val pending = snapshot.textValues + mapOf("setting_eq_low_state" to "requested", "setting_eq_low_target" to "75")
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues = pending)))
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues = pending + mapOf("setting_eq_low_state" to "unconfirmed"))))
        for (phase in listOf("remembered", "local")) {
            val saved = pending + mapOf("setting_eq_low_state" to phase,
                "setting_eq_low_recalled" to "a", "setting_eq_low_local" to "50")
            assertEquals(
                SharedEqSnapshot(edit.address, 17, SharedEqValue.RECOMMENDED, SharedEqSnapshot.Source.PREVIOUS),
                SharedEqSnapshot.from(snapshot.copy(textValues = saved))
            )
        }
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues =
            pending + ("setting_eq_low_state" to "failed") + ("setting_eq_low_write_failed" to "true"))))
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues =
            snapshot.textValues + ("setting_eq_low_confirmed" to "101"))))
        val allUnknown = listOf("eq_enabled", "eq_low", "eq_mid", "eq_high")
            .associate { "setting_${it}_state" to "unknown" }
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues = allUnknown)))
        assertNull(SharedEqSnapshot.from(snapshot.copy(textValues = allUnknown.mapValues { "failed" })))
    }
}
