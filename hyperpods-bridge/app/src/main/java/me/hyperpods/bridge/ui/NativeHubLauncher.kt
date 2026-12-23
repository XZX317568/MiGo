package me.hyperpods.bridge.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import me.hyperpods.bridge.R
import me.hyperpods.bridge.widget.BatterySnapshotStore
import me.hyperpods.bridge.widget.WidgetPresentation

/** Uses the ROM's existing device-card route; never creates a replacement control panel. */
internal object NativeHubLauncher {
    const val HOST = "com.milink.service"
    const val ACTIVITY = "com.miui.circulate.world.CirculateWorldActivity"
    const val EXTRA_DEVICE_ID = "extra_device_id"

    // ROM 18.2.2.1: HeadsetDeviceManager.deviceId = HeadsetInfo.address;
    // CirculateWorldActivity -> MainFragment.v1/e1 -> MLCardManagerHost.
    fun targetAddress(snapshot: BatterySnapshotStore.Snapshot): String? =
        snapshot.deviceAddress.trim().uppercase().takeIf {
            WidgetPresentation.snapshotIsFresh(snapshot) &&
                (snapshot.connected || snapshot.systemLinkUp) &&
                Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}").matches(it)
        }

    fun intent(context: Context): Intent? {
        if (me.hyperpods.bridge.service.NativeHubAvailability.state(context) != 1) return null
        val address = targetAddress(BatterySnapshotStore.read(context))
        if (address == null) {
            return null
        }
        return Intent("com.milink.service.deviceworld")
            .setClassName(HOST, ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_DEVICE_ID, address)
            .takeIf { it.resolveActivity(context.packageManager) != null }
    }

    fun failed(context: Context) {
        Toast.makeText(context, R.string.review_hub_unavailable, Toast.LENGTH_LONG).show()
    }
}
