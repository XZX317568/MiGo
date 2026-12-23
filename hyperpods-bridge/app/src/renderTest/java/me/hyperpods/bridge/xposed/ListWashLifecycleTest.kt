package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.UiModeManager
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceManager
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Framework ViewGroup fixture deliberately is NOT the module's RecyclerView. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w360dp-h640dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListWashLifecycleTest {
    class HostFragment(val activity: Activity, val listView: ViewGroup) {
        val preferenceManager = PreferenceManager(activity)
        fun setPreferenceScreen(screen: Any) = Unit
    }

    private class Fixture {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get().apply {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat)
            title = "耳机设置"
        }
        val scroll = NestedScrollView(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
        }
        val protectedHeader = TextView(activity).apply {
            text = "通透       自适应       降噪"
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(ListWashPolicy.HEALTHY_CARD)
            foreground = ColorDrawable(0x43FFFFFF)
        }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val row = TextView(activity).apply {
            text = "音频与路径\n均衡器 · 入耳检测"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(20, 0, 20, 0)
            background = GradientDrawable().apply {
                setColor(ListWashPolicy.HEALTHY_CARD)
                cornerRadius = 20f
            }
        }
        val fragment: HostFragment
        val navigator: NativePreferenceNavigator
        init {
            val night = activity.resources.configuration.uiMode and 0x30 == 0x20
            (activity.getSystemService(android.content.Context.UI_MODE_SERVICE) as UiModeManager)
                .setNightMode(if (night) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
            list.addView(row, ViewGroup.LayoutParams(-1, 100))
            content.addView(protectedHeader, ViewGroup.LayoutParams(-1, 70))
            content.addView(list, ViewGroup.LayoutParams(-1, 200))
            scroll.addView(content)
            activity.setContentView(scroll)
            fragment = HostFragment(activity, list)
            val root = fragment.preferenceManager.createPreferenceScreen(activity)
            navigator = NativePreferenceNavigator(fragment, activity, root,
                Preference::class.java, PreferenceCategory::class.java, {}, {})
        }
        fun configure() = navigator.configure(emptyMap(), emptyMap(), 0, emptyMap(), emptyMap())
        fun drawPass() { list.viewTreeObserver.dispatchOnPreDraw() }
    }

    @Test fun firstHomeAndLateForegroundAreCleanedWithoutNavigationOrLayout() {
        val f = Fixture()
        f.list.foreground = ColorDrawable(0x43FFFFFF)
        val header = f.protectedHeader.foreground
        f.configure()
        assertNull(f.list.foreground)
        assertSame(header, f.protectedHeader.foreground)
        // Host adds a layer after configure; assigning foreground only invalidates the view.
        f.list.foreground = ColorDrawable(0x43FFFFFF)
        f.drawPass()
        assertNull(f.list.foreground)
        assertSame(header, f.protectedHeader.foreground)
        val healthy = f.row.background
        repeat(3) { f.drawPass() }
        assertSame("Healthy drawable must not be cloned per frame", healthy, f.row.background)
        f.navigator.close()
    }

    @Test fun lateBackgroundAndOverlayAreRemovedAndWashedRoundedCardIsRestored() {
        val f = Fixture()
        f.configure()
        f.list.background = ColorDrawable(0x43FFFFFF)
        f.list.overlay.add(ColorDrawable(0x43FFFFFF).apply { setBounds(0, 0, 360, 200) })
        val washed = GradientDrawable().apply { setColor(0xFF5E5E5E.toInt()); cornerRadius = 20f }
        f.row.background = washed
        f.drawPass()
        assertNull(f.list.background)
        val overlayHost = android.view.ViewOverlay::class.java.getDeclaredField("mOverlayViewGroup").apply {
            isAccessible = true
        }.get(f.list.overlay)
        val overlayDrawables = overlayHost.javaClass.getDeclaredField("mDrawables").apply {
            isAccessible = true
        }.get(overlayHost) as? List<*>
        assertTrue("Remaining overlay drawables: $overlayDrawables", overlayDrawables.isNullOrEmpty())
        val restored = f.row.background as GradientDrawable
        assertEquals(ListWashPolicy.HEALTHY_CARD, restored.color!!.defaultColor)
        assertEquals(20f, restored.cornerRadius, 0.01f)
        assertEquals("Shared original drawable must not be mutated", 0xFF5E5E5E.toInt(), washed.color!!.defaultColor)
        // The overlay must not wash a pixel after the view is drawn.
        f.list.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY))
        f.list.layout(0, 0, 360, 200)
        val bitmap = Bitmap.createBitmap(360, 200, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(0xFF000000.toInt()); f.list.draw(this) }
        assertEquals(ListWashPolicy.HEALTHY_CARD, bitmap.getPixel(180, 10))
        assertEquals(0xFF000000.toInt(), bitmap.getPixel(0, 0))
        assertEquals(0xFF000000.toInt(), bitmap.getPixel(180, 150))
        val output = File(
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.takeIf { it.isNotBlank() } ?: "build/render-evidence/listwash3",
            "list-fixture-restored.png"
        )
        output.parentFile!!.mkdirs()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        f.navigator.close()
    }

    @Test fun detachReattachRebindsOnceAndCloseStopsChanges() {
        val f = Fixture()
        f.configure()
        f.content.removeView(f.list)
        f.content.addView(f.list)
        f.configure()
        f.list.foreground = ColorDrawable(0x43FFFFFF)
        f.drawPass()
        assertNull(f.list.foreground)
        f.navigator.close()
        val afterClose = ColorDrawable(0x43FFFFFF)
        f.list.foreground = afterClose
        f.drawPass()
        assertSame(afterClose, f.list.foreground)
    }

    @Test fun opaqueForegroundAndColoredOverlayArePreserved() {
        val f = Fixture()
        val foreground = ColorDrawable(0xFFFFFFFF.toInt())
        val coloredOverlay = ColorDrawable(0x430000FF).apply { setBounds(0, 0, 360, 200) }
        val healthy = f.row.background
        f.list.foreground = foreground
        f.list.overlay.add(coloredOverlay)
        f.configure()
        f.drawPass()
        assertSame(foreground, f.list.foreground)
        assertSame(healthy, f.row.background)
        val overlayHost = android.view.ViewOverlay::class.java.getDeclaredField("mOverlayViewGroup")
            .apply { isAccessible = true }.get(f.list.overlay)
        val drawables = overlayHost.javaClass.getDeclaredField("mDrawables")
            .apply { isAccessible = true }.get(overlayHost) as List<*>
        assertEquals(listOf(coloredOverlay), drawables)
        f.navigator.close()
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h640dp-notnight-mdpi")
    fun automaticSystemNightCleansEvenWhenPluginResourcesSayDay() {
        val f = Fixture()
        (f.activity.getSystemService(android.content.Context.UI_MODE_SERVICE) as UiModeManager)
            .setNightMode(UiModeManager.MODE_NIGHT_AUTO)
        Settings.System.putInt(f.activity.contentResolver, "dark_mode_enable", 1)
        assertEquals(0x10, f.activity.resources.configuration.uiMode and 0x30)
        f.list.foreground = ColorDrawable(0x43FFFFFF)
        f.configure()
        f.drawPass()
        assertNull(f.list.foreground)
        f.navigator.close()
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h640dp-notnight-mdpi")
    fun lightThemeIsNotRecolored() {
        val f = Fixture()
        val white = ColorDrawable(0x43FFFFFF)
        f.list.foreground = white
        f.row.setBackgroundColor(0xFF5E5E5E.toInt())
        f.configure()
        f.drawPass()
        assertSame(white, f.list.foreground)
        assertEquals(0xFF5E5E5E.toInt(), (f.row.background as ColorDrawable).color)
        f.navigator.close()
    }
}
