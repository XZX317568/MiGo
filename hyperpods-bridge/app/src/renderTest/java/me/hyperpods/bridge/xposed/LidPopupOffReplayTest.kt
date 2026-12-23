package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.SystemClock
import com.android.bluetooth.ble.app.fastconnect.MiuiFastConnectActivity
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.service.VendorPrefProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.annotation.Config
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/** Replay actual helper, Context and Activity hooks while no control lease exists. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class LidPopupOffReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val address = "00:11:22:33:44:55"
    private val other = "22:33:44:55:66:77"
    private val registry get() = DeviceSupport::class.java.getDeclaredField("registry")
        .apply { isAccessible = true }.get(DeviceSupport) as DeviceSupportRegistry

    class Helper(context: Context) {
        @JvmField val mFastConnectService = java.lang.ref.WeakReference(context)
        fun init(looper: android.os.Looper) = Unit
        fun onDestroy() = Unit
        fun startConnectActivity(device: BluetoothDevice, flags: Int): Boolean = true
        fun showFastConnectDialog(state: Int, device: BluetoothDevice) = Unit
    }

    @Before fun setup() {
        LidSettingFixture.reset()
        SystemEnhancementGateFixture.enable(context)
        SupportLeaseFixture.resetHost()
        registry.restore(address, "A3049")
        val provider = VendorPrefProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        LidPopupPreferences.setEnabled(context, false)
        LidSettingFixture.warm(context)
        (FastConnectSheetGuard::class.java.getDeclaredField("installed").apply { isAccessible = true }
            .get(null) as AtomicBoolean).set(false)
        FastConnectSheetGuard.install(Activity::class.java.classLoader)
        NativeFastConnectRepair.install(Helper::class.java)
    }

    private fun intent(target: String? = address) =
        Intent(context, MiuiFastConnectActivity::class.java).apply {
            if (target != null) putExtra("address", target)
        }

    private fun invoke(method: Method, receiver: Any, before: Boolean, vararg args: Any?): Boolean {
        val callback = XposedBridge.hooks[method] ?: error("Missing production hook: $method")
        val param = XC_MethodHook.MethodHookParam().apply {
            this.method = method; this.thisObject = receiver; this.args = args
        }
        XC_MethodHook::class.java.getDeclaredMethod(
            if (before) "beforeHookedMethod" else "afterHookedMethod", param.javaClass
        ).apply { isAccessible = true }.invoke(callback, param)
        return param.javaClass.getDeclaredField("returnEarly").apply { isAccessible = true }.getBoolean(param)
    }

    private fun assertLaunchesBlocked(expected: Boolean, launch: Intent = intent()) {
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        val methods = XposedBridge.hooks.keys.filterIsInstance<Method>().filter {
            it.name.startsWith("startActivity") && it.parameterTypes.firstOrNull() == Intent::class.java
        }
        assertTrue(methods.isNotEmpty())
        for (method in methods) {
            val args = method.parameterTypes.map {
                when (it) { Intent::class.java -> launch; Int::class.javaPrimitiveType -> 0; else -> null }
            }.toTypedArray()
            val receiver = if (method.declaringClass == Activity::class.java) host else
                (context as Application).baseContext
            assertEquals(method.toString(), expected, invoke(method, receiver, true, *args))
        }
    }

    private fun assertHelpersBlocked(expected: Boolean, target: String = address) {
        val helper = Helper(context)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(target)
        assertEquals("startConnectActivity", expected, invoke(
            Helper::class.java.getDeclaredMethod("startConnectActivity", BluetoothDevice::class.java,
                Int::class.javaPrimitiveType), helper, true, device, 1))
        assertEquals("showFastConnectDialog", expected, invoke(
            Helper::class.java.getDeclaredMethod("showFastConnectDialog", Int::class.javaPrimitiveType,
                BluetoothDevice::class.java), helper, true, 1, device))
    }

    @Test fun restoredKnownTargetIsBlockedBeforeControlConnectionExists() {
        assertNull(DeviceSupport.identityLease(address))
        assertLaunchesBlocked(true)
        assertHelpersBlocked(true)
    }

    @Test fun helperCannotStartDisabledPopupWithoutControlLease() {
        assertNull(DeviceSupport.identityLease(address))
        assertHelpersBlocked(true)
    }

    @Test fun disconnectedTargetKeepsTheOffPreference() {
        val lease = SupportLeaseFixture.grant(address)
        val now = SystemClock.elapsedRealtime()
        assertTrue(registry.receive(address, lease.model, lease.session, false, false,
            lease.publisher, 2, now, now))
        assertNull(DeviceSupport.identityLease(address))
        assertLaunchesBlocked(true)
        assertHelpersBlocked(true)
    }

    @Test fun expiredLeaseCannotReenablePopup() {
        SupportLeaseFixture.grant(address)
        val now = SystemClock.elapsedRealtime()
        DeviceSupportRegistry::class.java.getDeclaredField("leaseAt").apply { isAccessible = true }
            .setLong(registry, now - DeviceSupportRegistry.LEASE_MS)
        assertNull(DeviceSupport.identityLease(address))
        assertLaunchesBlocked(true)
        assertHelpersBlocked(true)
    }

    @Test fun pauseAndClearingEnhancementDoNotOverrideTheFreePopupChoice() {
        SupportLeaseFixture.grant(address)
        SystemEnhancementGateFixture.setPaused(true)
        assertLaunchesBlocked(true)
        assertHelpersBlocked(true)
    }

    @Test fun alreadyQueuedActivityChecksOffAtArrivalAndResumeWithoutControlLease() {
        for (resume in listOf(false, true)) {
            val activity = Robolectric.buildActivity(MiuiFastConnectActivity::class.java, intent()).setup().get()
            val method = if (resume) Activity::class.java.getDeclaredMethod("onResume") else
                Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java)
            invoke(method, activity, false, *if (resume) emptyArray() else arrayOf(null))
            assertTrue("resume=$resume", activity.isFinishing)
        }
    }

    @Test fun unknownMissingAndAmbiguousTargetsKeepTheirNativeBehavior() {
        assertLaunchesBlocked(false, intent(other))
        assertLaunchesBlocked(false, intent(null))
        assertLaunchesBlocked(false, intent().putExtra("other_address", other))
        assertHelpersBlocked(false, other)
    }

    @Test fun invalidatedIdentityIsNoLongerManaged() {
        val lease = SupportLeaseFixture.grant(address)
        val now = SystemClock.elapsedRealtime()
        assertTrue(registry.receive(address, null, lease.session, false, true, lease.publisher, 2, now, now))
        assertFalse(DeviceSupport.isSupported(address))
        assertLaunchesBlocked(false)
        assertHelpersBlocked(false)
    }

    @Test fun turningPopupBackOnRestoresNativeDisconnectedFlow() {
        LidPopupPreferences.setEnabled(context, true)
        LidSettingFixture.drain()
        assertLaunchesBlocked(false)
        assertHelpersBlocked(false)
        assertNull("remembered identity grants no control session", DeviceSupport.identityLease(address))
    }
}
