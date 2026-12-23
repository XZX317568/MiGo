package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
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
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BluetoothPreviewRenderTest {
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

    @Test fun lightPreview() = render("light", 400, 1f)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkPreview() = render("dark", 400, 1f)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun englishPreview() = render("english", 400, 1f)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun englishDarkPreview() = render("english-dark", 400, 1f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun narrowLargeChinese() = render("chinese-large", 320, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun narrowLargeEnglish() = render("english-large", 320, 1.8f)

    private fun render(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        try {
            val scroll = activity.layoutInflater.inflate(R.layout.page_bluetooth_preview, null) as NestedScrollView
            val frame = FrameLayout(activity).apply {
                addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            activity.setContentView(frame)
            val preview = scroll.findViewById<BluetoothPreviewView>(R.id.bluetoothPreviewView)
            val height = if (width == 320) 640 else 800
            fun layout() {
                frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                frame.layout(0, 0, width, height)
            }
            layout()
            assertFits(preview)
            val picture: View = if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) {
                val illustration = preview.findViewWithTag<PublicPreviewIllustration>("public-preview-illustration")
                assertNotNull("Public build has an original illustration", illustration)
                assertTrue(illustration.width > 0 && illustration.height > 0)
                assertTrue(illustration.contentDescription.contains("86%"))
                assertTrue(illustration.contentDescription.contains("65%"))
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, illustration.importantForAccessibility)
                val labels = descendants(illustration).filterIsInstance<TextView>().map { it.text.toString() }
                assertTrue(labels.containsAll(listOf("86%", "84%", "72%")))
                assertTrue(labels.contains(activity.getString(R.string.public_preview_adaptive_strength)))
                assertTrue(labels.contains("0 · ${activity.getString(R.string.slider_label_ambient)}"))
                assertTrue(labels.contains("100 · ${activity.getString(R.string.slider_label_noise_control)}"))
                assertTrue("Public preview does not load a substituted picture", descendants(preview).filterIsInstance<ImageView>().isEmpty())
                illustration
            } else {
                val bitmapPicture = preview.findViewWithTag<ImageView>("preview-picture")
                assertNotNull(bitmapPicture.drawable)
                assertTrue(bitmapPicture.adjustViewBounds)
                assertTrue(bitmapPicture.contentDescription.contains("86%"))
                assertEquals("Only the existing static control preview is shown",
                    listOf(bitmapPicture), descendants(preview).filterIsInstance<ImageView>())
                val resource = android.util.TypedValue()
                preview.resources.getValue(R.drawable.hp_bluetooth_preview, resource, true)
                val resourcePath = resource.string.toString()
                assertEquals("Localized picture", name.startsWith("english"), resourcePath.contains("drawable-en"))
                assertEquals("Picture follows appearance", name.contains("dark"), resourcePath.contains("night"))
                val bitmap = (bitmapPicture.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                assertEquals("Keep the whole picture at its natural aspect ratio",
                    bitmapPicture.width.toFloat() / bitmap.width, bitmapPicture.height.toFloat() / bitmap.height, .002f)
                bitmapPicture
            }
            assertFalse(descendants(picture).any { it.isClickable || it.isFocusable })
            assertEquals(1, descendants(preview).count { it.isClickable })
            assertFalse(descendants(preview).any { it is IosSegmented || it is IosAdaptiveStrengthControl })
            capture("preview-$name-top", frame)
            capture("preview-$name-full", preview)
            val preferenceNames = listOf("entitlement", "hyperpods_settings")
            val sharedPreferencesBefore = preferenceNames.associateWith { app.getSharedPreferences(it, 0).all.toMap() }
            // Touching the picture is inert, even if a real device source is attached.
            val control = object : IAirPodsControl.Default() {
                override fun setNoiseMode(mode: Int): Int = error("Preview sent a device command")
                override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int = error("Preview sent a device intent")
            }
            HpControlBus.attach(control)
            assertFalse(picture.performClick())
            var supportRequests = 0
            preview.onSupport = { supportRequests++ }
            val cta = preview.findViewWithTag<Button>("preview-support")
            assertTrue(cta.performClick())
            assertEquals(1, supportRequests)
            assertTrue(cta.height >= 48)
            assertEquals(sharedPreferencesBefore, preferenceNames.associateWith { app.getSharedPreferences(it, 0).all.toMap() })
            scroll.scrollTo(0, preview.height)
            // The public English page fits this viewport; longer pages must still reach their bottom.
            assertEquals("Scroll reaches the content bottom without moving content that already fits",
                (preview.height - scroll.height).coerceAtLeast(0), scroll.scrollY)
            val visibleAction = Rect(0, 0, cta.width, cta.height)
            frame.offsetDescendantRectToMyCoords(cta, visibleAction)
            assertTrue("entire support action is reachable: $visibleAction", visibleAction.top >= 0 && visibleAction.bottom <= frame.height)
            capture("preview-$name-bottom", frame)
        } finally { controller.close() }
    }

    class PreviewActivity : MainActivity() {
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
            override fun setNoiseMode(mode: Int): Int = error("Preview must not control AirPods")
            override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int = error("Preview must not control AirPods")
        }
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)

    private fun captureChrome(name: String, activity: Activity) {
        val root = activity.findViewById<View>(R.id.appRoot)
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 800)
        assertFits(root)
        capture(name, root)
    }

    private fun assertFits(root: View) {
        for (text in descendants(root).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
            assertFalse(Regex("诚信|honou?r[- ](?:system|support|payment|based)", RegexOption.IGNORE_CASE).containsMatchIn(text.text))
            val layout = text.layout
            assertNotNull("Text must be laid out: ${text.text}", layout)
            assertEquals("No truncation: ${text.text}", text.text.length, layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertEquals(0, layout.getEllipsisCount(line))
                assertTrue("Text width: ${text.text}", layout.getLineMax(line) <= text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
            }
            assertTrue("Text height: ${text.text}", layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
        }
    }

    private fun capture(name: String, view: View) {
        val directory = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
        val file = File(directory, "$name.png")
        assertFalse("Do not overwrite evidence: $file", file.exists())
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
