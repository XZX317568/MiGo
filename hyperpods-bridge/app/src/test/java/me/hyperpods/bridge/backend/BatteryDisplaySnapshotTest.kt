package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

class BatteryDisplaySnapshotTest {
    private fun snapshot(connected: Boolean = true, fresh: Boolean = true) = ControlUiSnapshot(
        5L, 10_000L, "AA:BB:CC:DD:EE:FF", connected, 0,
        textValues = mapOf("battery_reading_at" to "9000", "passive_battery_observed_at" to "8000"),
        booleanValues = mapOf("notification_battery_fresh" to fresh, "passive_battery_available" to true,
            "battery_left_charging" to true, "battery_case_charging" to true,
            "passive_battery_right_charging" to true),
        intValues = mapOf("battery_left" to 0, "battery_right" to 72, "battery_case" to -1,
            "passive_battery_left" to 60, "passive_battery_right" to 110, "passive_battery_case" to 30))

    @Test fun freshAacpWinsAsAWholeAndDoesNotFillUnknownCaseFromBle() {
        val display = BatteryDisplaySnapshot.from(snapshot())
        assertFalse(display.approximate)
        assertEquals(9000L, display.observedAtElapsedMs)
        assertEquals(BatteryDisplaySnapshot.Slot(0, true), display.left)
        assertEquals(BatteryDisplaySnapshot.Slot(72, false), display.right)
        assertEquals(BatteryDisplaySnapshot.Slot(), display.case)
    }

    @Test fun verifiedPassiveBatteryIsApproximateAndNeverChargesUnknownSlots() {
        for (source in listOf(snapshot(fresh = false), snapshot(connected = false))) {
            val display = BatteryDisplaySnapshot.from(source)
            assertTrue(display.approximate)
            assertEquals(8000L, display.observedAtElapsedMs)
            assertEquals(BatteryDisplaySnapshot.Slot(60, false), display.left)
            assertEquals(BatteryDisplaySnapshot.Slot(), display.right)
            assertEquals(BatteryDisplaySnapshot.Slot(30, false), display.case)
            assertTrue(display.caseHistorical)
            assertEquals("old services have no individual case timestamp", 0L, display.caseObservedAtElapsedMs)
        }
    }

    @Test fun verifiedBleCaseUsesTheSameTargetObservationWithAnExplicitHistoricalLabel() {
        val source = snapshot(fresh = false)
        val reading = source.copy(textValues = source.textValues + mapOf(
            "passive_battery_source" to "ble_verified",
            "passive_battery_address" to "aa:bb:cc:dd:ee:ff",
            "passive_battery_case_observed_at" to "8000"))
        val display = BatteryDisplaySnapshot.from(reading)
        assertEquals(8000L, display.caseObservedAtElapsedMs)
        assertTrue(display.caseHistorical)
        assertEquals(BatteryDisplaySnapshot(), BatteryDisplaySnapshot.from(reading.copy(
            deviceAddress = "11:22:33:44:55:66")))
        for (at in listOf("0", "10001", "unknown")) {
            assertEquals(0L, BatteryDisplaySnapshot.from(reading.copy(
                textValues = reading.textValues + ("passive_battery_case_observed_at" to at))).caseObservedAtElapsedMs)
        }
        assertEquals(0L, BatteryDisplaySnapshot.from(reading.copy(
            textValues = reading.textValues - "passive_battery_address")).caseObservedAtElapsedMs)
    }

    @Test fun aFreshAacpReportWithAnUnknownCaseCannotAcquireBleCaseTimeOrHistory() {
        val source = snapshot()
        val display = BatteryDisplaySnapshot.from(source.copy(textValues = source.textValues + mapOf(
            "passive_battery_source" to "ble_verified",
            "passive_battery_address" to source.deviceAddress,
            "passive_battery_case_observed_at" to "8000")))
        assertEquals(BatteryDisplaySnapshot.Slot(), display.case)
        assertEquals(0L, display.caseObservedAtElapsedMs)
        assertFalse(display.caseHistorical)
    }

    @Test fun missingOrWithdrawnEvidenceCannotExposeCachedNumbers() {
        val source = snapshot(fresh = false)
        assertEquals(BatteryDisplaySnapshot(), BatteryDisplaySnapshot.from(source.copy(
            booleanValues = source.booleanValues + ("passive_battery_available" to false))))
        assertEquals(BatteryDisplaySnapshot(), BatteryDisplaySnapshot.from(null))
    }
}
