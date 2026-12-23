package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.os.TransactionTooLargeException
import android.provider.Settings
import java.time.Duration
import me.hyperpods.bridge.SystemHostIdentity
import me.hyperpods.bridge.ui.DiagnosticAction
import me.hyperpods.bridge.ui.DiagnosticKind
import me.hyperpods.bridge.ui.DiagnosticLevel
import me.hyperpods.bridge.ui.DiagnosticReader
import me.hyperpods.bridge.ui.HostWiringStatus
import me.hyperpods.bridge.ui.StatusTone
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowSystemClock

/** Only package-version RPCs fail; genuine system ApplicationInfo remains queryable. */
@Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
class VersionFailurePackageManager : ShadowApplicationPackageManager() {
    // Robolectric normally implements this by calling getPackageInfo. Android uses a separate
    // IPackageManager method/cache; retain the installed identity during a version-only failure.
    @Implementation
    override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo =
        super.getPackageInfo(packageName, flags).applicationInfo
            ?: throw PackageManager.NameNotFoundException(packageName)

    @Implementation
    override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
        if (packageName in unavailable) {
            failures++
            throw RuntimeException(TransactionTooLargeException("getPackageInfo reply unavailable"))
        }
        return super.getPackageInfo(packageName, flags)
    }

    companion object {
        val unavailable = mutableSetOf<String>()
        var failures = 0
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [VersionFailurePackageManager::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HostVersionFailureReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val settings = "com.android.settings"
    private val widget = "com.miui.securitycenter"
    private val hosts get() = listOf(settings, widget, NativeHubAvailability.HOST)

    @Before fun reset() {
        VersionFailurePackageManager.unavailable.clear()
        VersionFailurePackageManager.failures = 0
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 1)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, null)
        hosts.forEachIndexed { index, host -> install(host, index + 12000) }
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
    }

    @After fun finish() {
        VersionFailurePackageManager.unavailable.clear()
    }

    @Test fun failedSettingsVersionCannotConfirmWiring() = failedCapture(settings, true)
    @Test fun failedSettingsVersionCannotClaimIncompatibility() = failedCapture(settings, false)
    @Test fun failedWidgetVersionCannotConfirmWiring() = failedCapture(widget, true)
    @Test fun failedWidgetVersionCannotClaimIncompatibility() = failedCapture(widget, false)
    @Test fun failedHubVersionCannotConfirmWiring() = failedCapture(NativeHubAvailability.HOST, true)
    @Test fun failedHubVersionCannotClaimIncompatibility() = failedCapture(NativeHubAvailability.HOST, false)

    private fun failedCapture(host: String, wired: Boolean) {
        VersionFailurePackageManager.unavailable.add(host)
        assertTrue("system identity lookup still succeeds", SystemHostIdentity.uid(app, host) >= 0)
        report(host, wired)
        assertEquals("report capture encountered the real failure sentinel", -1L, storedVersion(host))
        assertTrue(VersionFailurePackageManager.failures > 0)
        assertUnknown(host)
        assertFalse(SystemEnhancementPreferences.paused(app))
        VersionFailurePackageManager.unavailable.clear()
        assertUnknown(host)
        report(host, wired)
        assertEquals(if (wired) 1 else 2, state(host))
        if (host == settings) assertEquals(
            if (wired) HostWiringHealth.State.OK else HostWiringHealth.State.DEGRADED,
            HostWiringStatus.state(app))
    }

    @Test fun aRealZeroVersionRemainsValidForEveryHost() {
        for (host in hosts) {
            report(host, true)
            assertEquals(0L, storedVersion(host))
            assertEquals(1, state(host))
        }
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
    }

    @Test fun aFailedCurrentQueryDoesNotDestroyKnownEvidenceAndRecoversOnRead() {
        for (host in hosts) report(host, true)
        VersionFailurePackageManager.unavailable.addAll(hosts)
        for (host in hosts) {
            assertTrue(SystemHostIdentity.uid(app, host) >= 0)
            assertUnknown(host)
            assertEquals(0L, storedVersion(host))
        }
        VersionFailurePackageManager.unavailable.clear()
        for (host in hosts) assertEquals(1, state(host))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
    }

    private fun assertUnknown(host: String) {
        assertEquals("a missing version is neither observed wiring nor incompatibility", 0, state(host))
        if (host == settings) {
            assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
            assertEquals(StatusTone.NEUTRAL, HostWiringStatus.presentation(app).tone)
            val item = DiagnosticReader.read(app).single { it.kind == DiagnosticKind.HOST }
            assertEquals(DiagnosticLevel.UNKNOWN, item.level)
            assertEquals(DiagnosticAction.SYSTEM_SETTINGS, item.action)
        }
    }

    private fun report(host: String, wired: Boolean) {
        assertTrue(when (host) {
            settings -> HostCapabilityEvidence.recordSettings(app, wired, SystemClock.elapsedRealtime(), "observed")
            widget -> HostCapabilityEvidence.record(app, HostCapabilityEvidence.WIDGET, wired, SystemClock.elapsedRealtime())
            else -> NativeHubAvailability.record(app, wired, SystemClock.elapsedRealtime())
        })
    }

    private fun state(host: String): Int = when (host) {
        settings -> HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS)
        widget -> HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET)
        else -> NativeHubAvailability.state(app)
    }

    private fun storedVersion(host: String): Long = if (host == NativeHubAvailability.HOST)
        app.getSharedPreferences("hyperpods_native_hub_evidence", 0).getLong("host_version", -2)
    else app.getSharedPreferences("hyperpods_host_capability_evidence", 0).getLong(
        "${if (host == settings) HostCapabilityEvidence.SETTINGS else HostCapabilityEvidence.WIDGET}_host", -2)

    @Suppress("DEPRECATION")
    private fun install(host: String, hostUid: Int) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = host
            versionCode = 0
            applicationInfo = ApplicationInfo().apply {
                packageName = host
                uid = hostUid
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
    }
}
