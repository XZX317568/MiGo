package me.hyperpods.bridge.xposed

/**
 * Packages that may host HyperOS AirPods / wearable device UI.
 * Confirmed on onyx OS3.0.303: [com.xiaomi.bluetooth]
 */
object HyperOsTargets {

    private val known = setOf(
        "com.android.settings",
        "com.xiaomi.bluetooth",
    )

    fun isDeviceCenterPackage(packageName: String): Boolean = packageName in known

    /**
     * 可能承载蓝牙栈的进程（模块 scope 同时声明了 AOSP 栈与小米插件）。
     *
     * 为什么必须**一处定义**（2026-10-22 审查 H4/H5）：同一件事原来有三份互相矛盾的清单 ——
     * `SecurityCenterBatteryFeed.TARGETS` 只发 `com.android.bluetooth`、
     * `OfficialWidgetBattery` 的白名单只认 `com.android.bluetooth`/`com.google.android.bluetooth`、
     * `FastConnectBattery.HOSTS` 却是「小米 + AOSP 双发」。定向广播发错包名时 `sendBroadcast`
     * **不报错**，于是表现为「日志像成功、功能不动」。
     */
    val BLUETOOTH_STACKS = setOf(
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.xiaomi.bluetooth",
    )
}
