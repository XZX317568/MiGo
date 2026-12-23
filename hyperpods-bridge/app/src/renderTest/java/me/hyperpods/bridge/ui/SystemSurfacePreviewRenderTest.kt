package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SystemSurfacePreviewRenderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun prepare() {
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, "aabbccddeeff0011")
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
    }
    @After fun reset() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun chineseLight() = render("light", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun chineseDark() = render("dark", 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun englishLight() = render("english", 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun englishDark() = render("english-dark", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun narrowLargeChinese() = render("chinese-large", 320, 1.8f)
    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun narrowLargeEnglish() = render("english-large", 320, 1.8f)

    private fun render(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        for ((kind, layout, image) in listOf(
            Triple("battery", R.layout.page_native_battery_preview, R.drawable.hp_native_battery_preview))) {
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            try {
                val scroll = activity.layoutInflater.inflate(layout, null) as NestedScrollView
                val frame = FrameLayout(activity).apply { addView(scroll, FrameLayout.LayoutParams(-1, -1)) }
                activity.setContentView(frame)
                val preview = scroll.findViewById<SystemSurfacePreviewView>(R.id.systemSurfacePreviewView)
                val height = if (width == 320) 640 else 800
                frame.measure(exact(width), exact(height))
                frame.layout(0, 0, width, height)
                assertFits(preview)
                val picture: View = if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) {
                    val illustration = preview.findViewWithTag<PublicPreviewIllustration>("public-preview-illustration")
                    assertNotNull("Public build has an original official-widget diagram", illustration)
                    assertTrue(illustration.width > 0 && illustration.height > 0)
                    assertTrue(illustration.contentDescription.contains("86%"))
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, illustration.importantForAccessibility)
                    val labels = descendants(illustration).filterIsInstance<TextView>().map { it.text.toString() }
                    assertTrue(labels.containsAll(listOf("86%", "84%", "72%", "68%")))
                    assertTrue(labels.contains(activity.getString(R.string.public_preview_battery_samples)))
                    assertTrue(descendants(preview).filterIsInstance<ImageView>().isEmpty())
                    illustration
                } else {
                    val bitmapPicture = preview.findViewWithTag<ImageView>("surface-preview-picture")
                    assertNotNull(bitmapPicture.drawable)
                    assertTrue(bitmapPicture.contentDescription.contains("86%"))
                    assertEquals(1, descendants(preview).filterIsInstance<ImageView>().size)
                    val value = TypedValue()
                    activity.resources.getValue(image, value, true)
                    assertEquals(name.startsWith("english"), value.string.toString().contains("drawable-en"))
                    assertEquals(name.contains("dark"), value.string.toString().contains("night"))
                    val bitmap = (bitmapPicture.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                    assertEquals(bitmapPicture.width.toFloat() / bitmap.width,
                        bitmapPicture.height.toFloat() / bitmap.height, .002f)
                    bitmapPicture
                }
                assertFalse(descendants(picture).any { it.isClickable || it.isFocusable })
                assertEquals(1, descendants(preview).count { it.isClickable })
                assertFalse(descendants(preview).any { it is IosSegmented || it is IosAdaptiveStrengthControl })
                val before = listOf("entitlement", "hyperpods_settings").associateWith { app.getSharedPreferences(it, 0).all.toMap() }
                HpControlBus.attach(object : IAirPodsControl.Default() {
                    override fun setNoiseMode(mode: Int): Int = error("Static picture sent a mode command")
                    override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int = error("Static picture sent an intent")
                })
                assertFalse(picture.performClick())
                var requests = 0
                preview.onSupport = { requests++ }
                val cta = preview.findViewWithTag<Button>("preview-support")
                assertTrue(cta.performClick())
                assertEquals(1, requests)
                assertTrue(cta.height >= 48)
                assertEquals(before, listOf("entitlement", "hyperpods_settings").associateWith { app.getSharedPreferences(it, 0).all.toMap() })
                capture("$kind-$name-top", frame)
                capture("$kind-$name-full", preview)
                scroll.scrollTo(0, preview.height)
                val rect = Rect(0, 0, cta.width, cta.height)
                frame.offsetDescendantRectToMyCoords(cta, rect)
                assertTrue("Support action reachable: $kind $name $rect", rect.top >= 0 && rect.bottom <= frame.height)
                capture("$kind-$name-bottom", frame)
            } finally { controller.close() }
        }
    }

    /** 2026-11-13 B1b/D-16：磁贴取消，关于页两行入口（加组件 / 加磁贴）都不许再出现。 */
    @Test fun aboutPageHasNoWidgetPinningOrTileHelpEntry() {
        val controller = Robolectric.buildActivity(BluetoothPreviewRenderTest.PreviewActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("about")
            settle()
            val root = activity.findViewById<View>(R.id.appRoot)
            root.measure(exact(400), exact(800))
            root.layout(0, 0, 400, 800)
            assertFits(root)
            val labels = descendants(root).filterIsInstance<TextView>().map { it.text.toString() }
            assertFalse(labels.contains(activity.getString(R.string.row_add_widget)))
            // 磁贴帮助行的文案与布局已随磁贴一起退役（B1b/D-16），这里不再引用已删除的资源；
            // 「那一行会不会被加回来」由 OfficialWidgetOnlyTest 钉住。
            capture("about-no-app-widget", root)
        } finally { controller.close() }
    }

    @Test fun previewSurvivesRecreation() {
        val controller = Robolectric.buildActivity(BluetoothPreviewRenderTest.PreviewActivity::class.java).setup()
        try {
            controller.get().openPage("native_battery_preview")
            settle()
            controller.recreate()
            settle()
            assertNotNull(controller.get().findViewById<SystemSurfacePreviewView>(R.id.systemSurfacePreviewView))
        } finally { controller.close() }
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
    private fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
    private fun assertFits(root: View) {
        for (view in descendants(root).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
            val layout = view.layout
            assertNotNull("Laid out: ${view.text}", layout)
            assertEquals(view.text.length, layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertEquals(0, layout.getEllipsisCount(line))
                assertTrue("Width: ${view.text}", layout.getLineMax(line) <= view.width - view.compoundPaddingLeft - view.compoundPaddingRight + 1f)
            }
            assertTrue("Height: ${view.text}", layout.height <= view.height - view.compoundPaddingTop - view.compoundPaddingBottom)
        }
    }
    private fun capture(name: String, view: View) {
        val directory = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
        val file = File(directory, "$name.png")
        assertFalse("Do not overwrite evidence", file.exists())
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
