package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Context
import android.provider.Settings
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real local pause/resume writes must govern host wiring health without depending on a running service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostWiringAccessReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        me.hyperpods.bridge.SystemHostFixture.install(app, "com.android.settings")
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 1)
        HpControlBus.attach(null)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        HostCapabilityEvidence.invalidate(app)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, null)
        DailyReadiness.invalidate()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
    }

    @After fun finish() {
        HpControlBus.attach(null)
        DailyReadiness.invalidate()
    }

    private fun recordHealth(wired: Boolean = true, detail: String = "fixture") {
        assertTrue(HostCapabilityEvidence.recordLegacy(app, wired, detail))
    }

    @Test fun defaultFreeAccessDoesNotInventHostReadiness() {
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        assertEquals(StatusTone.NEUTRAL, HostWiringStatus.presentation(app).tone)
        val item = DiagnosticReader.read(app).single { it.kind == DiagnosticKind.HOST }
        assertEquals(DiagnosticLevel.UNKNOWN, item.level)
        assertEquals(DiagnosticAction.SYSTEM_SETTINGS, item.action)
    }

    @Test fun pauseOverridesHealthAndResumeRequiresFreshObservation() {
        recordHealth()
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertTrue(SystemEnhancementPreferences.setPaused(app, true))
        assertEquals(HostWiringHealth.State.PAUSED, HostWiringStatus.state(app))
        assertEquals(StatusTone.NEUTRAL, HostWiringStatus.presentation(app).tone)
        assertTrue(SystemEnhancementPreferences.setPaused(app, false))
        assertEquals(HostWiringHealth.State.NEVER, HostWiringStatus.state(app))
        assertTrue(HostCapabilityEvidence.recordSettings(app, true, android.os.SystemClock.elapsedRealtime(), "resumed"))
        assertEquals(HostWiringHealth.State.OK, HostWiringStatus.state(app))
        assertEquals(StatusTone.OK, HostWiringStatus.presentation(app).tone)
    }

    @Test fun activeAppStillExplainsStaleHostAuthorizationSeparately() {
        recordHealth(wired = false, detail = "gated")
        assertEquals(HostWiringHealth.State.GATED, HostWiringStatus.state(app))
    }
}
