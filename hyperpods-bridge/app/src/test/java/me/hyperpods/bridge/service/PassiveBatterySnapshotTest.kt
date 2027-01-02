package me.hyperpods.bridge.service

import android.content.ContextWrapper
import android.content.pm.PackageManager
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AppBleBatteryStore
import me.hyperpods.bridge.protocol.BleObservationState
import me.hyperpods.bridge.protocol.BleProximityBattery
import me.hyperpods.bridge.protocol.VerifiedBleBattery
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Regular JVM coverage for the service boundary, without the opt-in rendering source set. */
class PassiveBatterySnapshotTest {
    private val target = "AA:BB:CC:DD:EE:FF"
    private class PermissionContext(private val granted: Boolean) : ContextWrapper(null) {
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    }

    @Before fun resetStore() { AppBleBatteryStore.clear() }
    @After fun cleanupStore() { AppBleBatteryStore.clear() }

    private fun snapshot(freshAacp: Boolean = false) = ControlUiSnapshot(1, 2000, target, false, 0,
        booleanValues = mapOf("notification_battery_fresh" to freshAacp),
        intValues = mapOf("battery_left" to 90))

    private fun record() = AppBleBatteryStore.update(BleObservationState(targetAddress = target,
        reading = VerifiedBleBattery(target, 1000,
            BleProximityBattery.Reading(BleProximityBattery.Slot(80),
                BleProximityBattery.Slot(), BleProximityBattery.Slot()))))

    @Test fun revokedPermissionGloballyClearsSharedEvidence() {
        record()
        val original = snapshot()
        assertSame(original, PassiveBatterySnapshot.append(PermissionContext(false), original))
        assertNull(AppBleBatteryStore.fallback(target, 2000, false))
    }

    @Test fun freshAacpSnapshotRemainsAuthoritativeWithoutClearingBleEvidence() {
        record()
        val original = snapshot(freshAacp = true)
        assertSame(original, PassiveBatterySnapshot.append(PermissionContext(true), original))
        assertEquals(90, original.intValues["battery_left"])
        assertEquals(80, AppBleBatteryStore.fallback(target, 2000, false)?.battery?.left?.level)
    }

    @Test fun missingEvidenceLeavesTheServiceSnapshotUntouched() {
        val original = snapshot()
        assertSame(original, PassiveBatterySnapshot.append(PermissionContext(true), original))
    }

    @Test fun unavailableBondEvidenceWithdrawsTheSharedReading() {
        record()
        val original = snapshot()
        assertSame(original, PassiveBatterySnapshot.append(PermissionContext(true), original))
        assertNull(AppBleBatteryStore.fallback(target, 2000, false))
    }
}
