package me.hyperpods.bridge.protocol.data

import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.protocol.FastConnectBattery
import org.junit.Assert.*
import org.junit.Test

/** Exercise wire decoding through the same normalized snapshot and charge mask as system UI. */
class BatteryComponentMappingTest {
    private val left = Battery(BatteryComponent.LEFT, 95, BatteryStatus.CHARGING)
    private val right = Battery(BatteryComponent.RIGHT, 63, BatteryStatus.NOT_CHARGING)
    private val case = Battery(BatteryComponent.CASE, 42, BatteryStatus.NOT_CHARGING)

    private fun packet(vararg slots: Battery): ByteArray = ByteArray(22).also { data ->
        byteArrayOf(4, 0, 4, 0, 4, 0).copyInto(data)
        data[6] = 3
        slots.forEachIndexed { i, slot ->
            val offset = 7 + i * 5
            data[offset] = slot.component.toByte()
            data[offset + 2] = slot.level.toByte()
            data[offset + 3] = slot.status.toByte()
        }
    }

    private fun snapshot(parser: AirPodsNotifications.BatteryNotification, vararg slots: Battery): AppBatterySnapshot {
        assertTrue(parser.setBattery(packet(*slots)))
        return AppBatterySnapshot.fromReport(1, 1, parser.getBattery())
    }

    private fun mask(report: AppBatterySnapshot) = FastConnectBattery.chargeMask(
        report.left.charging, report.right.charging, report.case.charging)

    @Test fun rightInUseLeftChargingSurvivesEveryWireOrder() {
        for (slots in listOf(listOf(left, right, case), listOf(right, left, case),
            listOf(case, right, left), listOf(case, left, right),
            listOf(left, case, right), listOf(right, case, left))) {
            val parser = AirPodsNotifications.BatteryNotification()
            val report = snapshot(parser, *slots.toTypedArray())
            assertEquals(listOf(left, right, case), parser.getBattery())
            assertEquals(AppBatterySnapshot.Slot(95, true), report.left)
            assertEquals(AppBatterySnapshot.Slot(63, false), report.right)
            assertEquals(AppBatterySnapshot.Slot(42, false), report.case)
            assertEquals(FastConnectBattery.CHARGE_LEFT, mask(report))
        }
    }

    @Test fun leftInUseRightChargingIsNotMirrored() {
        val report = snapshot(AirPodsNotifications.BatteryNotification(),
            right.copy(status = BatteryStatus.OPTIMIZED_CHARGING),
            left.copy(status = BatteryStatus.NOT_CHARGING), case)
        assertEquals(AppBatterySnapshot.Slot(95, false), report.left)
        assertEquals(AppBatterySnapshot.Slot(63, true), report.right)
        assertEquals(FastConnectBattery.CHARGE_RIGHT, mask(report))
    }

    @Test fun aNewOrderReplacesThePreviousReportWithoutKeepingOldCharging() {
        val parser = AirPodsNotifications.BatteryNotification()
        snapshot(parser, left, right, case)
        val report = snapshot(parser, right.copy(status = BatteryStatus.CHARGING), case,
            left.copy(status = BatteryStatus.NOT_CHARGING))
        assertEquals(FastConnectBattery.CHARGE_RIGHT, mask(report))
        assertEquals(95, report.left.level)
        assertEquals(63, report.right.level)
    }

    @Test fun missingUnknownComponentDoesNotBorrowItsPositionOrOldReading() {
        val parser = AirPodsNotifications.BatteryNotification()
        snapshot(parser, left, right, case)
        val report = snapshot(parser, right, Battery(0xff, 99, BatteryStatus.CHARGING), case)
        assertEquals(AppBatterySnapshot.Slot(), report.left)
        assertEquals(AppBatterySnapshot.Slot(63, false), report.right)
        assertEquals(0, mask(report))
    }

    @Test fun conflictingDuplicateComponentIsUnknownRatherThanAssignedToAnotherEar() {
        val report = snapshot(AirPodsNotifications.BatteryNotification(),
            right, right.copy(status = BatteryStatus.CHARGING), case)
        assertEquals(AppBatterySnapshot.Slot(), report.left)
        assertEquals(AppBatterySnapshot.Slot(), report.right)
        assertEquals(AppBatterySnapshot.Slot(42, false), report.case)
    }

    @Test fun disconnectedAndUnknownReadingsStayWithTheirActualComponent() {
        val report = snapshot(AirPodsNotifications.BatteryNotification(),
            right.copy(status = BatteryStatus.DISCONNECTED), case,
            left.copy(level = 0xff))
        assertEquals(AppBatterySnapshot.Slot(), report.left)
        assertEquals(AppBatterySnapshot.Slot(), report.right)
        assertEquals(AppBatterySnapshot.Slot(42, false), report.case)
        assertEquals(0, mask(report))
    }
}
