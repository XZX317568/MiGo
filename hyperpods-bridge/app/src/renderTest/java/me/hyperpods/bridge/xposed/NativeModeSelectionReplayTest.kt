package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.IosSegmented
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Resource-boundary fixture: host views deliberately never update their selected artwork. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeModeSelectionReplayTest {
    private class HostResources(val base: Resources) : Resources(base.assets, base.displayMetrics, base.configuration) {
        var missing = false
        val names = listOf("closeanc_off", "closeanc_on", "openanc_off", "openanc_on", "transparent_off", "transparent_on")
        val requests = mutableListOf<String>()
        override fun getIdentifier(name: String, type: String?, pkg: String?): Int {
            if (name in names && type == "drawable") return if (missing) 0 else 0x7e010000 + names.indexOf(name)
            return base.getIdentifier(name, type, pkg)
        }
        override fun getDrawable(id: Int, theme: Theme?): Drawable {
            val index = id - 0x7e010000
            if (index in names.indices) {
                val name = names[index]
                requests.add(name)
                return ColorDrawable(if (name.endsWith("_on")) BLUE else GRAY)
            }
            return base.getDrawable(id, theme)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun staleNativeImagesCannotLeaveTwoSelectedModesInLight() = replay(false)

    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun staleNativeImagesCannotLeaveTwoSelectedModesInDark() = replay(true)

    @Test fun unavailableResourceClearsThePreviousSelectedImage() = replay(false, missingAfterSelection = true)

    @Test fun previewHostUsesDistinctModeGlyphsRatherThanSystemToolsOrSolidTiles() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        for (night in listOf(false, true)) for (state in listOf("on", "off")) {
            val masks = listOf("openanc", "closeanc", "transparent").map { stem ->
                val drawable = requireNotNull(NativeModeDrawables.loadHost(app, "${stem}_$state", night))
                val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, 64, 64)
                drawable.draw(Canvas(bitmap))
                val mask = (0 until 64 * 64).filter { pixel ->
                    android.graphics.Color.alpha(bitmap.getPixel(pixel % 64, pixel / 64)) > 0
                }
                bitmap.recycle()
                assertTrue("$stem must be legible with a clear background", mask.size in 1 until 64 * 64 / 2)
                mask
            }
            assertEquals("each mode needs its own shape: night=$night, state=$state", 3, masks.distinct().size)
        }
    }

    @Test fun effectiveNightModeWinsOverStalePluginConfiguration() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = owner.get()
        try {
            for (night in listOf(true, false)) {
                val stale = if (night) Configuration.UI_MODE_NIGHT_NO else Configuration.UI_MODE_NIGHT_YES
                val config = Configuration(activity.resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or stale
                }
                val resources = Resources(activity.assets, activity.resources.displayMetrics, config)
                val host = object : ContextWrapper(activity) { override fun getResources() = resources }
                (activity.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).setNightMode(
                    if (night) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
                val drawable = NativeModeDrawables.loadHost(host, "openanc_on")!!
                val expected = ((if (night) 130 else 162) * resources.displayMetrics.density + 0.5f).toInt()
                assertEquals("load actual day/night vector despite stale plugin uiMode", expected, drawable.intrinsicWidth)
                assertEquals("do not rewrite host configuration", stale,
                    resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
            }
        } finally { owner.close() }
    }

    private fun replay(dark: Boolean, missingAfterSelection: Boolean = false) {
        val owner = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = owner.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        (activity.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).setNightMode(
            if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
        val resources = HostResources(activity.resources)
        val host = object : ContextWrapper(activity) {
            override fun getResources(): Resources = resources
            override fun getPackageName() = "test.host"
        }
        var current = NoiseMode.NOISE_CANCELLATION
        val snapshot = ControlUiSnapshot(1, 1, "A", true, 0,
            textValues = mapOf("model_number" to "A3049"), intValues = mapOf("adaptive_strength" to -1))
        val adapter = NativeAdaptiveStrength({ null }, { current }, { 1L to "A" }, { snapshot })
        try {
            val root = LinearLayout(activity)
            val native = LinearLayout(host)
            for (id in labels.values) native.addView(LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                // All native icons remain blue, including after an adaptive selection.
                addView(ImageView(host).apply { setImageDrawable(ColorDrawable(BLUE)) })
                addView(TextView(host).apply { setText(id) })
            })
            root.addView(native)
            assertTrue(adapter.mount(native) { current = it; true })
            activity.setContentView(root)
            val row = descendants(root).filterIsInstance<IosSegmented>().single()
            fun icon(mode: Int): ImageView {
                val cell = descendants(row).single { it.contentDescription?.toString() == activity.getString(labels.getValue(mode)) }
                return descendants(cell).filterIsInstance<ImageView>().single()
            }
            fun checkMode(mode: Int) {
                current = mode
                adapter.refresh()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
                for (candidate in labels.keys) {
                    val view = icon(candidate)
                    assertNull(view.imageTintList)
                    val drawable = view.drawable ?: error("missing icon $candidate")
                    val pixels = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                    drawable.setBounds(0, 0, 80, 80); drawable.draw(Canvas(pixels))
                    val colored = (0 until 80).sumOf { x -> (0 until 80).count { y ->
                        val c = pixels.getPixel(x, y)
                        android.graphics.Color.blue(c) > android.graphics.Color.red(c) + 45 && android.graphics.Color.alpha(c) > 100
                    } }
                    pixels.recycle()
                    assertEquals("mode=$mode icon=$candidate retains stale highlight", candidate == mode, colored > 0)
                    val cell = view.parent as View
                    assertEquals(candidate == mode, cell.isSelected)
                }
            }
            checkMode(NoiseMode.NOISE_CANCELLATION)
            if (missingAfterSelection) {
                resources.missing = true
                current = NoiseMode.ADAPTIVE
                adapter.refresh()
                assertNull("missing off artwork must not retain blue ANC", icon(NoiseMode.NOISE_CANCELLATION).drawable)
            } else {
                for (mode in listOf(NoiseMode.ADAPTIVE, NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE,
                    NoiseMode.OFF, NoiseMode.NOISE_CANCELLATION, -1, NoiseMode.ADAPTIVE)) checkMode(mode)
                assertTrue("host merged resources must be used", "openanc_off" in resources.requests)
            }
        } finally { adapter.release(); owner.close() }
    }

    private fun descendants(v: View): List<View> = listOf(v) + if (v is ViewGroup)
        (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()

    companion object {
        private val BLUE = 0xFF0073DD.toInt()
        private val GRAY = 0xFF888888.toInt()
        private val labels = linkedMapOf(NoiseMode.OFF to R.string.mode_off,
            NoiseMode.TRANSPARENCY to R.string.mode_transparency,
            NoiseMode.ADAPTIVE to R.string.mode_adaptive,
            NoiseMode.NOISE_CANCELLATION to R.string.mode_anc)
    }
}
