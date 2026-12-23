package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import java.time.Duration
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ui.HostWiringStatus
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowSystemClock

/** Exercises the real Provider and the actual authenticated report method, not copied parsing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostEvidenceInputReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val settingsUid = 1000
    private val hubUid = 12120
    private val widgetUid = 12130

    @Before fun reset() {
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        install("com.android.settings", settingsUid)
        install(NativeHubAvailability.HOST, hubUid)
        install("com.miui.securitycenter", widgetUid)
    }

    @After fun finish() { ShadowBinder.reset() }

    private fun install(name: String, hostUid: Int) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            versionCode = 1
            applicationInfo = ApplicationInfo().apply {
                packageName = name; uid = hostUid; flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
    }

    private fun provider() = HostEvidenceProvider().apply {
        attachInfo(app, ProviderInfo().apply {
            authority = "${BuildConfig.APPLICATION_ID}.host-evidence"
        })
    }

    private fun report(wired: Boolean = true) = Bundle().apply {
        putBoolean("wired", wired)
        putLong("observed", SystemClock.elapsedRealtime())
        putString("module_version", HostEvidenceReport.MODULE_IDENTITY)
    }

    private fun api(): IAirPodsControl {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        return service.javaClass.getDeclaredField("binder").apply { isAccessible = true }
            .get(service) as IAirPodsControl
    }

    @Test fun validWidgetHostCanReportBothOutcomesWithoutChangingOtherSurfaces() {
        ShadowBinder.setCallingUid(widgetUid)
        val endpoint = provider()
        assertEquals(true, endpoint.call("report_widget", null, report())?.getBoolean("stored"))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
        assertEquals(true, endpoint.call("report_widget", null, report(false))?.getBoolean("stored"))
        assertEquals(2, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(0, NativeHubAvailability.state(app))
    }

    @Test fun malformedWidgetTypesCannotOverwriteAnActualObservation() {
        ShadowBinder.setCallingUid(widgetUid)
        val endpoint = provider()
        assertEquals(true, endpoint.call("report_widget", null, report())?.getBoolean("stored"))
        val malformed = listOf(
            report().apply { putString("wired", "false") },
            report().apply { putInt("wired", 0) },
            report().apply { putString("wired", null) },
            report().apply { remove("wired") },
            report().apply { putString("observed", SystemClock.elapsedRealtime().toString()) },
            report().apply { putInt("observed", SystemClock.elapsedRealtime().toInt()) },
            report().apply { remove("observed") }
        )
        for ((index, input) in malformed.withIndex()) {
            val stored = endpoint.call("report_widget", null, input)?.getBoolean("stored")
            assertEquals("malformed input $index changed valid evidence",
                1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
            assertTrue("malformed input $index must not be stored", stored != true)
        }
    }

    @Test fun oldOrUnknownWidgetModuleCannotBeRelabelledAsTheCurrentModule() {
        ShadowBinder.setCallingUid(widgetUid)
        val endpoint = provider()
        for (input in listOf(
            report().apply { remove("module_version") },
            report().apply { putString("module_version", BuildConfig.VERSION_NAME) },
            report().apply { putString("module_version",
                "${BuildConfig.VERSION_NAME}#${BuildConfig.VERSION_CODE - 1}") },
            report().apply { putString("module_version", "${BuildConfig.VERSION_NAME}-old") },
            report().apply { putBoolean("module_version", true) }
        )) {
            assertTrue("old/unknown host must not be stored as current",
                endpoint.call("report_widget", null, input)?.getBoolean("stored") != true)
            assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
        }
        assertEquals(true, endpoint.call("report_widget", null, report())?.getBoolean("stored"))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
    }

    @Test fun anotherCallerCannotSubmitEvenACompleteWidgetReport() {
        ShadowBinder.setCallingUid(hubUid)
        val result = runCatching { provider().call("report_widget", null, report()) }
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
    }

    @Test fun currentSettingsEvidenceRequiresTheActualLoadedModuleVersion() {
        ShadowBinder.setCallingUid(settingsUid)
        assertTrue(ControlCallerPolicy.isTrusted(settingsUid, Process.myUid(), setOf(hubUid)))
        val endpoint = api()
        val now = SystemClock.elapsedRealtime()
        // These bytes are exactly what the previous injected host emits after App-only upgrade.
        assertFalse(endpoint.reportHostWiring(true, "native_settings:$now:fragment wired"))
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertFalse(endpoint.reportHostWiring(true,
            "native_settings:$now@${BuildConfig.VERSION_NAME}-old:fragment wired"))
        assertFalse(endpoint.reportHostWiring(true,
            "native_settings:$now@${BuildConfig.VERSION_NAME}:fragment wired"))
        assertFalse(endpoint.reportHostWiring(true,
            "native_settings:$now@${BuildConfig.VERSION_NAME}#${BuildConfig.VERSION_CODE - 1}:fragment wired"))
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertTrue(endpoint.reportHostWiring(true, HostCapabilityEvidence.settingsReport(now, "fragment wired")))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertFalse(endpoint.reportHostWiring(false, HostCapabilityEvidence.settingsReport(now, "gated")))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
    }

    @Test fun currentHubEvidenceRequiresTheActualLoadedModuleVersion() {
        ShadowBinder.setCallingUid(hubUid)
        assertTrue(ControlCallerPolicy.isTrusted(hubUid, Process.myUid(), setOf(hubUid)))
        val endpoint = api()
        val now = SystemClock.elapsedRealtime()
        assertFalse(endpoint.reportHostWiring(true, "native_hub:$now:card"))
        assertEquals(0, NativeHubAvailability.state(app))
        assertFalse(endpoint.reportHostWiring(true, "native_hub:$now@${BuildConfig.VERSION_NAME}-old:card"))
        assertFalse(endpoint.reportHostWiring(true, "native_hub:$now@${BuildConfig.VERSION_NAME}:card"))
        assertFalse(endpoint.reportHostWiring(true,
            "native_hub:$now@${BuildConfig.VERSION_NAME}#${BuildConfig.VERSION_CODE - 1}:card"))
        assertEquals(0, NativeHubAvailability.state(app))
        assertTrue(endpoint.reportHostWiring(true, NativeHubAvailability.report(now, "card")))
        assertEquals(1, NativeHubAvailability.state(app))
        ShadowBinder.setCallingUid(settingsUid)
        assertFalse(endpoint.reportHostWiring(false, NativeHubAvailability.report(now, "card")))
        assertEquals(1, NativeHubAvailability.state(app))
    }

    @Test fun legacySettingsHealthKeepsItsCallerBoundaryAndOldSettingsCompatibility() {
        val endpoint = api()
        ShadowBinder.setCallingUid(hubUid)
        assertTrue(ControlCallerPolicy.isTrusted(hubUid, Process.myUid(), setOf(hubUid)))
        assertFalse("a trusted hub is not Settings evidence",
            endpoint.reportHostWiring(true, "fragment wired"))
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        ShadowBinder.setCallingUid(settingsUid)
        assertTrue(endpoint.reportHostWiring(true, "fragment wired"))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertEquals("legacy health must not grant current host evidence",
            0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
    }
}
