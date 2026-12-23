package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.widget.FrameLayout
import java.io.File
import me.hyperpods.bridge.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Static layout illustrations, not system screenshots or replacement widgets.
 * Official 2x2 geometry: 440-square canvas, 160 rings, 40 padding, 12 stroke,
 * 110 icons, matching the inspected native MAML. No AppWidget provider is used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h900dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SystemSurfaceArtworkTest {
    @Test fun chineseLight() = export("drawable-xxhdpi", false)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h900dp-night-xxhdpi")
    fun chineseDark() = export("drawable-night-xxhdpi", true)
    @Test @Config(qualifiers = "en-rUS-w400dp-h900dp-xxhdpi")
    fun englishLight() = export("drawable-en-xxhdpi", false)
    @Test @Config(qualifiers = "en-rUS-w400dp-h900dp-night-xxhdpi")
    fun englishDark() = export("drawable-en-night-xxhdpi", true)

    private fun export(folder: String, dark: Boolean) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + .5f).toInt()
        fun icon(name: String): Bitmap {
            val asset = "widgetpatch/$name${if (dark) "_dark" else ""}.webp"
            return if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) {
                val bytes = me.hyperpods.bridge.service.PublicWidgetLabels.render(asset)
                requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            } else activity.assets.open(asset).use { requireNotNull(BitmapFactory.decodeStream(it)) }
        }

        val glyphs = listOf(icon("hp_bud_left"), icon("hp_bud_right"), icon("hp_case"))
        try {
            val widget = object : View(activity) {
                override fun onDraw(canvas: Canvas) {
                    super.onDraw(canvas)
                    canvas.save()
                    canvas.scale(width / 400f, height / 380f)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                    // Original, abstract backdrop. No launcher wallpaper or screenshot is embedded.
                    paint.shader = LinearGradient(0f, 0f, 400f, 380f,
                        if (dark) intArrayOf(0xFF263633.toInt(), 0xFF192A30.toInt())
                        else intArrayOf(0xFFE4EBE4.toInt(), 0xFFD3E1EA.toInt()), null, Shader.TileMode.CLAMP)
                    canvas.drawRect(0f, 0f, 400f, 380f, paint)
                    paint.shader = null
                    paint.color = if (dark) 0xFF242424.toInt() else 0xFFF7F7F7.toInt()
                    canvas.drawRoundRect(52f, 42f, 348f, 338f, 32f, 32f, paint)
                    canvas.translate(52f, 42f)
                    canvas.scale(296f / 440f, 296f / 440f)
                    val centers = listOf(120f to 120f, 320f to 120f, 120f to 320f, 320f to 320f)
                    val batteries = listOf(86, 84, 72, 68)
                    for ((index, point) in centers.withIndex()) {
                        val (x, y) = point
                        val ring = RectF(x - 80f, y - 80f, x + 80f, y + 80f)
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 12f
                        paint.strokeCap = Paint.Cap.ROUND
                        paint.color = if (dark) 0x1FFFFFFF else 0x14000000
                        canvas.drawArc(ring, -90f, 360f, false, paint)
                        paint.color = 0xFF29C84B.toInt()
                        canvas.drawArc(ring, -90f, 3.6f * batteries[index], false, paint)
                        paint.style = Paint.Style.FILL
                        if (index < 3) canvas.drawBitmap(glyphs[index], null,
                            RectF(x - 55f, y - 55f, x + 55f, y + 55f), paint)
                        else {
                            // Neutral phone outline, not a copied system bitmap.
                            paint.color = if (dark) 0xFFF6F6F8.toInt() else 0xFF1C1C1E.toInt()
                            paint.style = Paint.Style.STROKE
                            paint.strokeWidth = 5f
                            canvas.drawRoundRect(x - 22f, y - 35f, x + 22f, y + 35f, 6f, 6f, paint)
                            canvas.drawLine(x - 7f, y + 25f, x + 7f, y + 25f, paint)
                            paint.style = Paint.Style.FILL
                        }
                    }
                    canvas.restore()
                }
            }
            val widgetFrame = FrameLayout(activity).apply { addView(widget, FrameLayout.LayoutParams(-1, -1)) }
            activity.setContentView(widgetFrame)
            widgetFrame.measure(exact(dp(400)), exact(dp(380)))
            widgetFrame.layout(0, 0, dp(400), dp(380))
            save(folder, "hp_native_battery_preview", widgetFrame)


        } finally {
            glyphs.forEach { it.recycle() }
            controller.close()
        }
    }

    private fun save(folder: String, name: String, view: View) {
        val output = System.getenv("HP_SURFACE_ARTWORK_DIR") ?: return
        val target = File(output, "$folder/$name.png")
        assertFalse("Do not overwrite artwork", target.exists())
        target.parentFile!!.let { assertTrue(it.mkdirs() || it.isDirectory) }
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            target.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
    private fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
}
