package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HookProcessFilterTest {

    private fun src(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/java/me/hyperpods/bridge/xposed/$rel")
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        throw AssertionError("Missing source $rel")
    }

    @Test
    fun securityCenterHooksOnlyRemoteWidgetProviderProcess() {
        assertTrue(HookProcessFilter.shouldHookSecurityCenter("com.miui.securitycenter.remote"))
        assertFalse(HookProcessFilter.shouldHookSecurityCenter("com.miui.securitycenter"))
        assertFalse(HookProcessFilter.shouldHookSecurityCenter("com.miui.securitycenter:ui"))
        assertFalse(HookProcessFilter.shouldHookSecurityCenter("com.miui.securitycenter:cache"))
        assertFalse(HookProcessFilter.shouldHookSecurityCenter("com.miui.securitycenter.cache"))
    }

    @Test
    fun settingsHooksOnlyMainUiProcess() {
        assertTrue(HookProcessFilter.shouldHookSettings("com.android.settings"))
        assertFalse(HookProcessFilter.shouldHookSettings("com.android.settings:remote"))
        assertFalse(HookProcessFilter.shouldHookSettings("com.android.settings:provider"))
    }

    @Test
    fun milinkHooksMainAndUiServiceProcesses() {
        assertTrue(HookProcessFilter.shouldHookCirculate("com.milink.service"))
        assertTrue(HookProcessFilter.shouldHookCirculate("com.milink.service:ui"))
        assertFalse(HookProcessFilter.shouldHookCirculate("com.milink.service:audio"))
        assertFalse(HookProcessFilter.shouldHookCirculate("com.milink.service:core"))
        assertFalse(HookProcessFilter.shouldHookCirculate("com.milink.service:subSystemHealth"))
    }

    @Test
    fun officialWidgetBatteryAndNativeSkipXiaomiBluetooth() {
        assertTrue(HookProcessFilter.shouldHookOfficialWidgetBattery("com.android.bluetooth", "com.android.bluetooth"))
        assertTrue(HookProcessFilter.shouldHookOfficialWidgetBattery("com.google.android.bluetooth", "com.google.android.bluetooth"))
        assertFalse(HookProcessFilter.shouldHookOfficialWidgetBattery("com.xiaomi.bluetooth", "com.xiaomi.bluetooth"))
        assertFalse(HookProcessFilter.shouldHookOfficialWidgetBattery("com.xiaomi.bluetooth", "com.xiaomi.bluetooth:ui"))
        assertFalse(HookProcessFilter.shouldLoadBluetoothNative("com.xiaomi.bluetooth", "com.xiaomi.bluetooth"))
        assertTrue(HookProcessFilter.shouldLoadBluetoothNative("com.android.bluetooth", "com.android.bluetooth"))
    }

    @Test
    fun bluetoothHooksRetriesWithBackoffAndUserUnlockReceiver() {
        val hooks = src("BluetoothHooks.kt")
        assertTrue(hooks.contains("VENDOR_PREF_RETRY_DELAYS_MS"))
        assertTrue(hooks.contains("ACTION_USER_UNLOCKED"))
        assertTrue(hooks.contains("ACTION_BOOT_COMPLETED"))
        assertTrue(hooks.contains("observeUserUnlock(app)"))
        assertTrue(hooks.contains("vendorPreference.confirmed()"))
    }

    @Test
    fun settingsInjectorSkipsUnrelatedSubSettingsBeforeLoggingOrPluginProbing() {
        val settings = src("SettingsInjector.kt")
        val onResume = settings.substringAfter("activityClass, \"onResume\"").substringBefore("private fun hookAncController")
        val skipIdx = onResume.indexOf("if (!isAirpodsActivity && DeviceSupport.target(act) == null)")
        val logIdx = onResume.indexOf("log(\"activity onResume \$name\")")
        val hookIdx = onResume.indexOf("tryHookPluginClasses(")
        assertTrue("SubSettings target gate must exist", skipIdx > 0)
        assertTrue("Unrelated SubSettings must return before logging", skipIdx < logIdx)
        assertTrue("Unrelated SubSettings must return before tryHookPluginClasses", skipIdx < hookIdx)
        assertTrue("Missing AncController log must be deduplicated per ClassLoader", settings.contains("loggedMissingAncLoaders.add("))
    }

    @Test
    fun vendorPreferenceStateTracksConfirmedSeparatelyFromEnabled() {
        val state = VendorPreferenceState()
        assertFalse(state.confirmed())
        assertFalse(state.enabled())
        val t1 = state.beginRead()
        assertFalse(state.confirmed())
        assertTrue(state.accept(t1, false))
        assertTrue("Explicit false is confirmed", state.confirmed())
        assertFalse(state.enabled())
        val t2 = state.beginRead()
        assertFalse(state.confirmed())
        assertTrue(state.accept(t2, true))
        assertTrue(state.confirmed())
        assertTrue(state.enabled())
    }
}
