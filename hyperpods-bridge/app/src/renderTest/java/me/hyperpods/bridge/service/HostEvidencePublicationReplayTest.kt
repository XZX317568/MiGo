package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.ui.HostWiringStatus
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
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.time.Duration

/** Real service registration and report endpoints, with a passive backend and no timed refresh. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostEvidencePublicationReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        listOf("com.android.settings", "com.milink.service", "com.miui.securitycenter").forEach { name ->
            shadowOf(app.packageManager).installPackage(PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply {
                    packageName = name; uid = Process.myUid(); flags = ApplicationInfo.FLAG_SYSTEM
                }
            })
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun acceptedSettingsReportPublishesTheCompleteStoredResultToAnExistingClient() {
        Fixture().use { f ->
            assertTrue(f.api.reportHostWiring(true,
                HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "wired")))
            f.deliver()
            assertTrue("a successful report must publish without an unrelated state event", f.observations.isNotEmpty())
            assertEquals(1, f.observations.last().first.intValues["runtime_native_settings_state"])
            assertEquals("both records must be committed before the callback",
                HostWiringHealth.State.OK, f.observations.last().second)
            f.observations.clear()
            assertTrue(f.api.reportHostWiring(false,
                HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "hook unavailable")))
            f.deliver()
            assertTrue("a negative wiring result must also reach the visible client", f.observations.isNotEmpty())
            assertEquals(2, f.observations.last().first.intValues["runtime_native_settings_state"])
            assertEquals(HostWiringHealth.State.DEGRADED, f.observations.last().second)
        }
    }

    @Test fun acceptedHubAndWidgetReportsPublishThroughTheirActualEntryPoints() {
        Fixture().use { f ->
            assertTrue(f.api.reportHostWiring(true,
                NativeHubAvailability.report(SystemClock.elapsedRealtime(), "native card wired")))
            f.deliver()
            assertTrue("hub evidence needs its own publication", f.observations.isNotEmpty())
            assertEquals(1, f.observations.last().first.intValues["runtime_native_hub_state"])
            f.observations.clear()
            assertTrue(f.widget(true))
            f.deliver()
            assertTrue("the Provider report must reach existing service clients", f.observations.isNotEmpty())
            assertEquals(1, f.observations.last().first.intValues["runtime_official_widget_state"])
        }
    }

    @Test fun freshReportsAfterResumeSurviveThePendingAccessPublication() {
        Fixture().use { f ->
            assertTrue(SystemEnhancementPreferences.setPaused(app, true))
            f.deliver()
            f.observations.clear()
            assertTrue(SystemEnhancementPreferences.setPaused(app, false))
            // A resumed host may finish reporting while the App's main thread still has
            // the access-change publication queued. These are all new-generation reports.
            assertTrue(f.api.reportHostWiring(true,
                HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "resumed Settings")))
            assertTrue(f.api.reportHostWiring(true,
                NativeHubAvailability.report(SystemClock.elapsedRealtime(), "resumed hub")))
            assertTrue(f.widget(true))
            assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
            f.deliver()
            assertTrue(f.observations.isNotEmpty())
            val snapshot = f.observations.last().first
            assertEquals("pending access refresh must preserve the new Settings report",
                1, snapshot.intValues["runtime_native_settings_state"])
            assertEquals(1, snapshot.intValues["runtime_native_hub_state"])
            assertEquals(1, snapshot.intValues["runtime_official_widget_state"])
            assertEquals(HostWiringHealth.State.OK, f.observations.last().second)
        }
    }

    @Test fun legacyHostReportStillPublishesItsLegacyHealthWithoutGrantingNewEvidence() {
        Fixture().use { f ->
            assertTrue(f.api.reportHostWiring(true, "legacy wired"))
            f.deliver()
            assertTrue("old report callers still notify current clients", f.observations.isNotEmpty())
            assertEquals(HostWiringHealth.State.OK, f.observations.last().second)
            assertEquals(0, f.observations.last().first.intValues["runtime_native_settings_state"])
        }
    }

    @Test fun rejectedOrPartiallyFailedReportDoesNotPublishAsACompletedObservation() {
        val disk = FailedLegacyDisk(app)
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == HostWiringHealth.PREFS_NAME) disk.prefs else super.getSharedPreferences(name, mode)
        }
        Fixture(context).use { f ->
            assertFalse(f.api.reportHostWiring(true,
                HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime() + 10_000, "future")))
            f.deliver()
            assertTrue(f.observations.isEmpty())
            disk.failWrites()
            assertFalse(f.api.reportHostWiring(true,
                HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "legacy write fails")))
            f.deliver()
            assertTrue("the first preference write alone cannot publish the combined report",
                f.observations.isEmpty())
            disk.recoverWrites()
            assertTrue(f.api.reportHostWiring(true,
                HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "retry stored")))
            f.deliver()
            assertTrue("successful retry must publish the completed report", f.observations.isNotEmpty())
            assertEquals(HostWiringHealth.State.OK, f.observations.last().second)
        }
    }

    private inner class Fixture(context: Context = app) : AutoCloseable {
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "uiSnapshot" -> ControlUiSnapshot(0, SystemClock.elapsedRealtime(), "", false, 2,
                    textValues = mapOf(ControlUiSnapshot.STATUS to "disconnected"))
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> -1
                    java.lang.Long.TYPE -> 0L
                    java.lang.Void.TYPE -> null
                    String::class.java -> ""
                    else -> null
                }
            }
        } as AirPodsBackend
        private val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        private val controller = Robolectric.buildService(AirPodsControlService::class.java)
        private val service = controller.get()
        val api: IAirPodsControl = ReflectionHelpers.getField(service, "binder")
        val observations = mutableListOf<Pair<ControlUiSnapshot, HostWiringHealth.State>>()
        private val provider = HostEvidenceProvider()
        private val callback = object : IAirPodsCallback.Stub() {
            override fun onStateChanged(connected: Boolean, noiseMode: Int, batteryLeft: Int,
                batteryRight: Int, batteryCase: Int, earDetectionEnabled: Boolean,
                conversationalAwarenessEnabled: Boolean, deviceName: String?, statusMessage: String?) {
                observations += requireNotNull(ControlUiSnapshotCodec.decode(api.uiSnapshot)) to
                    HostWiringStatus.state(service)
            }
            override fun onLinkState(state: Int) = Unit
        }

        init {
            ReflectionHelpers.setField(service, "mBase", context)
            gate.acquire().close()
            ReflectionHelpers.setField(service, "backendHolder", gate)
            controller.create()
            provider.attachInfo(context, ProviderInfo().apply { authority = "me.hyperpods.bridge.host-evidence" })
            api.registerCallback(callback)
            deliver()
            observations.clear()
        }

        fun widget(wired: Boolean): Boolean = provider.call("report_widget", null, Bundle().apply {
            putBoolean("wired", wired)
            putLong("observed", SystemClock.elapsedRealtime())
            putString(HostEvidenceReport.MODULE_VERSION, HostEvidenceReport.MODULE_IDENTITY)
        })?.getBoolean("stored") == true

        // Do not advance to the one-second service tick or drive any UI refresh manually.
        fun deliver() { shadowOf(Looper.getMainLooper()).idle(); service.awaitStateReader() }
        override fun close() {
            api.unregisterCallback(callback)
            controller.destroy()
        }
    }

    private class FailedLegacyDisk(context: Context) {
        private val folder = Files.createTempDirectory(context.cacheDir.toPath(), "host-report-disk-").toFile()
        private val file = File(folder, "legacy.xml")
        val prefs = Class.forName("android.app.SharedPreferencesImpl")
            .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(file, Context.MODE_PRIVATE) as SharedPreferences
        private val badParent = File(folder, "not-a-directory").apply { writeText("block backup") }
        private val backupField = prefs.javaClass.getDeclaredField("mBackupFile").apply { isAccessible = true }
        private val originalBackup = backupField.get(prefs)
        init { check(prefs.edit().putString("unrelated", "keep").commit()) }
        fun failWrites() { backupField.set(prefs, File(badParent, "blocked.xml.bak")) }
        fun recoverWrites() { backupField.set(prefs, originalBackup) }
    }
}
