package com.tencent.mobileqq.activity
import android.content.Context
import android.os.Bundle
import com.tencent.mobileqq.app.QBaseActivity
import com.tencent.mobileqq.gesturelock.BaseGesturePWDUtil
import de.robv.android.xposed.XposedHelpers
import mqq.app.AppRuntime
class GesturePWDUnlockActivity(context: Context, @JvmField var app: AppRuntime) : QBaseActivity(context) {
    var succeeds = true
    fun doOnCreate(bundle: Bundle?) = Unit
    fun unLockFailed() = Unit
    fun onUnlockFailedOutRange() = Unit
    fun onPatternDetected(pattern: List<*>) {
        // Original host outcome is controlled by the fixture. The list is never inspected.
        if (succeeds) XposedHelpers.callStaticMethod(BaseGesturePWDUtil::class.java, "setGestureLocking", this, false)
        else XposedHelpers.callMethod(this, "unLockFailed")
    }
}
