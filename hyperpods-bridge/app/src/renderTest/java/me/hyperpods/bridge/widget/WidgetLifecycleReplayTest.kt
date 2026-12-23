package me.hyperpods.bridge.widget

import android.app.AlarmManager
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import java.time.Duration
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.service.BackendLifecycleGate
import me.hyperpods.bridge.service.InternalControlService
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlarmManager

/** Production service -> atomic snapshot -> widget update/alarm -> click dispatch, without a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetLifecycleReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val widgets get() = shadowOf(AppWidgetManager.getInstance(context))
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java))

    @Before fun reset() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        ShadowAlarmManager.setAutoSchedule(false)
        WidgetPresentation.clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC)
        BatterySnapshotStore.invalidate(context)
    }

    @After fun restoreClock() { WidgetPresentation.clock = Clock.systemUTC() }

    private fun advanceBy(duration: Duration) {
        WidgetPresentation.clock = Clock.offset(WidgetPresentation.clock, duration)
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(duration)
    }

    private fun write(
        mode: Int = NoiseMode.NOISE_CANCELLATION,
        modelNumber: String = "A3049",
        deviceAddress: String = "00:11:22:33:44:55",
        supportsAdaptive: Boolean = false
    ): Long {
        val at = WidgetPresentation.clock.millis()
        BatterySnapshotStore.write(context, true, 71, 72, 73, "AirPods", "", mode,
            systemLinkUp = true, supportsAdaptive = supportsAdaptive, updatedMs = at,
            modelNumber = modelNumber, deviceAddress = deviceAddress)
        assertEquals("the production writer must atomically replace the old snapshot", at, BatterySnapshotStore.read(context).updatedMs)
        return at
    }

    private fun addTiles(): IntArray = intArrayOf(
        widgets.createWidget(AirPodsBatteryWidgetProvider::class.java, R.layout.widget_airpods_battery),
        widgets.createWidget(AirPodsModeWidgetProvider::class.java, R.layout.widget_airpods_mode)
    )

    private fun assertEmpty(ids: IntArray) {
        val battery = widgets.getViewFor(ids[0])
        assertEquals(View.GONE, battery.findViewById<View>(R.id.widget_ring_left).visibility)
        assertEquals(View.VISIBLE, battery.findViewById<View>(R.id.widget_empty_left).visibility)
        val mode = widgets.getViewFor(ids[1]).findViewById<TextView>(R.id.widget_mode_label)
        assertEquals(context.getString(R.string.widget_mode_disconnected), mode.text.toString())
    }

    private fun assertOneShotPair(at: Long) {
        assertEquals(2, alarms.scheduledAlarms.size)
        assertEquals(setOf(AirPodsBatteryWidgetProvider.ACTION_REFRESH, AirPodsModeWidgetProvider.ACTION_REFRESH),
            alarms.scheduledAlarms.map { shadowOf(it.operation).savedIntent.action }.toSet())
        for (alarm in alarms.scheduledAlarms) {
            assertEquals(AlarmManager.RTC, alarm.type)
            assertEquals(at + WidgetPresentation.STALE_AFTER_MS + 60_000L, alarm.triggerAtTime)
            assertEquals("never poll or repeat", 0L, alarm.interval)
            assertFalse("staleness must not wake a sleeping device", alarm.allowWhileIdle)
        }
        assertEquals("painting must not renew a reading", at, BatterySnapshotStore.read(context).updatedMs)
    }

    @Test fun firstAddAndAllUpdateEntrypointsScheduleFromTheExistingSnapshot() {
        val at = write()
        AirPodsBatteryWidgetProvider.refreshAll(context)
        AirPodsModeWidgetProvider.refreshAll(context)
        assertTrue("snapshot was written before any widget existed", alarms.scheduledAlarms.isEmpty())
        val ids = addTiles()
        assertOneShotPair(at)

        for (action in listOf(AppWidgetManager.ACTION_APPWIDGET_UPDATE,
            AirPodsBatteryWidgetProvider.ACTION_MIUI_UPDATE)) {
            ids.forEach { id ->
                widgets.getAppWidgetProviderFor(id).onReceive(context,
                    Intent(action).putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(id)))
            }
            assertOneShotPair(at)
        }
        AirPodsBatteryWidgetProvider.refreshAll(context)
        AirPodsModeWidgetProvider.refreshAll(context)
        assertOneShotPair(at)
    }

    @Test fun coldServiceCreationWithdrawsOldReadingsWithoutCreatingABackend() {
        write()
        val ids = addTiles()
        val service = Robolectric.buildService(AirPodsControlService::class.java)
        try {
            service.create()
            val holder = AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
                isAccessible = true
            }.get(service.get()) as BackendLifecycleGate<*>
            assertFalse("onCreate must not acquire a protocol backend", holder.isInitialized())
            val snapshot = BatterySnapshotStore.read(context)
            assertEquals(0L, snapshot.updatedMs)
            assertFalse(snapshot.connected)
            assertFalse(snapshot.systemLinkUp)
            assertEquals(listOf(-1, -1, -1, -1), listOf(snapshot.left, snapshot.right, snapshot.caseBatt, snapshot.mode))
            // Retired AppWidget providers are not refreshed by the service; an old host's next
            // update must consume the invalidation without reviving the previous readings.
            AirPodsBatteryWidgetProvider.refreshAll(context)
            AirPodsModeWidgetProvider.refreshAll(context)
            assertEmpty(ids)
            assertTrue("cold invalidation cancels the old expiry appointment", alarms.scheduledAlarms.isEmpty())
        } finally { service.destroy() }
    }

    @Test fun noNewDataExpiresBothTilesAndDoesNotRearmAnAlarm() {
        val at = write()
        val ids = addTiles()
        advanceBy(Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 60_001L))
        val due = alarms.scheduledAlarms.toList()
        for (alarm in due) {
            context.getSystemService(AlarmManager::class.java).cancel(alarm.operation!!)
            val envelope = shadowOf(alarm.operation).savedIntent
            val id = ids.single { widgets.getAppWidgetProviderFor(it).javaClass.name == envelope.component!!.className }
            // The Android delivery boundary hands the actual scheduled Intent to the actual provider.
            widgets.getAppWidgetProviderFor(id).onReceive(context, envelope)
        }
        assertEmpty(ids)
        assertEquals(at, BatterySnapshotStore.read(context).updatedMs)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        val app = shadowOf(RuntimeEnvironment.getApplication())
        assertTrue(widgets.getViewFor(ids[1]).findViewById<View>(android.R.id.background).performClick())
        assertNotNull(app.nextStartedActivity)
        assertNull("an expired tile cannot send a noise command", app.nextStartedService)
    }

    @Test fun newDataReplacesRatherThanAddsExpiryAppointments() {
        val first = write()
        addTiles()
        assertOneShotPair(first)
        advanceBy(Duration.ofMinutes(2))
        val newer = write(NoiseMode.TRANSPARENCY)
        assertTrue(newer > first)
        AirPodsBatteryWidgetProvider.refreshAll(context)
        AirPodsModeWidgetProvider.refreshAll(context)
        assertOneShotPair(newer)
    }

    @Test fun rejectedOrUnboundIdentityCancelsBothLegacyWidgetExpiryAppointments() {
        val ids = addTiles()
        for ((model, address) in listOf("A2096" to "00:11:22:33:44:55",
            "A1914" to "00:11:22:33:44:55", "A3049" to "", "A3049" to "00:00:00:00:00:00")) {
            val at = write()
            AirPodsBatteryWidgetProvider.refreshAll(context)
            AirPodsModeWidgetProvider.refreshAll(context)
            assertOneShotPair(at)
            BatterySnapshotStore.write(context, true, 71, 72, 73, "AirPods", "", NoiseMode.NOISE_CANCELLATION,
                systemLinkUp = true, updatedMs = at, modelNumber = model, deviceAddress = address)
            AirPodsBatteryWidgetProvider.refreshAll(context)
            AirPodsModeWidgetProvider.refreshAll(context)
            assertEmpty(ids)
            assertTrue("$model/$address cannot renew a compatibility widget", alarms.scheduledAlarms.isEmpty())
        }
    }

    @Test fun aClickOnUnrepaintedExpiredRemoteViewsDoesNotBindOrSendTheOldMode() {
        write()
        val ids = addTiles()
        val oldView = widgets.getViewFor(ids[1])
        advanceBy(Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1L))
        assertTrue(oldView.findViewById<View>(android.R.id.background).performClick())
        val app = shadowOf(RuntimeEnvironment.getApplication())
        val command = app.nextStartedService
        assertNotNull(command)
        val service = Robolectric.buildService(InternalControlService::class.java).create()
        try {
            service.get().onStartCommand(command, 0, 1)
            assertTrue("stale widget input cannot start control binding", app.boundServiceConnections.isEmpty())
            assertNull(app.nextStartedService)
            AirPodsModeWidgetProvider.refreshAll(context)
            assertEquals(context.getString(R.string.widget_mode_disconnected),
                widgets.getViewFor(ids[1]).findViewById<TextView>(R.id.widget_mode_label).text.toString())
        } finally { service.destroy() }
    }

    @Test fun freshWidgetAndLegacyNotificationCommandsStillUseTheControlService() {
        val at = write()
        val calls = mutableListOf<Int>()
        val control = object : IAirPodsControl.Default() {
            override fun isServiceReady() = true
            override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                calls += mode
                return AirPodsResult.OK
            }
        }
        val service = Robolectric.buildService(InternalControlService::class.java).create()
        try {
            InternalControlService::class.java.getDeclaredField("api").apply { isAccessible = true }
                .set(service.get(), control)
            val widget = Intent().putExtra("noise", NoiseMode.TRANSPARENCY)
                .putExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, at)
            service.get().onStartCommand(widget, 0, 1)
            BatterySnapshotStore.invalidate(context)
            service.get().onStartCommand(Intent().putExtra("mode", 4), 0, 2)
            assertEquals(listOf(NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE), calls)
        } finally { service.destroy() }
    }

    @Test fun rejectedIdentityOrModeCannotBindActivateOrSendAWidgetCommand() {
        val validAddress = "00:11:22:33:44:55"
        val rejected = listOf(
            Triple("A2096", validAddress, NoiseMode.NOISE_CANCELLATION), // Max
            Triple("A1914", validAddress, NoiseMode.NOISE_CANCELLATION), // Beats
            Triple("A9999", validAddress, NoiseMode.NOISE_CANCELLATION),
            Triple("A2700", validAddress, NoiseMode.NOISE_CANCELLATION), // charging case
            Triple("", validAddress, NoiseMode.NOISE_CANCELLATION),
            Triple("A1523", validAddress, NoiseMode.NOISE_CANCELLATION), // no listening modes
            Triple("A3053", validAddress, NoiseMode.NOISE_CANCELLATION),
            Triple("A3049", "", NoiseMode.NOISE_CANCELLATION),
            Triple("A3049", "invalid-address", NoiseMode.NOISE_CANCELLATION),
            Triple("A3049", "00:00:00:00:00:00", NoiseMode.NOISE_CANCELLATION),
            Triple("A3049", validAddress, -1),
            Triple("A3049", validAddress, 4),
            Triple("A2084", validAddress, NoiseMode.ADAPTIVE) // stale unsupported mode
        )
        val app = shadowOf(RuntimeEnvironment.getApplication())
        for ((model, address, mode) in rejected) {
            val at = write(mode, model, address, supportsAdaptive = true)
            val next = if (mode == NoiseMode.NOISE_CANCELLATION) NoiseMode.TRANSPARENCY else NoiseMode.NOISE_CANCELLATION
            val command = Intent().putExtra("noise", next)
                .putExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, at)
            val service = Robolectric.buildService(InternalControlService::class.java).create()
            try {
                service.get().onStartCommand(command, 0, 1)
                assertTrue("$model/$address/$mode cannot bind", app.boundServiceConnections.isEmpty())
                assertNull("$model/$address/$mode cannot start the control service", app.nextStartedService)
                val calls = mutableListOf<Int>()
                val api = object : IAirPodsControl.Default() {
                    override fun isServiceReady(): Boolean { calls += -100; return true }
                    override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                        calls += mode; return AirPodsResult.OK
                    }
                }
                InternalControlService::class.java.getDeclaredField("api").apply { isAccessible = true }
                    .set(service.get(), api)
                service.get().onStartCommand(command, 0, 2)
                assertTrue("$model/$address/$mode cannot activate or mutate an existing binding", calls.isEmpty())
            } finally { service.destroy() }
        }
    }

    @Test fun pro1IgnoresAnOldAdaptiveFlagAndAcceptsItsRealNextMode() {
        val at = write(NoiseMode.TRANSPARENCY, modelNumber = "A2084", supportsAdaptive = true)
        val calls = mutableListOf<Int>()
        val service = Robolectric.buildService(InternalControlService::class.java).create()
        try {
            val api = object : IAirPodsControl.Default() {
                override fun isServiceReady(): Boolean { calls += -100; return true }
                override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                    calls += mode; return AirPodsResult.OK
                }
            }
            InternalControlService::class.java.getDeclaredField("api").apply { isAccessible = true }
                .set(service.get(), api)
            val command = Intent().putExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, at)
            service.get().onStartCommand(Intent(command).putExtra("noise", NoiseMode.ADAPTIVE), 0, 1)
            assertTrue("the stale flag cannot authorize Adaptive", calls.isEmpty())
            service.get().onStartCommand(Intent(command).putExtra("noise", NoiseMode.NOISE_CANCELLATION), 0, 2)
            assertEquals(listOf(-100, NoiseMode.NOISE_CANCELLATION), calls)
        } finally { service.destroy() }
    }

    @Test fun aWidgetQueuedBeforeBindingIsRecheckedAtDispatch() = queuedBoundary {
        advanceBy(Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1L))
    }

    @Test fun aWidgetQueuedBeforeBindingCannotUseARejectedReplacementIdentity() = queuedBoundary {
        write(modelNumber = "A2096")
    }

    private fun queuedBoundary(beforeDispatch: () -> Unit) {
        val at = write()
        val calls = mutableListOf<Int>()
        val service = Robolectric.buildService(InternalControlService::class.java).create()
        try {
            val api = object : IAirPodsControl.Default() {
                override fun isServiceReady(): Boolean { calls += -100; return true }
                override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                    calls += mode; return AirPodsResult.OK
                }
            }
            val intent = Intent().putExtra("noise", NoiseMode.TRANSPARENCY)
                .putExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, at)
            @Suppress("UNCHECKED_CAST")
            val queue = InternalControlService::class.java.getDeclaredField("pending").apply { isAccessible = true }
                .get(service.get()) as MutableList<Pair<Int, Intent>>
            queue += 1 to intent
            InternalControlService::class.java.getDeclaredField("api").apply { isAccessible = true }.set(service.get(), api)
            beforeDispatch()
            InternalControlService::class.java.getDeclaredMethod("drain").apply { isAccessible = true }.invoke(service.get())
            assertTrue("no readiness activation or setter after snapshot admission is lost", calls.isEmpty())
            assertTrue(queue.isEmpty())
        } finally { service.destroy() }
    }

    @Test fun aWidgetThatExpiresWhileAwaitingRetryDoesNotSendAgain() = retryBoundary(widget = true) {
        advanceBy(Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1L))
    }

    @Test fun aWidgetRetryDoesNotOverwriteANewerSnapshotMode() = retryBoundary(widget = true) {
        write(NoiseMode.TRANSPARENCY)
    }

    @Test fun aWidgetRetryCannotUseAnUnboundReplacementIdentity() = retryBoundary(widget = true) {
        write(deviceAddress = "00:00:00:00:00:00")
    }

    @Test fun aLegacyNotificationRetryDoesNotRequireAWidgetSnapshot() = retryBoundary(widget = false) {
        advanceBy(Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1L))
    }

    private fun retryBoundary(widget: Boolean, beforeRetry: () -> Unit) {
        val at = write()
        val calls = mutableListOf<Pair<Int, Boolean>>()
        val service = Robolectric.buildService(InternalControlService::class.java).create()
        try {
            val api = object : IAirPodsControl.Default() {
                override fun isServiceReady() = true
                override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                    calls += mode to retry
                    return if (calls.size == 1) AirPodsResult.ERR_NOT_CONNECTED else AirPodsResult.OK
                }
            }
            InternalControlService::class.java.getDeclaredField("api").apply { isAccessible = true }.set(service.get(), api)
            val intent = Intent().putExtra("noise", NoiseMode.TRANSPARENCY)
            if (widget) intent.putExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, at)
            service.get().onStartCommand(intent, 0, 1)
            assertEquals(listOf(NoiseMode.TRANSPARENCY to false), calls)
            beforeRetry()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500L))
            val expected = if (widget) listOf(NoiseMode.TRANSPARENCY to false)
                else listOf(NoiseMode.TRANSPARENCY to false, NoiseMode.TRANSPARENCY to true)
            assertEquals(expected, calls)
            val retries = InternalControlService::class.java.getDeclaredField("activeRetries").apply { isAccessible = true }
                .get(service.get()) as java.util.concurrent.atomic.AtomicInteger
            assertEquals("dropped or completed retry releases the service", 0, retries.get())
        } finally { service.destroy() }
    }
}
