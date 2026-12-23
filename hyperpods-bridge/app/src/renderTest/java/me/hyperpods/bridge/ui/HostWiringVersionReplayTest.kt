package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.SystemClock
import android.provider.Settings
import java.time.Duration
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.HostCapabilityEvidence
import me.hyperpods.bridge.service.HostWiringHealth
import me.hyperpods.bridge.service.SystemEnhancementPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real report storage, package versions and diagnostic consumers after an in-place upgrade. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostWiringVersionReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        HpControlBus.attach(null)
        DailyReadiness.invalidate()
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 1)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, null)
        installSettings(1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
    }

    @After fun finish() {
        HpControlBus.attach(null)
        DailyReadiness.invalidate()
    }

    @Test fun hostPackageUpdateInvalidatesBothConsumersUntilANewReport() {
        reportCurrent()
        assertCurrent()
        // The host remains a genuine system package with the same UID and ROM fingerprint.
        installSettings(2)
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertDiagnosticUnconfirmed()
        assertFalse(SystemEnhancementPreferences.paused(app))
        reportCurrent()
        assertCurrent()
    }

    @Test fun sameNameModuleUpgradeInvalidatesBothConsumersUntilANewReport() {
        reportCurrent()
        assertCurrent()
        val oldModule = "${BuildConfig.VERSION_NAME}#${BuildConfig.VERSION_CODE - 1}"
        assertTrue(app.getSharedPreferences("hyperpods_host_capability_evidence", 0).edit()
            .putString("${HostCapabilityEvidence.SETTINGS}_module", oldModule).commit())
        // Persisted key literals model the record from the previous installed module.
        assertTrue(app.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0).edit()
            .putString("module", oldModule).putLong("host_version", 1L).commit())
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertDiagnosticUnconfirmed(R.string.host_wiring_module_outdated)
        reportCurrent()
        assertCurrent()
    }

    @Test fun unversionedStoredLegacyHealthIsUnknownButNewLegacyReportsRemainCompatible() {
        assertTrue(HostCapabilityEvidence.recordLegacy(app, true, "legacy report"))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        val prefs = app.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0)
        assertTrue(prefs.edit().remove("module").remove("host_version").commit())
        assertDiagnosticUnconfirmed()
        assertTrue("the original legacy report method remains usable before a pause",
            HostCapabilityEvidence.recordLegacy(app, true, "fresh legacy report"))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertEquals("legacy health never invents current runtime-capability evidence", 0,
            HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
    }

    private fun reportCurrent() {
        assertTrue(HostCapabilityEvidence.recordSettings(app, true, SystemClock.elapsedRealtime(), "current"))
    }

    private fun assertCurrent() {
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertEquals(StatusTone.OK, HostWiringStatus.presentation(app).tone)
        assertEquals(DiagnosticLevel.OK, DiagnosticReader.read(app).single { it.kind == DiagnosticKind.HOST }.level)
        DailyReadiness.invalidate()
        assertEquals(false, DailyReadiness.facts(app).hostWiringDegraded)
    }

    private fun assertDiagnosticUnconfirmed(expectedTextRes: Int = R.string.host_wiring_never) {
        assertEquals("old diagnostic health must not stay green when its version is no longer current",
            HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        val presentation = HostWiringStatus.presentation(app)
        assertEquals(StatusTone.NEUTRAL, presentation.tone)
        assertEquals(app.getString(expectedTextRes), presentation.text.toString())
        val item = DiagnosticReader.read(app).single { it.kind == DiagnosticKind.HOST }
        assertEquals(app.getString(expectedTextRes), item.extra)
        assertEquals(DiagnosticLevel.UNKNOWN, item.level)
        assertEquals(DiagnosticAction.SYSTEM_SETTINGS, item.action)
        DailyReadiness.invalidate()
        assertNull(DailyReadiness.facts(app).hostWiringDegraded)
    }

    private fun installSettings(version: Int) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.android.settings"
            versionCode = version
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.android.settings"
                uid = 1000
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
    }
}
