package com.miui.circulateplus.world.headset

import android.content.Context
import android.widget.RelativeLayout

/** ROM 18.2.2.1 keeps attached CirculateDeviceInfo and HeadsetDeviceInfo as separate objects. */
class HeadSetsDetail(context: Context) : RelativeLayout(context) {
    var deviceForTest: Any? = null
    var headsetForTest: Any? = null
    fun getAttachedDeviceInfo(): Any? = deviceForTest
    fun getHeadsetDeviceInfo(): Any? = headsetForTest
}
