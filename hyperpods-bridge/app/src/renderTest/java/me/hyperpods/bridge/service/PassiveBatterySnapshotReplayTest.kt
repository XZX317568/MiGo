package me.hyperpods.bridge.service

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import me.hyperpods.bridge.backend.ControlSnapshotVersion
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AndroidBleObservation
import me.hyperpods.bridge.protocol.AppBleBatteryStore
import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.BleObservationState
import me.hyperpods.bridge.protocol.BleProximityBattery
import me.hyperpods.bridge.protocol.VerifiedBleBattery
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real service enrichment preserves AACP truth and withdraws passive readings on access loss. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PassiveBatterySnapshotReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val target = "00:11:22:33:44:55"
    private val observation = BleObservationState(targetAddress = target)
    private val device get() = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(target)

    @Before fun setup() {
        AppBleBatteryStore.onChanged = null
        AppBleBatteryStore.clear()
        shadowOf(app).grantPermissions(*AndroidBleObservation.requiredPermissions())
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().putString("device_mac", target).commit()
    }

    @After fun cleanup() { AppBleBatteryStore.onChanged = null; AppBleBatteryStore.clear() }

    private fun snapshot() = ControlUiSnapshot(17, 10_000, target, false, 2,
        textValues = linkedMapOf("status" to "waiting", "future_text" to "", "passive_battery_source" to "old"),
        booleanValues = linkedMapOf("notification_battery_fresh" to false, "future_flag" to false),
        intValues = linkedMapOf("battery_left" to -1, "battery_right" to 0, "future_value" to -1),
        toggles = mapOf("ear_detection" to false), choices = mapOf("microphone" to -1),
        version = ControlSnapshotVersion("service", 3))

    private fun record(case: Int = 30) {
        AppBleBatteryStore.update(observation.copy(reading = VerifiedBleBattery(target, 9_000,
            BleProximityBattery.Reading(BleProximityBattery.Slot(0, true),
                BleProximityBattery.Slot(-1, false), BleProximityBattery.Slot(case, false)))))
    }

    @Test fun verifiedPassiveReadingAddsFieldsWithoutChangingAacpOrPriorSnapshots() {
        val original = snapshot()
        record()
        val next = PassiveBatterySnapshot.append(app, original)
        assertFalse(next.connected)
        assertEquals(original.sessionId, next.sessionId)
        assertEquals(original.deviceAddress, next.deviceAddress)
        assertEquals(original.capturedAtElapsedMs, next.capturedAtElapsedMs)
        assertEquals(original.version, next.version)
        assertEquals(-1, next.intValues["battery_left"])
        assertEquals(0, next.intValues["battery_right"])
        assertEquals(0, next.intValues["passive_battery_left"])
        assertEquals(-1, next.intValues["passive_battery_right"])
        assertEquals(30, next.intValues["passive_battery_case"])
        assertEquals(true, next.booleanValues["passive_battery_left_charging"])
        assertEquals("9000", next.textValues["passive_battery_case_observed_at"])
        assertEquals("ble_verified", next.textValues["passive_battery_source"])
        assertEquals(original.textValues.keys.toList(), next.textValues.keys.take(original.textValues.size))
        assertEquals(original.intValues.keys.toList(), next.intValues.keys.take(original.intValues.size))
        assertEquals("old", original.textValues["passive_battery_source"])
        assertFalse(original.booleanValues.containsKey("passive_battery_available"))
        assertSame(original.toggles, next.toggles)
        assertSame(original.choices, next.choices)
        record(case = -1)
        val later = PassiveBatterySnapshot.append(app, original)
        assertEquals("0", later.textValues["passive_battery_case_observed_at"])
        assertEquals(-1, later.intValues["passive_battery_case"])
        assertEquals(30, next.intValues["passive_battery_case"])
    }

    @Test fun freshAacpWrongTargetAndExpiredReadingCannotReceivePassiveFields() {
        record()
        val original = snapshot()
        val authoritative = original.copy(booleanValues = mapOf("notification_battery_fresh" to true))
        assertSame(authoritative, PassiveBatterySnapshot.append(app, authoritative))
        val wrong = original.copy(deviceAddress = "00:11:22:33:44:66")
        assertSame(wrong, PassiveBatterySnapshot.append(app, wrong))
        val expired = original.copy(capturedAtElapsedMs = 9_001 + BatteryFreshness.STALE_AFTER_MS)
        assertSame(expired, PassiveBatterySnapshot.append(app, expired))
        val remembered = PassiveBatterySnapshot.append(app, original.copy(deviceAddress = ""))
        assertEquals(target, remembered.textValues["passive_battery_address"])
        assertEquals("", remembered.deviceAddress)
    }

    @Test fun lostPermissionOrBondClearsThePassiveReadingUntilANewObservation() {
        val original = snapshot()
        record()
        val permission = AndroidBleObservation.requiredPermissions().first()
        shadowOf(app).denyPermissions(permission)
        assertSame(original, PassiveBatterySnapshot.append(app, original))
        assertNull(AppBleBatteryStore.fallback(target, 10_000, false))
        shadowOf(app).grantPermissions(permission)
        assertSame(original, PassiveBatterySnapshot.append(app, original))
        record()
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        assertSame(original, PassiveBatterySnapshot.append(app, original))
        assertNull(AppBleBatteryStore.fallback(target, 10_000, false))
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        assertSame(original, PassiveBatterySnapshot.append(app, original))
        record()
        assertEquals(true, PassiveBatterySnapshot.append(app, original).booleanValues["passive_battery_available"])
    }
}
