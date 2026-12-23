package me.hyperpods.bridge.backend

import me.hyperpods.bridge.protocol.data.BatteryStatus
import org.junit.Assert.*
import org.junit.Test

class CaseBatteryProvenanceTest {
    private fun snapshot() = ControlUiSnapshot(7, 10_000, "AA:BB:CC:DD:EE:FF", true, 0,
        textValues = mapOf("battery_reading_at" to "9500"),
        booleanValues = mapOf("notification_battery_fresh" to true),
        intValues = mapOf("battery_left" to 80, "battery_right" to 70, "battery_case" to 40))
    private fun observation() = CaseBatteryObservation("aa:bb:cc:dd:ee:ff", 7, 9, 8_000,
        40, BatteryStatus.NOT_CHARGING)

    @Test fun explicitCaseObservationKeepsItsOwnTime() {
        val display = BatteryDisplaySnapshot.from(CaseBatteryProvenance.appendReport(snapshot(), observation()))
        assertEquals(40, display.case.level)
        assertEquals(8_000L, display.caseObservedAtElapsedMs)
        assertEquals(9_500L, display.observedAtElapsedMs)
        assertFalse(display.caseHistorical)
    }

    @Test fun oldServiceKeepsItsCaseLevelButCannotInventCaseAgeFromTheGlobalClock() {
        val display = BatteryDisplaySnapshot.from(snapshot())
        assertEquals(40, display.case.level)
        assertEquals(0L, display.caseObservedAtElapsedMs)
        assertFalse(display.caseHistorical)
    }

    @Test fun differentTargetSessionOrCaseValueCannotSupplyTheTimestamp() {
        val report = observation()
        val invalid = listOf(report.copy(deviceAddress = "11:22:33:44:55:66"),
            report.copy(sessionId = 6), report.copy(level = 41),
            report.copy(status = BatteryStatus.DISCONNECTED), report.copy(level = 255),
            report.copy(receivedAtElapsedMs = 0), report.copy(receivedAtElapsedMs = 10_001))
        for (candidate in invalid) assertEquals(candidate.toString(), 0L,
            BatteryDisplaySnapshot.from(CaseBatteryProvenance.appendReport(snapshot(), candidate)).caseObservedAtElapsedMs)
        assertEquals(0L, BatteryDisplaySnapshot.from(CaseBatteryProvenance.appendReport(snapshot(), null)).caseObservedAtElapsedMs)
    }

    @Test fun oldCaseCannotBeRefreshedByANewerEarOnlyReport() {
        val newer = snapshot().copy(capturedAtElapsedMs = 1_300_001,
            textValues = mapOf("battery_reading_at" to "1300000"))
        val display = BatteryDisplaySnapshot.from(CaseBatteryProvenance.appendReport(newer, observation()))
        assertEquals(1_300_000L, display.observedAtElapsedMs)
        assertEquals(0L, display.caseObservedAtElapsedMs)
        val noCase = snapshot().copy(intValues = snapshot().intValues + ("battery_case" to -1))
        assertEquals(BatteryDisplaySnapshot.Slot(), BatteryDisplaySnapshot.from(
            CaseBatteryProvenance.appendReport(noCase, observation())).case)
    }

    @Test fun disconnectedSnapshotNeverGainsACaseReport() {
        val display = BatteryDisplaySnapshot.from(CaseBatteryProvenance.appendReport(
            snapshot().copy(connected = false), observation()))
        assertEquals(BatteryDisplaySnapshot(), display)
    }

    @Test fun decoderDoesNotTrustForeignCaseIdentityEvenWhenTheValueLooksPlausible() {
        val report = CaseBatteryProvenance.appendReport(snapshot(), observation())
        for (changed in listOf(report.copy(sessionId = 8),
            report.copy(deviceAddress = "11:22:33:44:55:66"),
            report.copy(capturedAtElapsedMs = 1_300_001))) {
            assertEquals(0L, BatteryDisplaySnapshot.from(changed).caseObservedAtElapsedMs)
        }
    }
}
