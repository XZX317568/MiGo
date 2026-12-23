package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.io.File
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Offline export using the production Settings widget, not a hand-drawn slider.
 * HP_BT_ARTWORK_DIR must be a new directory. The app ships inert localized PNGs only.
 * No third-party device artwork is loaded or embedded in either exported picture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h1000dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BluetoothPreviewArtworkTest {
    @Test fun chineseLight() = export("drawable-xxhdpi")

    @Test @Config(qualifiers = "zh-rCN-w400dp-h1000dp-night-xxhdpi")
    fun chineseDark() = export("drawable-night-xxhdpi")

    @Test @Config(qualifiers = "en-rUS-w400dp-h1000dp-xxhdpi")
    fun englishLight() = export("drawable-en-xxhdpi")

    @Test @Config(qualifiers = "en-rUS-w400dp-h1000dp-night-xxhdpi")
    fun englishDark() = export("drawable-en-night-xxhdpi")

    private fun export(folder: String) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (density * value + .5f).toInt()
        fun color(res: Int) = ContextCompat.getColor(activity, res)
        fun space(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
        fun label(value: CharSequence, size: Float = 16f, secondary: Boolean = false) = TextView(activity).apply {
            text = value
            textSize = size
            includeFontPadding = false
            setTextColor(color(if (secondary) R.color.hp_bt_preview_secondary else R.color.hp_label))
        }
        fun card(emphasized: Boolean = false) = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(color(R.color.hp_bt_preview_card))
                if (emphasized) setStroke(dp(1), color(R.color.hp_support_outline))
            }
        }
        fun source(selected: Int) = object : ListeningRowSource, AdaptiveStrengthSource {
            override val strength: AdaptiveStrengthSource = this
            override fun state() = ListeningRowState(true, true, true, selected)
            override fun select(mode: Int): Boolean = error("Static artwork must not select a mode")
            override fun active() = selected == NoiseMode.ADAPTIVE
            override fun value() = 65
            override fun session() = 1L to "static-artwork"
            override fun write(value: Int): Int = error("Static artwork must not write strength")
        }
        fun modes(selected: Int) = IosSegmented(activity).apply {
            useHostAppearance(object : ListeningRowAppearance {
                override fun icon(mode: Int, selected: Boolean): Drawable {
                    val glyph = ContextCompat.getDrawable(activity, when (mode) {
                        NoiseMode.OFF -> R.drawable.ic_mode_off
                        NoiseMode.TRANSPARENCY -> R.drawable.hp_ios_mode_transparency
                        NoiseMode.NOISE_CANCELLATION -> R.drawable.hp_ios_mode_anc
                        else -> R.drawable.hp_ios_mode_adaptive
                    })!!.mutate().apply {
                        setTint(color(R.color.hp_bt_preview_secondary))
                    }
                    val disc = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color(R.color.hp_bt_preview_circle))
                    }
                    // The host seam clears ImageView tint; bake the neutral glyph first.
                    val icon = Bitmap.createBitmap(dp(24), dp(24), Bitmap.Config.ARGB_8888)
                    glyph.setBounds(0, 0, icon.width, icon.height)
                    glyph.draw(Canvas(icon))
                    return LayerDrawable(arrayOf(disc, BitmapDrawable(activity.resources, icon))).apply {
                        setLayerInset(1, dp(12), dp(12), dp(12), dp(12))
                    }
                }
                override fun labelColor(selected: Boolean) = color(
                    if (selected) R.color.hp_bt_preview_blue else R.color.hp_label)
                override val textSize = 13f * density
                override val typeface = Typeface.DEFAULT
            })
            useExternalSource(source(selected))
        }
        try {
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(color(R.color.hp_bt_preview_bg))
            }
            val environment = card().apply { setPadding(dp(20), dp(18), dp(20), dp(18)) }
            environment.addView(label(activity.getString(R.string.bt_preview_device), 19f).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }, space())
            val batteries = LinearLayout(activity)
            for ((name, value) in listOf(R.string.app_battery_left to 86,
                R.string.app_battery_right to 84, R.string.app_battery_case to 72)) {
                batteries.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(activity.getString(name), 13f, true), space())
                    addView(label("$value%", 17f), space(4))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            environment.addView(batteries, space(16))
            root.addView(environment, space())

            root.addView(label(activity.getString(R.string.bt_preview_before), 13f, true), space(22))
            val before = modes(NoiseMode.TRANSPARENCY)
            root.addView(card().apply {
                setPadding(dp(12), dp(16), dp(12), 0)
                addView(before, space())
            }, space(10))

            root.addView(label(activity.getString(R.string.bt_preview_after), 15f).apply {
                setTextColor(color(R.color.hp_bt_preview_blue))
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }, space(24))
            val after = modes(NoiseMode.ADAPTIVE)
            val expanded = card(emphasized = true).apply {
                setPadding(dp(12), dp(22), dp(12), dp(6))
                addView(after, space())
            }
            root.addView(expanded, space(12))

            val directory = card()
            val items = listOf(R.string.row_audio_routing, R.string.row_controls_gestures)
            for ((index, title) in items.withIndex()) {
                val line = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(16), dp(20), dp(16))
                }
                line.addView(label(activity.getString(title), 15f), LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(label("›", 22f, true), LinearLayout.LayoutParams(dp(16), -2))
                directory.addView(line, space())
                if (index < items.lastIndex) directory.addView(View(activity).apply {
                    setBackgroundColor(color(R.color.hp_bt_preview_circle))
                }, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(20); marginEnd = dp(20) })
            }
            root.addView(directory, space(22))
            val frame = FrameLayout(activity).apply { addView(root, FrameLayout.LayoutParams(-1, -2)) }
            activity.setContentView(frame)
            val width = dp(400)
            fun layout() {
                // Full artwork height is content-defined; a fixed frame would zero out
                // every child that lands past its bottom edge.
                frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                frame.layout(0, 0, width, frame.measuredHeight)
            }
            layout()
            before.refresh()
            after.refresh()
            layout()
            val editor = descendants(after).filterIsInstance<IosAdaptiveStrengthControl>().single()
            assertTrue("Show the actual in-icon slider", editor.isShown)
            assertEquals(65, editor.progress)
            assertTrue("Adaptive expands into a capsule", editor.width > editor.height * 2)
            val off = activity.getString(R.string.mode_off)
            val offAfter = descendants(after).first { it.contentDescription == off }
            assertEquals(View.INVISIBLE, offAfter.visibility)
            assertFalse(offAfter.isClickable)
            assertTrue("Normal row still has four choices", descendants(before).first { it.contentDescription == off }.isShown)
            assertFalse(descendants(before).filterIsInstance<IosAdaptiveStrengthControl>().single().isShown)
            for (text in descendants(root).filterIsInstance<TextView>().filter { it.isShown }) {
                assertEquals("No clipped text: ${text.text}", text.text.length,
                    text.layout.getLineEnd(text.layout.lineCount - 1))
                assertTrue("No vertical clip: '${text.text}' layout=${text.layout.height} " +
                    "view=${text.height} pads=${text.compoundPaddingTop}/${text.compoundPaddingBottom}",
                    text.layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            }
            System.getenv("HP_BT_ARTWORK_DIR")?.let { output ->
                fun save(name: String, view: View) {
                    val target = File(output, "$folder/$name.png")
                    assertFalse("Never overwrite exported artwork", target.exists())
                    val parent = requireNotNull(target.parentFile)
                    assertTrue(parent.mkdirs() || parent.isDirectory)
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(bitmap))
                        target.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { bitmap.recycle() }
                }
                save("hp_bluetooth_preview", root)
                save("hp_adaptive_preview", expanded)
            }
        } finally { controller.close() }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
