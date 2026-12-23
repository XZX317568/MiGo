package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.SystemClock
import java.time.Duration
import me.hyperpods.bridge.BuildConfig
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Persisted host evidence must expire on every module upgrade, including same-name releases. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HostEvidenceModuleIdentityReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val olderModules get() = listOf(BuildConfig.VERSION_NAME,
        "${BuildConfig.VERSION_NAME}#${BuildConfig.VERSION_CODE - 1}")

    @Before fun reset() {
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        for (host in listOf("com.android.settings", "com.miui.securitycenter", NativeHubAvailability.HOST)) {
            shadowOf(app.packageManager).installPackage(PackageInfo().apply {
                packageName = host
                versionCode = 1
                applicationInfo = ApplicationInfo().apply { packageName = host; uid = 1000; flags = ApplicationInfo.FLAG_SYSTEM }
            })
        }
    }

    @Test fun settingsCacheFromSameNameOlderModuleNeedsANewObservation() =
        checkCapabilityCache(HostCapabilityEvidence.SETTINGS)

    @Test fun widgetCacheFromSameNameOlderModuleNeedsANewObservation() =
        checkCapabilityCache(HostCapabilityEvidence.WIDGET)

    private fun checkCapabilityCache(id: String) {
        val prefs = app.getSharedPreferences("hyperpods_host_capability_evidence", 0)
        for (old in olderModules) {
            assertTrue(HostCapabilityEvidence.record(app, id, true, SystemClock.elapsedRealtime()))
            assertEquals(1, HostCapabilityEvidence.state(app, id))
            assertTrue(prefs.edit().putString("${id}_module", old).commit())
            assertEquals("module=$old must not inherit current compatibility", 0,
                HostCapabilityEvidence.state(app, id))
        }
        assertTrue(HostCapabilityEvidence.record(app, id, true, SystemClock.elapsedRealtime()))
        assertEquals(1, HostCapabilityEvidence.state(app, id))
    }

    @Test fun hubCacheFromSameNameOlderModuleNeedsANewObservation() {
        val prefs = app.getSharedPreferences("hyperpods_native_hub_evidence", 0)
        for (old in olderModules) {
            assertTrue(NativeHubAvailability.record(app, true, SystemClock.elapsedRealtime()))
            assertEquals(1, NativeHubAvailability.state(app))
            assertTrue(prefs.edit().putString("module", old).commit())
            assertEquals("module=$old must not inherit current compatibility", 0,
                NativeHubAvailability.state(app))
        }
        assertTrue(NativeHubAvailability.record(app, true, SystemClock.elapsedRealtime()))
        assertEquals(1, NativeHubAvailability.state(app))
    }
}
