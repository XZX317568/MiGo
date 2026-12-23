package com.android.bluetooth.btservice

import android.bluetooth.BluetoothDevice
import android.content.AttributionSource

/** Real reflective member used by the official-widget hook registration replay. */
class AdapterServiceBinder {
    @Suppress("UNUSED_PARAMETER")
    fun getBatteryLevel(device: BluetoothDevice, source: AttributionSource): Int = -1
}
