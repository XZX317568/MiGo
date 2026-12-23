package me.hyperpods.bridge.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.PeerIslandPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PeerIslandToggleRenderTest {
    @After fun cleanup() { HpControlBus.attach(null); RuntimeEnvironment.setFontScale(1f) }

    @Test fun light() = render(400, 1f, "light")
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun dark() = render(400, 1f, "dark")
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-mdpi")
    fun narrowLargeText() = render(320, 1.8f, "narrow-large")
    @Test @Config(qualifiers = "en-w320dp-h640dp-notnight-mdpi")
    fun englishLargeText() = render(320, 1.8f, "english-large")

    private fun render(width: Int, scale: Float, name: String) {
        HpControlBus.attach(null)
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        val prefs = activity.getSharedPreferences("hyperpods_session", 0)
        prefs.edit().putBoolean("lid_popup_enabled", false).putBoolean("lid_island_enabled", true)
            .putBoolean("multi_device", true).putBoolean("automatic_audio_return", false).commit()
        val before = prefs.all
        fun inflate(): View {
            val page = activity.layoutInflater.inflate(R.layout.page_presentation, null)
            page.setBackgroundColor(activity.getColor(R.color.hp_grouped_bg))
            activity.setContentView(page)
            page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(if (width == 320) 640 else 800, View.MeasureSpec.EXACTLY))
            page.layout(0, 0, page.measuredWidth, page.measuredHeight)
            return page
        }
        fun row(page: View) = descendants(page).filterIsInstance<IosRow>()
            .single { it.rowFeatureName() == PeerIslandPreferences.FEATURE_ID }
        fun toggle(row: View) = descendants(row).filterIsInstance<IosSwitch>().single()
        try {
            val page = inflate()
            val row = row(page)
            val toggle = toggle(row)
            assertTrue(row.isShown && row.isEnabled && toggle.isEnabled && toggle.isChecked)
            assertTrue("row supplies a 48dp touch target", row.height >= 48)
            val texts = descendants(row).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }
            assertTrue(texts.any { it.text.toString() == activity.getString(R.string.row_peer_island) })
            assertTrue(texts.any { it.text.toString() == activity.getString(R.string.row_peer_island_sub) })
            for (text in texts) {
                val layout = requireNotNull(text.layout)
                for (line in 0 until layout.lineCount) {
                    assertEquals(0, layout.getEllipsisCount(line))
                    assertTrue(layout.getLineMax(line) <= text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1)
                }
                assertTrue(layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            }
            val output = File(System.getenv("HP_RENDER_EVIDENCE_DIR")
                ?: "build/render-evidence/PeerIslandToggleRenderTest", "$name/presentation-page.png")
            output.parentFile.mkdirs()
            val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
            page.draw(Canvas(bitmap))
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()

            assertTrue(toggle.performClick())
            assertFalse(PeerIslandPreferences.enabled(activity))
            assertEquals(before + (PeerIslandPreferences.FEATURE_ID to false), prefs.all)
            assertFalse(toggle(row(inflate())).isChecked)
            assertTrue(toggle(row(inflate())).performClick())
            assertTrue(PeerIslandPreferences.enabled(activity))
            assertNull("local switch cannot start an audio service", shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        } finally { controller.close() }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
}
