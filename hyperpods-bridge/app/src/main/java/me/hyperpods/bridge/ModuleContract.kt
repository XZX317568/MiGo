package me.hyperpods.bridge

/** Module identity stays the module's even when this code runs inside a system host process. */
internal object ModuleContract {
    const val APPLICATION_ID = BuildConfig.APPLICATION_ID
    const val A2DP_CONTROL_PERMISSION = "$APPLICATION_ID.permission.A2DP_CONTROL"
    const val CHARGING_STATE_PERMISSION = "$APPLICATION_ID.permission.CHARGING_STATE"
    const val BATTERY_METADATA_PERMISSION = "$APPLICATION_ID.permission.BATTERY_METADATA"
    const val VENDOR_AUTHORITY = "$APPLICATION_ID.vendor"
    const val ENHANCEMENTS_PAUSED_KEY = "system_enhancements_paused"
    const val ENHANCEMENTS_ACTION = "$APPLICATION_ID.action.SYSTEM_ENHANCEMENTS_CHANGED"
    const val EXTRA_PAUSED = "paused"

    /** Hosts supported by both Xposed entry points, including the optional Google Bluetooth stack. */
    val INJECTION_HOSTS = listOf(
        "com.android.settings",
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.xiaomi.bluetooth",
        "com.milink.service",
        "com.miui.securitycenter"
    )
}
