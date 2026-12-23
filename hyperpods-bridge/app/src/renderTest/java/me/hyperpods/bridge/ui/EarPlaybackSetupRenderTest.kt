package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Requires the candidate's compiled page_sounds and strings; no substituted resource text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class EarPlaybackSetupRenderTest {
    class HostActivity : Activity(), IosHost {
        var openedPage: String? = null
        override fun openPage(pageId: String) { openedPage = pageId }
        override fun openChoicePage(row: IosRow) = Unit
        override fun openRenamePage(row: IosRow) = Unit
        override fun openPressHoldPage(row: IosRow) = Unit
        override fun runRowAction(action: String, row: IosRow) = Unit
    }

    private class Control : IAirPodsControl.Default() {
        var ready = false
        override fun isConnected() = true
        override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:FF"
        override fun getModelNumber() = "A3049"
        override fun getUiSnapshot(): Bundle = ControlUiSnapshotCodec.encode(
            ControlUiSnapshot(4, 1, connectedDeviceAddress, true, 0,
                textValues = mapOf("model_number" to modelNumber,
                    "setting_ear_detection_state" to "confirmed",
                    "setting_ear_detection_confirmed" to "true",
                    "setting_sleep_detection_state" to "confirmed",
                    "setting_sleep_detection_confirmed" to "false",
                    "setting_adaptive_volume_state" to "confirmed",
                    "setting_adaptive_volume_confirmed" to "false",
                    "setting_conversation_state" to "confirmed",
                    "setting_conversation_confirmed" to "false"),
                intValues = mapOf("runtime_ear_playback_state" to if (ready) 1 else 2)))
    }

    @Test fun missingHostOffersTheExistingFreeSetupRoute() = render("light", 400, 1f)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkSetupRemainsReadable() = render("dark", 400, 1f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun narrowLargeTextRetainsTheWholeStatusAndAction() {
        render("narrow-large", 320, 1.8f)
        render("unsupported-narrow-large", 320, 1.8f, sdkInt = 32)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun narrowLargeEnglishRetainsTheWholeStatusAndAction() {
        render("english-large", 320, 1.8f)
        render("unsupported-english-large", 320, 1.8f, sdkInt = 32)
    }

    private fun render(name: String, width: Int, fontScale: Float, sdkInt: Int = 35) {
        // Exercise the API-level presentation using the same frozen rendering engine.
        // Runtime ear-control safety is covered separately; this is not an API32 device run.
        val originalSdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdkInt)
        RuntimeEnvironment.setFontScale(fontScale)
        HpControlBus.attach(null)
        val api = Control()
        HpControlBus.attach(api)
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val page = activity.layoutInflater.inflate(R.layout.page_sounds, null)
            activity.setContentView(page)
            shadowOf(Looper.getMainLooper()).idle()
            val rows = descendants(page).filterIsInstance<IosRow>()
            val ear = rows.single { it.titleText() == activity.getString(R.string.row_ear_detection) }
            val setup = requireNotNull(page.findViewWithTag<IosRow>("hp_ear_playback_setup")) {
                "Compile the candidate page_sounds resource before running this render"
            }
            val unsupported = sdkInt < 33
            val detail = activity.resources.getIdentifier(
                if (unsupported) "ear_playback_platform_unsupported" else "ear_playback_setup_detail",
                "string", activity.packageName)
            assertTrue("Candidate setup string is compiled", detail != 0)
            assertTrue(ear.isEnabled)
            assertTrue("Keep the saved preference", ear.createAccessibilityNodeInfo().isChecked)
            assertEquals(if (unsupported) View.GONE else View.VISIBLE, setup.visibility)
            assertTrue(descendants(ear).filterIsInstance<TextView>()
                .any { it.text.toString() == activity.getString(detail) })
            val earNode = ear.createAccessibilityNodeInfo()
            val earA11yAnnouncement = listOfNotNull(
                earNode.contentDescription?.toString(),
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(earNode).stateDescription?.toString()
            ).joinToString("，")
            assertTrue(earA11yAnnouncement.contains(activity.getString(detail)))
            page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            page.layout(0, 0, width, 800)
            val card = ear.parent as IosCard
            val visibleLabels = descendants(card).filterIsInstance<TextView>().filter { label ->
                generateSequence<View>(label) { it.parent as? View }
                    .all { it.visibility == View.VISIBLE }
            }
            assertTrue("Platform feedback is visible", visibleLabels.any {
                it.text.toString() == activity.getString(detail)
            })
            for (label in visibleLabels) {
                val layout = requireNotNull(label.layout) { "Not laid out: ${label.text}" }
                assertEquals("Text end: ${label.text}", label.text.length, layout.getLineEnd(layout.lineCount - 1))
                assertTrue("Text height: ${label.text}", layout.height <=
                    label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
            }
            if (unsupported) {
                assertNull(activity.openedPage)
            } else {
                assertTrue("48dp setup action", setup.height >= 48)
                val title = activity.resources.getIdentifier("ear_playback_setup_title", "string", activity.packageName)
                assertTrue("Candidate action string is compiled", title != 0)
                assertEquals(activity.getString(title), setup.titleText().toString())
                assertTrue(setup.performClick())
                assertEquals("lab", activity.openedPage)
            }
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { path ->
                val out = File(path, "ear-playback").apply { mkdirs() }
                val file = File(out, "$name.png")
                assertFalse("Keep render evidence immutable", file.exists())
                val bitmap = Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888)
                card.draw(Canvas(bitmap))
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                bitmap.recycle()
            }
            api.ready = true
            HpControlBus.notifyChanged()
            assertEquals(View.GONE, setup.visibility)
            assertEquals("A host flag cannot make an old platform supported", unsupported,
                descendants(ear).filterIsInstance<TextView>()
                    .any { it.text.toString() == activity.getString(detail) })
            assertTrue("Readiness never changes the saved preference", ear.createAccessibilityNodeInfo().isChecked)
        } finally {
            controller.close()
            HpControlBus.attach(null)
            RuntimeEnvironment.setFontScale(1f)
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
