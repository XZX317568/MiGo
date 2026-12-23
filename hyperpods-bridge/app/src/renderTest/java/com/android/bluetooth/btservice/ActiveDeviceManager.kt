package com.android.bluetooth.btservice

import android.bluetooth.BluetoothDevice
import android.os.Handler
import android.os.Looper

/** ROM edge only: record selector effects; the installed production hooks own all decisions. */
class ActiveDeviceManager {
    @JvmField val mHandler = Handler(Looper.getMainLooper())
    @JvmField val mA2dpConnectedDevices = mutableListOf<BluetoothDevice>()
    @JvmField var mA2dpActiveDevice: BluetoothDevice? = null
    val a2dpSelections = mutableListOf<String?>()
    val pickerSelections = mutableListOf<String?>()

    fun setA2dpActiveDevice(device: BluetoothDevice?, stopAudio: Boolean): Boolean {
        a2dpSelections += device?.address
        mA2dpActiveDevice = device
        return true
    }

    fun setActiveDevice(device: BluetoothDevice?): Boolean {
        pickerSelections += device?.address
        mA2dpActiveDevice = device
        return true
    }
}
