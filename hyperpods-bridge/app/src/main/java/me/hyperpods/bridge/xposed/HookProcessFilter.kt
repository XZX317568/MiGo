package me.hyperpods.bridge.xposed

/**
 * Process-level dispatch filter for [HyperPodsModule].
 *
 * LSPosed loads the module into every process spawned by a scoped package, even when
 * the hooked surface lives in only one process (for example, `WidgetProvider` only runs
 * in `com.miui.securitycenter.remote`, Settings UI only runs in `com.android.settings`,
 * and `CirculateWorldActivity` / `MLCardViewHostService` run in `com.milink.service`
 * on older HyperOS builds or `com.milink.service:ui` on newer MiLink builds).
 *
 * Filtering at entry avoids injecting unnecessary hooks into unrelated host processes
 * (`com.miui.securitycenter` main/ui/cache, `com.android.settings:remote`,
 * `com.milink.service:audio`, `com.milink.service:core`, `com.milink.service:subSystemHealth`,
 * or trying to hook AOSP `AdapterServiceBinder` inside `com.xiaomi.bluetooth`).
 */
internal object HookProcessFilter {

    const val SECURITY_CENTER_WIDGET_PROCESS = "com.miui.securitycenter.remote"
    const val SETTINGS_UI_PROCESS = "com.android.settings"
    const val MILINK_MAIN_PROCESS = "com.milink.service"
    const val MILINK_UI_PROCESS = "com.milink.service:ui"

    fun shouldHookSecurityCenter(processName: String): Boolean =
        processName.isEmpty() || processName == SECURITY_CENTER_WIDGET_PROCESS

    fun shouldHookSettings(processName: String): Boolean =
        processName.isEmpty() || processName == SETTINGS_UI_PROCESS

    fun shouldHookCirculate(processName: String): Boolean =
        processName.isEmpty() || processName == MILINK_MAIN_PROCESS || processName == MILINK_UI_PROCESS

    fun shouldHookOfficialWidgetBattery(packageName: String, processName: String): Boolean =
        BluetoothHooks.isProfileHost(packageName) &&
            (processName.isEmpty() || processName == packageName)

    fun shouldLoadBluetoothNative(packageName: String, processName: String): Boolean =
        BluetoothHooks.isProfileHost(packageName) &&
            (processName.isEmpty() || processName == packageName)
}
