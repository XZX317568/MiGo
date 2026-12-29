package me.hyperpods.bridge.protocol

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Permission for the bonded-device list and its control connection, not BLE scans. */
internal object BluetoothConnectAccess {
    fun permission(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        Manifest.permission.BLUETOOTH_CONNECT
    else Manifest.permission.ACCESS_FINE_LOCATION // Preserve the existing Android 10/11 path.

    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, permission()) == PackageManager.PERMISSION_GRANTED
}
