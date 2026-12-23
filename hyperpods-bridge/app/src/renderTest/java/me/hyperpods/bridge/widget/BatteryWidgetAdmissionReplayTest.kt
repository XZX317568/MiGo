package me.hyperpods.bridge.widget

import android.app.AlarmManager
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.ui.AppleDeviceArt
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlarmManager

/** Retained compatibility providers must not promote an old disk cache into a supported device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatteryWidgetAdmissionReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val widgets get() = shadowOf(AppWidgetManager.getInstance(context))
    private val now = 1_700_000_000_000L
    private var widgetId = 0
    private val rings = listOf(R.id.widget_ring_left, R.id.widget_ring_right, R.id.widget_ring_case)
    private val emptyRings = listOf(R.id.widget_empty_left, R.id.widget_empty_right, R.id.widget_empty_case)
    private val icons = listOf(R.id.widget_icon_left, R.id.widget_icon_right, R.id.widget_icon_case)

    @Before fun reset() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        ShadowAlarmManager.setAutoSchedule(false)
        // The boundary case is a reading from this boot, so this boot must already
        // be old enough to contain it. Robolectric otherwise starts near elapsed zero.
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(
            java.time.Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1))
        WidgetPresentation.clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC)
        BatterySnapshotStore.invalidate(context)
        widgetId = widgets.createWidget(AirPodsBatteryWidgetProvider::class.java, R.layout.widget_airpods_battery)
    }

    @After fun restoreClock() { WidgetPresentation.clock = Clock.systemUTC() }

    private fun show(
        model: String = "A3049",
        address: String = "00:11:22:33:44:55",
        connected: Boolean = true,
        updated: Long = now,
        levels: List<Int> = listOf(0, 50, 100)
    ): View {
        BatterySnapshotStore.write(context, connected, levels[0], levels[1], levels[2], "Renamed buds", "",
            updatedMs = updated, modelNumber = model, deviceAddress = address)
        AirPodsBatteryWidgetProvider.refreshAll(context)
        return widgets.getViewFor(widgetId)
    }

    private fun assertWithdrawn(view: View, why: String) {
        val generic = AppleDeviceArt.bitmap(context, null, 96)
        try {
            for (index in rings.indices) {
                assertEquals(why, View.GONE, view.findViewById<View>(rings[index]).visibility)
                assertEquals(why, View.VISIBLE, view.findViewById<View>(emptyRings[index]).visibility)
                val icon = view.findViewById<ImageView>(icons[index])
                assertEquals(why, View.VISIBLE, icon.visibility)
                assertTrue("$why must clear old model artwork", (icon.drawable as BitmapDrawable).bitmap.sameAs(generic))
            }
        } finally { generic.recycle() }
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_ring_extra).visibility)
        assertTrue("$why must cancel the old expiry appointment",
            shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.isEmpty())
    }

    @Test fun everySupportedEarbudNumberShowsThreeSlotsAndItsOwnArtwork() {
        val numbers = AirPodsModels.all.flatMap { it.modelNumbers }
        assertEquals(29, numbers.size)
        for (model in numbers) {
            val view = show(model)
            for ((index, progress) in listOf(3, 50, 100).withIndex()) {
                val ring = view.findViewById<ProgressBar>(rings[index])
                assertEquals(model, View.VISIBLE, ring.visibility)
                assertEquals("$model keeps a visible zero reading", progress, ring.progress)
                assertEquals(View.GONE, view.findViewById<View>(emptyRings[index]).visibility)
            }
            val art = requireNotNull(AppleDeviceArt.of(model))
            for ((index, resource) in listOf(art.left, art.right, art.case ?: art.product).withIndex()) {
                val expected = AppleDeviceArt.bitmap(context, resource, 96)
                try {
                    assertTrue("$model slot $index", (view.findViewById<ImageView>(icons[index]).drawable as BitmapDrawable)
                        .bitmap.sameAs(expected))
                } finally { expected.recycle() }
            }
            assertEquals(View.GONE, view.findViewById<View>(R.id.widget_ring_extra).visibility)
        }
    }

    @Test fun excludedUnknownAndCaseNumbersWithdrawPreviouslySupportedLevelsAndArt() {
        for (model in listOf("A2096", "A3184", "A3454", "A2015", "A2576", "A2872", "A1748",
            "A2566", "A2700", "A2968", "A3058", "", "unknown", "AirPods Pro 2")) {
            show()
            assertWithdrawn(show(model), model)
        }
    }

    @Test fun absentOrMalformedAddressesCannotBindLegacySupportedModelData() {
        for (address in listOf("", " ", "00:00:00:00:00:00", "00:11:22", "00-11-22-33-44-55", "00:11:22:33:44:GG")) {
            show()
            assertWithdrawn(show(address = address), "address=$address")
        }
        assertEquals(View.VISIBLE, show(address = " aa:bb:cc:dd:ee:ff ")
            .findViewById<View>(R.id.widget_ring_left).visibility)
    }

    @Test fun legacyJsonWithoutIdentityNeverDisplaysSupportedLevelsOrArt() {
        show()
        val file = File(context.filesDir, "hyperpods_widget_battery.json")
        val json = JSONObject(file.readText()).apply { remove("device_address") }
        file.writeText(json.toString())
        AirPodsBatteryWidgetProvider.refreshAll(context)
        assertWithdrawn(widgets.getViewFor(widgetId), "legacy address-less JSON")
        json.put("device_address", "00:11:22:33:44:55").remove("model_number")
        file.writeText(json.toString())
        AirPodsBatteryWidgetProvider.refreshAll(context)
        assertWithdrawn(widgets.getViewFor(widgetId), "legacy model-less JSON")
    }

    @Test fun disconnectedExpiredAndFutureSnapshotsClearCurrentArtwork() {
        show()
        assertWithdrawn(show(connected = false), "disconnected")
        for (updated in listOf(0L, now - WidgetPresentation.STALE_AFTER_MS - 1,
            now + WidgetPresentation.CLOCK_TOLERANCE_MS + 1)) {
            show()
            assertWithdrawn(show(updated = updated), "timestamp=$updated")
        }
        assertEquals(View.VISIBLE, show(updated = now - WidgetPresentation.STALE_AFTER_MS)
            .findViewById<View>(R.id.widget_ring_left).visibility)
    }

    @Test fun unknownIndividualLevelsDoNotSuppressOtherSupportedSlots() {
        val view = show(levels = listOf(-1, 42, 101))
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_ring_left).visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_ring_right).visibility)
        assertEquals(42, view.findViewById<ProgressBar>(R.id.widget_ring_right).progress)
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_ring_case).visibility)
    }
}
