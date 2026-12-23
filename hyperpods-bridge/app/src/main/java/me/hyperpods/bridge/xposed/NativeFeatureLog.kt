package me.hyperpods.bridge.xposed

import android.util.Log
import de.robv.android.xposed.XposedBridge


/** Same host diagnostics for every extracted responsibility. */
internal object NativeFeatureLog {
    private const val TAG = "HyperPods/Features"
    fun log(msg: String) {
        Log.i(TAG, msg)
        XposedBridge.log("$TAG: $msg")
    }
}
