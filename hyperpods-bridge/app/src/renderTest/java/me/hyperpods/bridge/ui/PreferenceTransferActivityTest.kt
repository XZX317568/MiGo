package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import me.hyperpods.bridge.R
import me.hyperpods.bridge.preferences.*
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
import org.robolectric.annotation.LooperMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class PreferenceTransferActivityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val value = LocalPreferenceTransfer("test-1", PhonePreferences(false, true, true, true, true),
        HeadPreferences(true, false, false, 0, setOf("com.android.settings")),
        DevicePreferences(false, 0, 1, 4))
    @Before fun isolateApplicationFactory() {
        // Robolectric creates an Application per test; lifecycle 2.6.2 caches the first.
        resetAndroidViewModelFactory()
    }
    @After fun reset() {
        RuntimeEnvironment.setFontScale(1f)
        LocalPreferenceChanges.listener = null
        resetAndroidViewModelFactory()
    }
    private fun resetAndroidViewModelFactory() {
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("sInstance")
            .apply { isAccessible = true }.set(null, null)
    }
    private fun launch() = Robolectric.buildActivity(PreferenceTransferActivity::class.java).also {
        it.get().setTheme(R.style.Theme_HyperPodsBridge); it.setup()
    }
    private fun model(activity: PreferenceTransferActivity) = ViewModelProvider(activity)[PreferenceTransferModel::class.java]
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
    private fun button(activity: PreferenceTransferActivity, title: Int) =
        descendants(activity.findViewById(android.R.id.content)).filterIsInstance<Button>()
            .single { it.text == activity.getString(title) }
    /** Entry rows are clickable LinearLayouts, not Buttons; find them by title text's parent. */
    private fun entryRow(activity: PreferenceTransferActivity, title: Int): View {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val text = descendants(root).filterIsInstance<TextView>().single {
            it.text == activity.getString(title)
        }
        var row: View = text
        while (!row.isClickable && row.parent is View) row = row.parent as View
        assertTrue("no clickable row/button found for $title", row.isClickable)
        return row
    }
    private fun settle(model: PreferenceTransferModel) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!model.current.busy) return
            Thread.sleep(5)
        }
        fail("finite document operation did not finish")
    }

    @Test fun fileSelectionPreviewsThenOnlyTheConfirmButtonAppliesAndNeverStartsControl() {
        val controller = launch()
        try {
            val activity = controller.get()
            val model = model(activity)
            assertSame("fixture Application must be the Activity Application", app, activity.application)
            assertSame("ViewModel must use the same Application", app, model.getApplication<Application>())
            val prefs = activity.application.getSharedPreferences("head_gestures", 0)
            prefs.edit().putBoolean("enabled", true).commit()
            entryRow(activity, R.string.transfer_restore).performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
            val uri = Uri.parse("content://transfer-test/settings.json")
            shadowOf(app.contentResolver).registerInputStream(uri, LocalPreferenceCodec.encode(value).byteInputStream())
            activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri))
            settle(model)
            assertEquals(value, model.current.document)
            assertTrue(model.current.importing)
            val texts = descendants(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>()
            assertTrue("the automatic return row must be visible before confirming import",
                texts.any { it.text == activity.getString(R.string.audio_return_policy_title) } &&
                    texts.any { it.text == activity.getString(R.string.audio_return_automatic) })
            assertTrue("reading the file is not consent to import", prefs.getBoolean("enabled", false))
            assertNull(model.current.result)
            controller.recreate()
            val restored = controller.get()
            assertSame("recreation must retain the importing model", model, model(restored))
            assertEquals(value, model(restored).current.document)
            assertTrue(button(restored, R.string.transfer_apply).performClick())
            settle(model(restored))
            assertFalse("result=${model(restored).current}; head=${app.getSharedPreferences("head_gestures", 0).all}; " +
                "modelHead=${model.getApplication<Application>().getSharedPreferences("head_gestures", 0).all}",
                prefs.getBoolean("enabled", true))
            assertEquals(PreferenceWrite.SKIPPED, model(restored).current.result?.sections?.get(PreferenceSection.DEVICE))
            assertNull(shadowOf(app).nextStartedService)
            assertNull(shadowOf(restored).lastRequestedPermission)
        } finally { controller.close() }
    }

    @Test fun pickerCancellationAndSaveRecreationKeepThePreviewWithoutImporting() {
        val controller = launch()
        try {
            var activity = controller.get()
            val model = model(activity)
            entryRow(activity, R.string.transfer_export).performClick()
            settle(model)
            val preview = model.current.document
            entryRow(activity, R.string.transfer_restore).performClick()
            val open = shadowOf(activity).nextStartedActivityForResult
            activity.activityResultRegistry.dispatchResult(open.requestCode, Activity.RESULT_CANCELED, null)
            assertEquals(preview, model.current.document)
            button(activity, R.string.transfer_save).performClick()
            val create = shadowOf(activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, create.intent.action)
            val text = model.pendingSaveText
            assertNotNull(text)
            controller.recreate()
            activity = controller.get()
            assertEquals(text, model(activity).pendingSaveText)
            activity.activityResultRegistry.dispatchResult(create.requestCode, Activity.RESULT_CANCELED, null)
            assertNull(model(activity).pendingSaveText)
            assertNull(model(activity).current.result)
            assertTrue(app.getSharedPreferences("hyperpods_session", 0).all.isEmpty())
            assertNull(shadowOf(app).nextStartedService)
        } finally { controller.close() }
    }

    @Test fun invalidFileShowsAnErrorAndCannotOfferConfirm() {
        val controller = launch()
        try {
            val activity = controller.get()
            val uri = Uri.parse("content://transfer-test/broken.json")
            shadowOf(app.contentResolver).registerInputStream(uri, """{"version":999}""".byteInputStream())
            model(activity).load(uri)
            settle(model(activity))
            assertEquals(R.string.transfer_invalid, model(activity).current.message)
            assertNull(model(activity).current.document)
            assertFalse(descendants(activity.findViewById(android.R.id.content)).filterIsInstance<Button>()
                .any { it.text == activity.getString(R.string.transfer_apply) })
            assertTrue(app.getSharedPreferences("hyperpods_session", 0).all.isEmpty())
        } finally { controller.close() }
    }

    @Test fun chineseLight() = render("zh-light", 400, 1f)
    @Test fun initialEntryLight() = renderInitial("entry-zh-light", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun chineseDark() = render("zh-dark", 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun englishLight() = render("en-light", 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun englishDark() = render("en-dark", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun chineseNarrowLarge() = render("zh-narrow-large", 320, 1.8f)
    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun englishNarrowLarge() = render("en-narrow-large", 320, 1.8f)

    private fun render(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = launch()
        try {
            val activity = controller.get()
            val model = model(activity)
            (model.state as MutableLiveData).value = PreferenceTransferState(value, importing = true,
                device = PreferenceDevice("AA:BB:CC:DD:EE:10",
                    "AirPods Pro — a deliberately long headphone name"))
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val height = if (width == 320) 640 else 800
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            shadowOf(Looper.getMainLooper()).idle()
            val scroll = descendants(root).filterIsInstance<NestedScrollView>().single()
            val content = scroll.getChildAt(0)
            for (text in descendants(content).filterIsInstance<TextView>().filter { it.text.isNotBlank() }) {
                val layout = text.layout
                assertNotNull("missing text layout: ${text.text}", layout)
                assertEquals(text.text.length, layout.getLineEnd(layout.lineCount - 1))
                assertTrue("vertical clipping: ${text.text}", layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                for (line in 0 until layout.lineCount) {
                    assertEquals(0, layout.getEllipsisCount(line))
                    assertTrue("horizontal clipping: ${text.text}", layout.getLineMax(line) <=
                        text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1)
                }
            }
            for (button in descendants(content).filterIsInstance<Button>()) {
                assertTrue("touch height: ${button.text}", button.height >= 48)
                assertTrue("touch width: ${button.text}", button.width >= 48)
            }
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                for ((suffix, view) in listOf("screen" to root, "full" to content)) {
                    val output = File(directory, "transfer-$name-$suffix.png")
                    assertFalse(output.exists())
                    output.parentFile.mkdirs()
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(bitmap)
                        canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
                        view.draw(canvas)
                        output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { bitmap.recycle() }
                }
            }
        } finally { controller.close() }
    }

    /** 初始入口态：分组卡里两行彩色 IconTile 入口 + 范围脚注，无旧胶囊返回。 */
    private fun renderInitial(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = launch()
        try {
            val activity = controller.get()
            val model = model(activity)
            assertNull(model.current.document)
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val height = 800
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(entryRow(activity, R.string.transfer_export).isShown)
            assertTrue(entryRow(activity, R.string.transfer_restore).isShown)
            assertTrue("no legacy capsule back button on the page",
                descendants(root).filterIsInstance<Button>().none { it.text == activity.getString(R.string.support_back) })
            assertTrue("the nav bar title replaces the old in-page large title",
                descendants(root).filterIsInstance<TextView>()
                    .count { it.text == activity.getString(R.string.transfer_title) } == 1)
            val scroll = descendants(root).filterIsInstance<NestedScrollView>().single()
            val content = scroll.getChildAt(0)
            for (text in descendants(content).filterIsInstance<TextView>().filter { it.text.isNotBlank() }) {
                val layout = text.layout
                assertNotNull("missing text layout: ${text.text}", layout)
                for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
            }
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                val output = File(directory, "transfer-$name-screen.png")
                assertFalse(output.exists())
                output.parentFile.mkdirs()
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
                    root.draw(canvas)
                    output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
        } finally { controller.close() }
    }
}
