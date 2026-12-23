package com.tencent.mobileqq.gesturelock
import android.content.Context
class BaseGesturePWDUtil { companion object {
    @JvmField var mode = 20
    @JvmField var state = 0
    @JvmField var locked = false
    @JvmField var foreground = true
    @JvmStatic fun getGesturePWDMode(context: Context, uin: String) = mode
    @JvmStatic fun getGesturePWDState(context: Context, uin: String) = state
    @JvmStatic fun getGestureLocking(context: Context) = locked
    @JvmStatic fun getAppForground(context: Context) = foreground
    @JvmStatic fun setGestureLocking(context: Context, value: Boolean) { locked = value }
    @JvmStatic fun setAppForground(context: Context, value: Boolean) { foreground = value }
    @JvmStatic fun setGesturePWD(context: Context, value: String) = Unit
    @JvmStatic fun setGesturePWDMode(context: Context, uin: String, value: Int) { mode = value }
    @JvmStatic fun clearGestureData(context: Context) { state = 0 }
} }
class GesturePWDUtils { companion object {
    @JvmStatic fun setGesturePWDState(context: Context, uin: String, value: Int) { BaseGesturePWDUtil.state = value }
} }
