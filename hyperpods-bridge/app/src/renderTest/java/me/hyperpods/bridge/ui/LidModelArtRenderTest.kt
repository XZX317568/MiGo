package me.hyperpods.bridge.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import me.hyperpods.bridge.R
import me.hyperpods.bridge.widget.BatterySnapshotStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LidModelArtRenderTest {
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun supportedBudsUseTheirOwnOfficialPictureAndBatteryParts() {
        val base: Context = RuntimeEnvironment.getApplication()
        for (night in listOf(false, true)) {
            val context = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                uiMode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                fontScale = 1.8f
            })
            val gallery = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(if (night) 0xFF101014.toInt() else 0xFFF2F2F7.toInt())
            }
            for (number in listOf("A1523", "A3049", "A3063")) {
                val snap = BatterySnapshotStore.Snapshot(true, 0, 62, 81, "My AirPods", "", 1L,
                    modelNumber = number)
                val card = LidPopupWindow.build(context, snap)
                val nodes = descendants(card)
                val texts = nodes.filterIsInstance<TextView>().map { it.text.toString() }
                assertTrue(texts.contains("0%"))
                val images = nodes.filterIsInstance<ImageView>()
                assertEquals(1, images.size)
                assertTrue(texts.contains(context.getString(R.string.lid_popup_left)))
                assertTrue(texts.contains(context.getString(R.string.lid_popup_right)))
                assertTrue(texts.contains(context.getString(R.string.lid_popup_case)))
                assertTrue(texts.contains("62%"))
                assertTrue(texts.contains("81%"))
                gallery.addView(card)
            }
            val width = context.resources.displayMetrics.widthPixels
            gallery.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            gallery.layout(0, 0, width, gallery.measuredHeight)
            for (text in descendants(gallery).filterIsInstance<TextView>()) {
                assertFalse("text clipped: ${text.text}", text.layout?.let {
                    (0 until it.lineCount).any { line -> it.getEllipsisCount(line) > 0 }
                } ?: false)
            }
            val dir = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: continue
            val file = File(dir, "lid-models-${if (night) "dark" else "light"}.png")
            file.parentFile!!.mkdirs(); assertFalse(file.exists())
            val bitmap = Bitmap.createBitmap(width, gallery.measuredHeight, Bitmap.Config.ARGB_8888)
            try { gallery.draw(Canvas(bitmap)); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            finally { bitmap.recycle() }
        }
    }
}
