package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real App navigation and layout; only earphone transport is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w360dp-h720dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppleHierarchyRenderTest {
    private lateinit var controller: ActivityController<UiStatePolishRenderTest.PolishActivity>
    private lateinit var device: UiStatePolishRenderTest.PolishControl

    @Before fun setup() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        device = UiStatePolishRenderTest.PolishControl().apply { mic = 0 }
        UiStatePolishRenderTest.PolishActivity.pending = device
        controller = Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java,
            Intent(app, UiStatePolishRenderTest.PolishActivity::class.java)).setup()
        settle()
    }

    @After fun cleanup() {
        controller.close()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        RuntimeEnvironment.setFontScale(1f)
        UiStatePolishRenderTest.PolishActivity.pending = null
    }

    @Test @Config(qualifiers = "zh-rCN-w392dp-h840dp-notnight-mdpi")
    fun disconnectedPagesKeepTheirPurpose() {
        device.connected = false
        device.number = ""
        device.address = ""
        device.failEqReads = true
        device.failVolumeRead = true
        device.mic = -1
        device.publishState(); settle()
        val activity = controller.get()
        for (key in listOf("sounds", "gestures", "a11y", "find", "battery", "calls", "device", "version", "eq")) {
            activity.openPage(key); settle()
            capture("offline-$key")
            val views = descendants(activity.findViewById(R.id.pageContainer)).filter { it.isShown }
            assertEquals(key, 1, views.filterIsInstance<OfflineFeatureArt>().size)
            assertEquals(key, 0, views.filterIsInstance<TextView>().count { it.text == activity.getString(R.string.connection_connect) })
            assertFalse(key, views.filterIsInstance<TextView>().any { it.text == activity.getString(R.string.device_info_unread) })
            if (key == "gestures") {
                val localGesture = views.filterIsInstance<IosRow>().single { it.rowFeatureName() == "stem_single" }
                assertTrue("offline local gesture choices remain usable", localGesture.isEnabled && localGesture.isChoiceAvailable())
            }
            if (key == "battery") assertTrue(views.filterIsInstance<IosRow>().single().isEnabled)
            if (key == "device") assertTrue(activity.findViewById<View>(R.id.rowName).isShown)
        }
        assertEquals(0, device.connectRequests)
        assertEquals(0, device.volumeWrites)
        assertTrue(device.choiceWrites.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w392dp-h840dp-night-mdpi")
    fun coldStartShowsHelpAndRestoresControlsInPlace() {
        controller.close()
        device.connected = false
        device.number = ""
        device.address = ""
        device.name = "AirPods"
        val activity = UiStatePolishRenderTest.PolishActivity::class.java
        controller = Robolectric.buildActivity(activity, Intent(RuntimeEnvironment.getApplication(), activity)).setup()
        settle()
        val host = controller.get()
        for (key in listOf("gestures", "find", "battery", "a11y", "sounds", "calls")) {
            host.openPage(key); settle()
            capture("cold-$key")
            assertTrue(key, host.findViewById<View>(R.id.connectionRecovery).isShown)
        }
        assertFalse(rows().any { it.isShown })
        host.openPage("home"); settle()
        val homePanel = host.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
        val button = descendants(homePanel).filterIsInstance<TextView>().single { it.text == host.getString(R.string.connection_connect) }
        assertEquals(0, device.connectRequests)
        button.performClick(); button.performClick(); settle()
        assertEquals(1, device.connectRequests)
        assertFalse(button.isEnabled)
        host.openPage("calls"); settle()
        val panel = host.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
        device.address = "00:00:00:00:00:02"
        device.number = "A3049"
        device.connected = true
        device.physicalSession++
        device.publishState(); settle()
        assertFalse(panel.isShown)
        assertTrue(rows().any { it.isShown })
        assertTrue(device.choiceWrites.isEmpty())
    }

    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun narrowEnglishDetailKeepsTextAndLocalControls() {
        RuntimeEnvironment.setFontScale(1.8f)
        device.connected = false
        device.publishState(); settle()
        for (key in listOf("find", "battery", "gestures")) {
            controller.get().openPage(key); settle()
            capture("offline-en-large-$key")
        }
    }

    @Test fun hearingPagesRecoverAfterAnInPlaceDisconnect() {
        device.number = "A3063"
        device.publishState(); settle()
        val host = controller.get()
        for (key in listOf("hha", "hpp")) {
            host.openPage(key); settle()
            val panel = host.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
            assertTrue(key, rows().any { it.isShown })
            device.connected = false
            device.publishState(); settle()
            assertTrue(key, panel.isShown)
            assertFalse(key, rows().any { it.isShown })
            capture("offline-$key")
            device.connected = true
            device.physicalSession++
            device.publishState(); settle()
            assertFalse(key, panel.isShown)
            assertTrue(key, rows().any { it.isShown })
        }
        assertEquals(0, device.connectRequests)
    }

    @Test fun homeKeepsAppleCoreTogetherAndExperimentsUnderMore() {
        val activity = controller.get()
        val core = listOf(R.string.row_audio_routing, R.string.row_controls_gestures, R.string.sec_a11y)
        val care = listOf(R.string.sec_battery, R.string.sec_find)
        val extras = listOf(R.string.product_connections_title, R.string.row_call_enhancement,
            R.string.system_display_title)
        val experiments = activity.getString(R.string.product_experiments_title)
        assertFalse(rows().any { it.titleText() == experiments })
        fun group(titles: List<Int>): IosCard {
            val selected = titles.map { row(activity.getString(it)) }
            val card = enclosingCard(selected.first())
            assertTrue(selected.all { enclosingCard(it) === card })
            assertEquals(titles.size, descendants(card).filterIsInstance<IosRow>().size)
            return card
        }
        val first = group(core)
        val second = group(care)
        val third = group(extras)
        assertNotSame(first, second)
        assertNotSame(second, third)
        capture("app-home-order")
        for ((title, expected) in listOf(
            R.string.row_audio_routing to R.string.sec_sounds,
            R.string.sec_battery to R.string.sec_battery_health,
            R.string.system_display_title to R.string.system_display_title,
            R.string.product_connections_title to R.string.product_connections_title,
            R.string.row_call_enhancement to R.string.sec_calls
        )) {
            row(activity.getString(title)).performClick(); settle()
            assertEquals(activity.getString(expected), activity.findViewById<TextView>(R.id.tvNavTitle).text.toString())
            activity.findViewById<View>(R.id.btnBack).performClick(); settle()
        }
        val more = activity.getString(R.string.help_settings_title)
        assertTrue(row(more).performClick()); settle()
        assertTrue(row(experiments).performClick()); settle()
        fun title() = activity.findViewById<TextView>(R.id.tvNavTitle).text.toString()
        assertEquals(experiments, title())
        assertTrue(activity.findViewById<View>(R.id.btnBack).performClick()); settle()
        assertEquals(more, title())
        assertTrue(row(experiments).isShown)
        assertTrue(activity.findViewById<View>(R.id.btnBack).performClick()); settle()
        assertTrue(row(more).isShown)
        assertFalse(rows().any { it.titleText() == experiments })
        assertEquals("navigation does not edit microphone", 0, device.mic)
        assertEquals(0, device.volumeWrites)
        assertTrue(device.choiceWrites.isEmpty())
    }

    @Test fun audioCareAndDisplayPagesContainTheirOwnControls() {
        val activity = controller.get()
        activity.openPage("sounds"); settle()
        val audio = rows().map { it.titleText().toString() }
        assertTrue(audio.contains(activity.getString(R.string.row_mic)))
        assertTrue(audio.contains(activity.getString(R.string.row_in_case_tone)))
        assertTrue(audio.indexOf(activity.getString(R.string.row_adaptive_volume)) <
            audio.indexOf(activity.getString(R.string.row_conversation)))
        assertTrue(audio.indexOf(activity.getString(R.string.row_conversation)) <
            audio.indexOf(activity.getString(R.string.row_equalizer)))
        capture("app-audio-order")
        activity.openPage("battery"); settle()
        assertEquals(listOf(activity.getString(R.string.row_optimized_charging),
            activity.getString(R.string.row_case_low_battery_alert)), rows().map { it.titleText().toString() })
        capture("app-battery-order")
        activity.openPage("presentation"); settle()
        assertEquals(setOf("lid_popup_enabled", "lid_island_enabled", "peer_island_enabled"),
            rows().mapNotNull { it.rowFeatureName() }.toSet())
        assertEquals(1, rows().count { it.titleText() == activity.getString(R.string.system_enhancements_title) })
        capture("app-display-order")
        activity.openPage("calls"); settle()
        assertFalse(rows().any { it.titleText() == activity.getString(R.string.row_mic) })
        activity.openPage("more"); settle()
        assertEquals(listOf(R.string.sec_advanced, R.string.onboarding_title,
            R.string.product_experiments_title, R.string.sec_about_self).map { activity.getString(it) },
            rows().map { it.titleText().toString() })
    }

    @Test @Config(qualifiers = "zh-rCN-w840dp-h720dp-land-mdpi")
    fun wideSidebarPreservesTheLocalBatteryAndDisplayControlsForAnUnknownModel() {
        val activity = controller.get()
        val sidebar = activity.findViewById<ViewGroup>(R.id.categorySidebar)
        fun entry(key: String): View = (0 until sidebar.childCount).map { sidebar.getChildAt(it) }.single { it.tag == key }
        assertFalse(descendants(sidebar).any { it.tag == "experiments" })
        assertTrue(entry("more").performClick()); settle()
        assertTrue(row(activity.getString(R.string.product_experiments_title)).isShown)
        device.number = "A1796"; device.publishState(); settle()
        assertFalse("retired Beats are not reintroduced by UI grouping", HpControlBus.isModelKnown())
        assertEquals(View.VISIBLE, entry("battery").visibility)
        assertTrue(entry("battery").performClick()); settle()
        assertEquals(activity.getString(R.string.sec_battery_health), activity.findViewById<TextView>(R.id.tvNavTitle).text.toString())
        assertEquals(listOf(activity.getString(R.string.row_case_low_battery_alert)),
            rows().filter { it.visibility == View.VISIBLE }.map { it.titleText().toString() })
        assertEquals(View.VISIBLE, entry("presentation").visibility)
        assertTrue(entry("presentation").performClick()); settle()
        assertEquals(setOf("lid_popup_enabled", "lid_island_enabled", "peer_island_enabled"),
            rows().filter { it.visibility == View.VISIBLE }.mapNotNull { it.rowFeatureName() }.toSet())
        device.number = "A3049"; device.publishState(); settle()
        assertTrue(entry("battery").performClick()); settle()
        assertTrue(rows().any { it.titleText() == activity.getString(R.string.row_optimized_charging) && it.visibility == View.VISIBLE })
        assertEquals(0, device.connectRequests)
        assertTrue(device.choiceWrites.isEmpty())
    }

    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun narrowEnglishLargeTextKeepsTheNewDisplayPageReadable() {
        RuntimeEnvironment.setFontScale(1.8f)
        controller.get().openPage("presentation"); settle()
        capture("app-display-en-large")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun narrowChineseLargeTextKeepsTheNewDisplayPageReadable() {
        RuntimeEnvironment.setFontScale(1.8f)
        controller.get().openPage("presentation"); settle()
        capture("app-display-zh-large")
    }

    private fun row(title: String) = rows().single { it.titleText().toString() == title }
    private fun rows() = descendants(controller.get().findViewById(R.id.pageContainer)).filterIsInstance<IosRow>()
    private fun enclosingCard(view: View): IosCard {
        var current = view.parent
        while (current !is IosCard) current = (current as View).parent
        return current
    }
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
    private fun capture(name: String) {
        val activity = controller.get()
        val width = activity.resources.configuration.screenWidthDp
        val height = activity.resources.configuration.screenHeightDp
        val root = activity.findViewById<View>(R.id.appRoot)
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val content = activity.findViewById<ViewGroup>(R.id.pageScroll).getChildAt(0)
        descendants(content).filterIsInstance<TextView>().filter { it.isShown }.forEach { text ->
            val layout = text.layout ?: return@forEach
            for (line in 0 until layout.lineCount) assertEquals("text is truncated: ${text.text}", 0, layout.getEllipsisCount(line))
        }
        val dir = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let(::File) ?: return
        dir.mkdirs()
        val file = File(dir, "$name.png")
        assertFalse(file.exists())
        val bitmap = Bitmap.createBitmap(content.width, content.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
            content.draw(canvas)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
}
