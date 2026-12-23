package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import java.time.Duration
import java.io.File
import java.util.TimeZone
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.HostWiringStatus
import me.hyperpods.bridge.ui.StatusTone
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real persistence and all its readers across clock corrections, sleep and boot identity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostEvidenceTimeReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val day = 86_400_000L
    private lateinit var originalZone: TimeZone

    @Before fun reset() {
        me.hyperpods.bridge.SystemHostFixture.install(app, NativeHubAvailability.HOST, "com.android.settings", "com.miui.securitycenter")
        originalZone = TimeZone.getDefault()
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 21)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, null)
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
    }

    @After fun finish() { TimeZone.setDefault(originalZone) }

    private fun recordAll() {
        val observed = SystemClock.elapsedRealtime()
        assertTrue(HostCapabilityEvidence.recordSettings(app, true, observed, "actual report"))
        assertTrue(HostCapabilityEvidence.record(app, HostCapabilityEvidence.WIDGET, true, observed))
        assertTrue(NativeHubAvailability.record(app, true, observed))
    }

    private fun assertReady(context: Context = app) {
        assertEquals(1, HostCapabilityEvidence.state(context, HostCapabilityEvidence.SETTINGS))
        assertEquals(1, HostCapabilityEvidence.state(context, HostCapabilityEvidence.WIDGET))
        assertEquals(1, NativeHubAvailability.state(context))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(context))
        assertEquals(StatusTone.OK, HostWiringStatus.presentation(context).tone)
    }

    private fun assertUnconfirmed() {
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
        assertEquals(0, NativeHubAvailability.state(app))
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        assertEquals(StatusTone.NEUTRAL, HostWiringStatus.presentation(app).tone)
    }

    /**
     * The JVM clock is not the phone's wall clock. Moving only historical wall fields is the
     * equivalent reader input after a wall correction; actual elapsed stamps stay untouched.
     */
    private fun wallObservationAt(at: Long) {
        app.getSharedPreferences("hyperpods_host_capability_evidence", 0).edit()
            .putLong("${HostCapabilityEvidence.SETTINGS}_at", at)
            .putLong("${HostCapabilityEvidence.WIDGET}_at", at).commit()
        app.getSharedPreferences("hyperpods_native_hub_evidence", 0).edit().putLong("at", at).commit()
        app.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0).edit()
            .putLong(HostWiringHealth.KEY_AT, at).commit()
    }

    @Test fun bootChangeInvalidatesAllReadinessButKeepsSupportAndRecovery() {
        recordAll()
        assertReady()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 22)
        assertUnconfirmed()
        assertFalse(SystemEnhancementPreferences.paused(app))
        recordAll()
        assertReady()
    }

    @Test fun freshReportsSurviveWallCorrectionsInEitherDirectionAndTimeZoneChange() {
        recordAll()
        for (offset in listOf(-3 * day, 3 * day)) {
            wallObservationAt(System.currentTimeMillis() + offset)
            TimeZone.setDefault(TimeZone.getTimeZone(if (offset < 0) "Pacific/Honolulu" else "Asia/Shanghai"))
            assertReady()
        }
    }

    @Test fun actualElapsedDayExpiresEvenWhenWallClockReturnsToTheObservationDate() {
        recordAll()
        val uptime = SystemClock.uptimeMillis()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(day + 1))
        assertEquals("deep sleep must exercise elapsed time without advancing Handler uptime",
            uptime, SystemClock.uptimeMillis())
        wallObservationAt(System.currentTimeMillis())
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.SETTINGS))
        assertEquals(0, HostCapabilityEvidence.state(app, HostCapabilityEvidence.WIDGET))
        assertEquals(0, NativeHubAvailability.state(app))
        assertEquals(HostWiringHealth.State.STALE, HostWiringStatus.state(app))
        assertEquals(StatusTone.NEUTRAL, HostWiringStatus.presentation(app).tone)
        recordAll()
        assertReady()
    }

    @Test fun relativeDiagnosticAgeIsTheElapsedAgeAfterWallCorrectionAndSleep() {
        recordAll()
        wallObservationAt(System.currentTimeMillis() + 3 * day)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(5))
        val now = System.currentTimeMillis()
        val relative = DateUtils.getRelativeTimeSpanString(now - 300_000, now, DateUtils.MINUTE_IN_MILLIS)
        assertEquals(app.getString(R.string.host_wiring_ok_fmt, relative),
            HostWiringStatus.presentation(app).text.toString())
        assertReady()
    }

    @Test fun oldDiskRecordsWithoutBootAndElapsedStampNeedOneFreshReport() {
        recordAll()
        for (name in listOf("hyperpods_host_capability_evidence", "hyperpods_native_hub_evidence",
            HostWiringHealth.PREFS_NAME)) {
            val prefs = app.getSharedPreferences(name, 0)
            val editor = prefs.edit()
            prefs.all.keys.filter { it.endsWith("observation_elapsed") || it.endsWith("observation_boot") }
                .forEach(editor::remove)
            assertTrue(editor.commit())
        }
        assertUnconfirmed()
        recordAll()
        assertReady()
    }

    @Test fun reopenedPreferencesInTheSameBootReadTheDurableEvidence() {
        recordAll()
        val constructor = Class.forName("android.app.SharedPreferencesImpl")
            .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val reloaded = mutableMapOf<String, SharedPreferences>()
        val reopened = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                reloaded.getOrPut(name) {
                    constructor.newInstance(File(File(app.applicationInfo.dataDir, "shared_prefs"), "$name.xml"),
                        Context.MODE_PRIVATE) as SharedPreferences
                }
        }
        assertReady(reopened)
        assertNotSame(app.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0),
            reopened.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0))
    }

    @Test fun unavailableBootIdentityDoesNotTurnPersistedBytesIntoCurrentEvidence() {
        Settings.Global.putString(app.contentResolver, Settings.Global.BOOT_COUNT, null)
        recordAll()
        assertUnconfirmed()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 22)
        assertUnconfirmed()
        recordAll()
        assertReady()
    }

    @Test fun pauseStateIsIndependentOfClockAndBoot() {
        assertTrue(SystemEnhancementPreferences.setPaused(app, true))
        val generation = SystemEnhancementPreferences.generation(app)
        assertTrue(SystemEnhancementPreferences.changedAt(app) > 0)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 22)
        ShadowSystemClock.simulateDeepSleep(Duration.ofDays(3))
        assertEquals(0L, SystemEnhancementPreferences.changedAt(app))
        assertEquals(generation, SystemEnhancementPreferences.generation(app))
        assertTrue(SystemEnhancementPreferences.paused(app))
        assertTrue(SystemEnhancementPreferences.setPaused(app, false))
        assertEquals(generation + 1, SystemEnhancementPreferences.generation(app))
        recordAll()
        assertReady()
    }
}
