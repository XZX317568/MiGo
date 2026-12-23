package com.android.bluetooth.ble.app.fastconnect.airpods

import android.view.View
import android.widget.TextView
import com.xiaomi.bluetooth.peripheral.R

/** ROM boundary fixture: default Java zeros, then independent provider/report writes. */
class AirPodsInfo(val address: String) {
    @JvmField var device = address
    @JvmField var deviceModel = ""
    @JvmField var connectState = 2
    @JvmField var leftBattery = 0
    @JvmField var rightBattery = 0
    @JvmField var boxBattery = 0
}

class MiuiAirPodsFastConnectController(@JvmField val mAirPodsInfo: AirPodsInfo) {
    @JvmField var mCurrentDevice: android.bluetooth.BluetoothDevice? = null
    @JvmField var mView: View? = null
    var nativeAnimation: android.graphics.drawable.AnimationDrawable? = null
    // Like ROM createView: the caller stores mView only after this method returns.
    fun createView(root: android.widget.LinearLayout): View {
        root.findViewById<android.widget.ImageView>(me.hyperpods.bridge.R.id.imageViewHeadset)
            ?.setImageDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLUE))
        return root
    }
    fun loadDynamicPicture(root: View) {
        nativeAnimation = android.graphics.drawable.AnimationDrawable().apply {
            addFrame(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLUE), 40)
            addFrame(android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE), 40)
        }
        root.findViewById<android.widget.ImageView>(me.hyperpods.bridge.R.id.imageViewFindHeadset)
            ?.setImageDrawable(nativeAnimation)
    }
    fun modifyView(root: View) { mView = root }
    fun setConnectSuccessLayoutDetail(root: View) {
        for ((id, value) in listOf(
            R.id.textViewHeadsetLBatteryPercent to mAirPodsInfo.leftBattery,
            R.id.textViewHeadsetBatteryPercent to mAirPodsInfo.leftBattery,
            R.id.textViewHeadsetRBatteryPercent to mAirPodsInfo.rightBattery,
            R.id.textViewBoxBatteryPercent to mAirPodsInfo.boxBattery)) {
            root.findViewById<TextView>(id)?.text = "${value.coerceAtLeast(0)}%"
        }
    }
}
