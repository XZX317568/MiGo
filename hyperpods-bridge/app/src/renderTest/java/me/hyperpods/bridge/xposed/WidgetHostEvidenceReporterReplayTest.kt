package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.HostEvidenceReport
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class WidgetHostEvidenceReporterReplayTest {
    private fun reporterIdle() {
        ReflectionHelpers.getField<ExecutorService>(WidgetHostEvidenceReporter, "worker")
            .submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun settleGate() {
        // A read may queue one coalesced refresh through main. Fence both sides before resetting.
        repeat(3) {
            ReflectionHelpers.getField<ExecutorService>(SystemEnhancementGate, "worker")
                .submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun clearProcessState() {
        reporterIdle()
        settleGate()
        assertFalse("reporter worker must have finished before resetting its throttle",
            ReflectionHelpers.getField(WidgetHostEvidenceReporter, "pending"))
        ReflectionHelpers.setField(WidgetHostEvidenceReporter, "lastAttempt", -1L)
        for ((name, value) in mapOf("app" to null, "lastRead" to -1L, "reading" to false,
            "readAgain" to false, "receiverRegistered" to false, "observerRegistered" to false)) {
            ReflectionHelpers.setField(SystemEnhancementGate, name, value)
        }
        ReflectionHelpers.getField<MutableCollection<*>>(SystemEnhancementGate, "listeners").clear()
        SystemEnhancementGateFixture.setPaused(null)
    }

    @Before fun setup() {
        clearProcessState()
        val app = RuntimeEnvironment.getApplication()
        // A process singleton from a previous Robolectric Application is not a current host.
        // Install the actual provider prerequisite as well as the authenticated user state.
        SystemEnhancementGateFixture.enable(app)
        settleGate()
        assertSame(app, ReflectionHelpers.getField(SystemEnhancementGate, "app"))
        assertTrue("the real provider must establish the enhancement gate", SystemEnhancementGate.enabled())
    }

    @After fun cleanup() = clearProcessState()

    private class Capture : ContentProvider() {
        val received = CountDownLatch(1)
        @Volatile var method: String? = null
        @Volatile var payload: Bundle? = null
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            this.method = method
            payload = extras?.let(::Bundle)
            received.countDown()
            return Bundle().apply { putBoolean("stored", true) }
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
            selectionArgs: Array<out String>?) = 0
    }

    @Test fun pausedEnhancementCannotPublishAndLaterEnabledObservationCan() {
        val app = RuntimeEnvironment.getApplication()
        val authority = "${ModuleContract.APPLICATION_ID}.host-evidence"
        val capture = Capture().apply { attachInfo(app, ProviderInfo().apply { this.authority = authority }) }
        ShadowContentResolver.registerProviderInternal(authority, capture)
        SystemEnhancementGateFixture.setPaused(true)
        WidgetHostEvidenceReporter.queried(app, true)
        reporterIdle()
        assertNull("a closed gate cannot publish host evidence", capture.payload)
        assertEquals(1L, capture.received.count)

        ShadowSystemClock.advanceBy(Duration.ofMillis(60_000))
        SystemEnhancementGateFixture.setPaused(false)
        val observed = SystemClock.elapsedRealtime()
        WidgetHostEvidenceReporter.queried(app, false)
        assertTrue("the next eligible real query must reach ContentResolver",
            capture.received.await(5, TimeUnit.SECONDS))
        assertEquals("report_widget", capture.method)
        assertFalse(requireNotNull(capture.payload).getBoolean("wired"))
        assertEquals(observed, capture.payload!!.getLong("observed"))
    }

    @Test fun actualWidgetReporterIncludesItsLoadedModuleAndTypedObservation() {
        val app = RuntimeEnvironment.getApplication()
        val authority = "${ModuleContract.APPLICATION_ID}.host-evidence"
        val capture = Capture().apply { attachInfo(app, ProviderInfo().apply { this.authority = authority }) }
        ShadowContentResolver.registerProviderInternal(authority, capture)
        // setup establishes the same enhancement/provider prerequisites as the real hook.
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        val observed = SystemClock.elapsedRealtime()
        WidgetHostEvidenceReporter.queried(app, true)
        assertTrue("report worker did not reach the actual ContentResolver endpoint",
            capture.received.await(5, TimeUnit.SECONDS))
        assertEquals("report_widget", capture.method)
        val payload = requireNotNull(capture.payload)
        assertEquals(setOf("wired", "observed", "module_version"), payload.keySet())
        assertEquals(HostEvidenceReport.MODULE_IDENTITY, payload.getString("module_version"))
        assertTrue(payload.getBoolean("wired"))
        assertEquals(observed, payload.getLong("observed"))
    }
}
