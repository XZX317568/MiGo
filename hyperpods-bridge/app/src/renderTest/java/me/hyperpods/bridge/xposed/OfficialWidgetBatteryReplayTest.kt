package me.hyperpods.bridge.xposed

import android.app.Application
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import com.android.bluetooth.btservice.AdapterServiceBinder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class OfficialWidgetBatteryReplayTest {
    private fun field(name: String) = OfficialWidgetBattery::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test fun aFailedClassLoaderAttemptCanRetryAndOnlySuccessfulHooksBecomeInstalled() {
        val installed = field("installed").getBoolean(OfficialWidgetBattery)
        val hookState = field("hookState").get(OfficialWidgetBattery)
        val originalHooks = XposedBridge.hooks.toMap()
        val method = AdapterServiceBinder::class.java.getDeclaredMethod("getBatteryLevel",
            android.bluetooth.BluetoothDevice::class.java, android.content.AttributionSource::class.java)
        val loader = AdapterServiceBinder::class.java.classLoader!!
        val missingBinder = object : ClassLoader(loader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == AdapterServiceBinder::class.java.name) throw ClassNotFoundException("early Bluetooth classloader")
                return super.loadClass(name, resolve)
            }
        }
        try {
            field("installed").setBoolean(OfficialWidgetBattery, false)
            XposedBridge.hooks.remove(method)
            OfficialWidgetBattery.installWithClassLoader("com.android.bluetooth", missingBinder)
            assertFalse("failed registration cannot close the retry gate", field("installed").getBoolean(OfficialWidgetBattery))
            assertEquals("failed", field("hookState").get(OfficialWidgetBattery))
            assertFalse(XposedBridge.hooks.containsKey(method))
            OfficialWidgetBattery.installWithClassLoader("com.android.bluetooth", loader)
            assertTrue(field("installed").getBoolean(OfficialWidgetBattery))
            assertEquals("hooked", field("hookState").get(OfficialWidgetBattery))
            val registration = XposedBridge.hooks[method]
            assertNotNull("the retry must register the real Binder member", registration)
            OfficialWidgetBattery.installWithClassLoader("com.android.bluetooth", loader)
            assertSame("successful installation remains idempotent", registration, XposedBridge.hooks[method])
        } finally {
            field("installed").setBoolean(OfficialWidgetBattery, installed)
            field("hookState").set(OfficialWidgetBattery, hookState)
            for ((member, callback) in XposedBridge.hooks.toMap()) {
                if (originalHooks[member] !== callback) XC_MethodHook.Unhook(member, callback).unhook()
            }
            originalHooks.forEach { (member, callback) ->
                if (!XposedBridge.hooks.containsKey(member)) XposedBridge.hookMethod(member, callback)
            }
        }
    }
}
