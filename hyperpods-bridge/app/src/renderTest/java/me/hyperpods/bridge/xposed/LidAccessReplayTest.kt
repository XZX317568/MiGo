package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.Context
import android.content.pm.ProviderInfo
import android.os.Handler
import android.os.Looper
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.LidEventState
import me.hyperpods.bridge.service.LidIslandPreferences
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.service.VendorPrefProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LidAccessReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val address = "00:11:22:33:44:55"
    private lateinit var support: DeviceSupportRegistry.Lease
    private fun field(name: String) = AirPodsLidTrigger::class.java.getDeclaredField(name)
        .apply { isAccessible = true }

    @Before fun setup() {
        LidSettingFixture.reset()
        SystemEnhancementGateFixture.enable(context)
        SupportLeaseFixture.resetHost()
        support = SupportLeaseFixture.grant(address)
        val provider = VendorPrefProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        LidPopupPreferences.setEnabled(context, true)
        LidIslandPreferences.setEnabled(context, true)
        LidSettingFixture.warm(context)
    }

    @After fun cleanup() {
        field("cancelCustom").set(AirPodsLidTrigger, null)
        field("openingLease").set(AirPodsLidTrigger, null)
        SystemEnhancementGateFixture.setPaused(false)
    }

    @Test fun identityAndCustomPreferenceSurvivePausedEnhancement() {
        SystemEnhancementGateFixture.setPaused(true)
        assertEquals(support, DeviceSupport.identityLease(address))
        assertTrue(DeviceSupport.isCurrentIdentity(support))
        assertNull(DeviceSupport.enhancedLease(address))
        assertTrue(LidPopupSetting.enabled(context))
        assertFalse(LidPopupSetting.islandEnabled(context))
        SystemEnhancementGateFixture.setPaused(false)
        assertTrue(LidPopupSetting.islandEnabled(context))
    }

    @Test fun revocationKeepsTheFreePopupButCannotQueueNativeFallback() {
        SystemEnhancementGateFixture.setPaused(true)
        var customCancelled = false
        field("openingLease").set(AirPodsLidTrigger, support)
        field("cancelCustom").set(AirPodsLidTrigger, { customCancelled = true })
        val owner = Any()
        AirPodsLidTrigger.onSupportChanged(owner)
        assertFalse(customCancelled)
        assertSame(support, field("openingLease").get(AirPodsLidTrigger))
        var submitted = 0
        val handler = object : Handler(Looper.getMainLooper()) {
            override fun sendMessageAtTime(message: android.os.Message, uptimeMillis: Long): Boolean {
                submitted++
                return true
            }
        }
        AirPodsLidTrigger::class.java.getDeclaredMethod("presentNative", Any::class.java,
            LidEventState.Event::class.java, Handler::class.java).apply { isAccessible = true }
            .invoke(AirPodsLidTrigger, owner, LidEventState.Event(owner, address, 1, address, true), handler)
        assertEquals("locked fallback cannot enqueue native presentation", 0, submitted)
        SystemEnhancementGateFixture.setPaused(true)
        AirPodsLidTrigger.onSupportChanged(owner)
        assertFalse(customCancelled)
        assertSame(support, field("openingLease").get(AirPodsLidTrigger))
    }
}
