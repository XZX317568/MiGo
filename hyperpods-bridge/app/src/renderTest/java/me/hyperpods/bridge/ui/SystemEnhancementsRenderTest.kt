package me.hyperpods.bridge.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.SystemEnhancementPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SystemEnhancementsRenderTest {
    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "aabbccddeeff0011")
        SystemEnhancementPreferences.setPaused(context, false)
    }

    @After fun resetBus() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        RuntimeEnvironment.setFontScale(1f)
        SystemEnhancementPreferences.setPaused(RuntimeEnvironment.getApplication(), false)
    }

    class CatalogActivity : MainActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun requestAppState(requestId: String) = Unit
        override fun previewControl(): IAirPodsControl = object : IAirPodsControl.Default() {
            override fun isConnected() = false
            override fun getLinkState() = 2
            override fun getDeviceName() = ""
            override fun getModelNumber() = ""
            override fun getModelName() = ""
            override fun getFirmwareVersion() = ""
            override fun getSerialNumber() = ""
            override fun getStatusMessage() = ""
            override fun getConnectedDeviceAddress() = ""
        }
    }

    @Test fun lightPageRendersAndScrolls() = render(400, 1f)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkPageRendersAndScrolls() = render(400, 1f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun smallScreenLargeTextDoesNotClip() = render(320, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun englishPageRenders() = render(400, 1f)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun englishDarkPageRenders() = render(400, 1f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun smallScreenLargeEnglishTextDoesNotClip() = render(320, 1.8f)

    @Test fun pauseAndResumeToggleUpdatesRuntimeState() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            val action = page.findViewWithTag<Button>("enhancement-pause-action")
            assertEquals(activity.getString(R.string.enhancement_pause_action), action.text)
            assertTrue(action.performClick())
            assertTrue(SystemEnhancementPreferences.paused(activity))
            assertEquals(activity.getString(R.string.enhanced_setup_paused),
                page.findViewWithTag<TextView>("setup-multi_device-state").text.toString())
            assertEquals(activity.getString(R.string.enhancement_resume_action), action.text)
            assertTrue(action.performClick())
            assertFalse(SystemEnhancementPreferences.paused(activity))
            assertEquals(activity.getString(R.string.enhancement_pause_action), action.text)
        } finally { controller.close() }
    }

    private fun render(width: Int, fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val catalog = SystemEnhancementsView(activity)
            val scroll = NestedScrollView(activity).apply { addView(catalog) }
            val frame = FrameLayout(activity).apply { addView(scroll) }
            activity.setContentView(frame)
            val height = if (width <= 320) 640 else 800
            frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            frame.layout(0, 0, width, height)
            assertTrue(catalog.findViewWithTag<View>("enhancement-runtime").isShown)
            assertTrue(catalog.findViewWithTag<Button>("enhancement-pause-action").isShown)
            assertTrue(catalog.findViewWithTag<Button>("enhancement-compatibility-check").isShown)
            assertFalse(catalog.findViewWithTag<View>("enhancement-technical-details").isShown)
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { dir ->
                val config = activity.resources.configuration
                val name = "enhancements-${config.locales[0].language}-$width-${config.uiMode}.png"
                val file = File(dir, name)
                file.parentFile?.mkdirs()
                assertFalse(file.exists())
                val bitmap = Bitmap.createBitmap(catalog.width, catalog.height, Bitmap.Config.ARGB_8888)
                try {
                    catalog.draw(Canvas(bitmap))
                    file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
            assertNull(catalog.findViewWithTag<View>("activation-honor"))
            assertNull(catalog.findViewWithTag<View>("activation-code-input"))
            for (view in descendants(catalog).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
                val layout = view.layout
                assertNotNull("Laid out: ${view.text}", layout)
                assertEquals(view.text.length, layout.getLineEnd(layout.lineCount - 1))
                for (line in 0 until layout.lineCount) {
                    assertEquals(0, layout.getEllipsisCount(line))
                }
            }
        } finally { controller.close() }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
}
