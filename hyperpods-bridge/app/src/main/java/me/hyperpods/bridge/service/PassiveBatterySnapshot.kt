package me.hyperpods.bridge.service

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AndroidBleObservation
import me.hyperpods.bridge.protocol.AppBleBatteryStore

/** Enrich once at the service boundary. Original AACP fields retain their existing contract. */
internal object PassiveBatterySnapshot {
    @android.annotation.SuppressLint("MissingPermission") // Required permissions checked before reading the bond.
    fun append(context: Context, snapshot: ControlUiSnapshot): ControlUiSnapshot {
        if (AndroidBleObservation.requiredPermissions().any {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
            AppBleBatteryStore.clear()
            return snapshot
        }
        val target = snapshot.deviceAddress.ifBlank {
            context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
                .getString("device_mac", "").orEmpty()
        }
        val reading = AppBleBatteryStore.fallback(target, snapshot.capturedAtElapsedMs,
            snapshot.booleanValues["notification_battery_fresh"] == true) ?: return snapshot
        // Permission and bond may change after the Activity leaves the foreground.
        val paired = runCatching {
            context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                ?.getRemoteDevice(target)?.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED
        }.getOrDefault(false)
        if (!paired) { AppBleBatteryStore.clear(); return snapshot }
        return snapshot.withValues(
            textValues = mapOf("passive_battery_source" to "ble_verified",
                "passive_battery_observed_at" to reading.observedAtElapsedMs.toString(),
                "passive_battery_address" to reading.targetAddress,
                "passive_battery_case_observed_at" to
                    (if (reading.battery.case.level in 0..100) reading.observedAtElapsedMs else 0L).toString()),
            booleanValues = mapOf("passive_battery_available" to true,
                "passive_battery_left_charging" to reading.battery.left.charging,
                "passive_battery_right_charging" to reading.battery.right.charging,
                "passive_battery_case_charging" to reading.battery.case.charging),
            intValues = mapOf("passive_battery_left" to reading.battery.left.level,
                "passive_battery_right" to reading.battery.right.level,
                "passive_battery_case" to reading.battery.case.level))
    }
}
