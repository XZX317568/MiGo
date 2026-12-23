package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Process
import android.os.SystemClock
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

/** The report has passed admission; preference acquisition then allows a real revoke to race it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostEvidenceCommitReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "host-evidence-replay").apply { isDaemon = true } }

    class BlockingPreferencesContext(base: Context, private val target: String) : ContextWrapper(base) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val blocked = AtomicBoolean()
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name == target && blocked.compareAndSet(false, true)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "report was not released" }
            }
            return super.getSharedPreferences(name, mode)
        }
    }

    @Before fun reset() {
        me.hyperpods.bridge.SystemHostFixture.install(app, NativeHubAvailability.HOST, "com.android.settings", "com.miui.securitycenter")
        android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
    }

    @After fun finish() {
        writer.shutdownNow()
        assertTrue(writer.awaitTermination(5, TimeUnit.SECONDS))
    }

    private fun pauseAndResume() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        assertTrue(SystemEnhancementPreferences.setPaused(app, true))
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        assertTrue(SystemEnhancementPreferences.setPaused(app, false))
    }

    private fun reportAcross(context: BlockingPreferencesContext, write: () -> Boolean, change: () -> Unit): Boolean {
        val result = writer.submit(Callable(write))
        try {
            assertTrue("the actual production report must reach storage", context.entered.await(5, TimeUnit.SECONDS))
            change()
        } finally {
            context.release.countDown()
        }
        return result.get(5, TimeUnit.SECONDS)
    }

    @Test fun settingsAndWidgetReportsAdmittedBeforePauseCannotReappearAfterResume() {
        for (id in listOf(HostCapabilityEvidence.SETTINGS, HostCapabilityEvidence.WIDGET)) {
            val context = BlockingPreferencesContext(app, "hyperpods_host_capability_evidence")
            val observed = SystemClock.elapsedRealtime()
            val stored = reportAcross(context,
                { HostCapabilityEvidence.record(context, id, true, observed) }, ::pauseAndResume)
            assertFalse("$id report crossed both invalidations", stored)
            assertEquals("$id remains unconfirmed", 0, HostCapabilityEvidence.state(app, id))
            assertTrue("a new report is accepted", HostCapabilityEvidence.record(app, id, true, SystemClock.elapsedRealtime()))
            assertEquals(1, HostCapabilityEvidence.state(app, id))
        }
    }

    @Test fun nativeHubReportAdmittedBeforePauseCannotReappearAfterResume() {
        val context = BlockingPreferencesContext(app, "hyperpods_native_hub_evidence")
        val observed = SystemClock.elapsedRealtime()
        val stored = reportAcross(context,
            { NativeHubAvailability.record(context, true, observed) }, ::pauseAndResume)
        assertFalse(stored)
        assertEquals(0, NativeHubAvailability.state(app))
        assertTrue(NativeHubAvailability.record(app, true, SystemClock.elapsedRealtime()))
        assertEquals(1, NativeHubAvailability.state(app))
    }

    @Test fun accessInvalidationAlsoRejectsAnAlreadyAdmittedReport() {
        val context = BlockingPreferencesContext(app, "hyperpods_host_capability_evidence")
        val observed = SystemClock.elapsedRealtime()
        val stored = reportAcross(context,
            { HostCapabilityEvidence.record(context, HostCapabilityEvidence.SETTINGS, true, observed) },
            { HostCapabilityEvidence.invalidate(app) })
        assertFalse(stored)
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
    }

    @Test fun actualAccessClearAndReopenRejectAnAlreadyAdmittedReportWithoutAService() {
        val context = BlockingPreferencesContext(app, "hyperpods_host_capability_evidence")
        val observed = SystemClock.elapsedRealtime()
        val stored = reportAcross(context,
            { HostCapabilityEvidence.record(context, HostCapabilityEvidence.SETTINGS, true, observed) },
            {
                assertTrue(SystemEnhancementPreferences.setPaused(app, true))
                assertTrue(SystemEnhancementPreferences.setPaused(app, false))
            })
        assertFalse("the report started before the actual access changes", stored)
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertTrue(HostCapabilityEvidence.record(app, HostCapabilityEvidence.SETTINGS, true,
            SystemClock.elapsedRealtime()))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
    }

    @Test fun delayedStoreCannotRenewAnObservationThatExpiredWhileWaiting() {
        val context = BlockingPreferencesContext(app, "hyperpods_native_hub_evidence")
        val observed = SystemClock.elapsedRealtime()
        val stored = reportAcross(context,
            { NativeHubAvailability.record(context, true, observed) },
            { ShadowSystemClock.advanceBy(Duration.ofMillis(60_001)) })
        assertFalse(stored)
        assertEquals(0, NativeHubAvailability.state(app))
    }

    private fun settingsApi(context: Context): IAirPodsControl {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.android.settings"
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.android.settings"; uid = Process.myUid(); flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        ReflectionHelpers.setField(service, "mBase", context)
        return service.javaClass.getDeclaredField("binder").apply { isAccessible = true }
            .get(service) as IAirPodsControl
    }

    @Test fun timestampedServiceReportCannotRestoreOnlyItsLegacyGreenStatusAfterInvalidation() {
        val context = BlockingPreferencesContext(app, HostWiringHealth.PREFS_NAME)
        val api = settingsApi(context)
        val observed = SystemClock.elapsedRealtime()
        val stored = reportAcross(context,
            { api.reportHostWiring(true, HostCapabilityEvidence.settingsReport(observed, "fixture")) },
            ::pauseAndResume)
        assertFalse(stored)
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        assertTrue(api.reportHostWiring(true,
            HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "fresh fixture")))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
    }

    @Test fun oldServiceReportKeepsCompatibilityButCannotCrossAPause() {
        val context = BlockingPreferencesContext(app, HostWiringHealth.PREFS_NAME)
        val api = settingsApi(context)
        val stored = reportAcross(context, { api.reportHostWiring(true, "legacy fixture") }, ::pauseAndResume)
        assertFalse(stored)
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        assertFalse("untimestamped old clients cannot restore post-pause evidence",
            api.reportHostWiring(true, "late legacy fixture"))
    }

    @Test fun ordinaryLegacyReportStillWorksBeforeAnyPause() {
        val api = settingsApi(app)
        assertTrue(api.reportHostWiring(true, "legacy fixture"))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertEquals("legacy reports never grant new host evidence", 0,
            HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
    }

    private class InterruptedCleanup : RuntimeException()

    private class InterruptedCleanupContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name == "hyperpods_host_capability_evidence") throw InterruptedCleanup()
            return super.getSharedPreferences(name, mode)
        }
    }

    @Test fun committedPauseHistoryInvalidatesStoredEvidenceEvenIfCleanupIsInterrupted() {
        val api = settingsApi(app)
        val observed = SystemClock.elapsedRealtime()
        assertTrue(api.reportHostWiring(true, HostCapabilityEvidence.settingsReport(observed, "before pause")))
        assertTrue(HostCapabilityEvidence.record(app, HostCapabilityEvidence.WIDGET, true, observed))
        assertTrue(NativeHubAvailability.record(app, true, observed))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        val interrupted = InterruptedCleanupContext(app)
        // Stop immediately after each actual preference commit. The old evidence bytes survive,
        // just as they can after process termination before asynchronous cleanup reaches disk.
        for (paused in listOf(true, false)) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(10))
            assertTrue(runCatching { SystemEnhancementPreferences.setPaused(interrupted, paused) }
                .exceptionOrNull() is InterruptedCleanup)
            assertEquals(paused, SystemEnhancementPreferences.paused(app))
        }
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
        assertEquals(0, NativeHubAvailability.state(app))
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        assertEquals(app.getString(me.hyperpods.bridge.R.string.host_wiring_never),
            HostWiringStatus.presentation(app).text.toString())
        assertTrue(api.reportHostWiring(true,
            HostCapabilityEvidence.settingsReport(SystemClock.elapsedRealtime(), "after resume")))
        assertEquals(1, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
    }
}
