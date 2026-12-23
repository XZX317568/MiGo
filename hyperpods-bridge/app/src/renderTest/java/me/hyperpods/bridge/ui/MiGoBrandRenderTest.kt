package me.hyperpods.bridge.ui

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import java.util.Locale
import me.hyperpods.bridge.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MiGoBrandRenderTest {
    @Test fun bothLauncherIconsShowMiGoEarbuds() {
        val app = RuntimeEnvironment.getApplication()
        val blue = app.getColor(R.color.ic_launcher_background)
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val name = app.resources.getResourceEntryName(id)
            val icon = app.getDrawable(id) as AdaptiveIconDrawable
            // Draw each layer directly to avoid the launcher's inset and mask.
            val background = requireNotNull(icon.background).render(216)
            assertEquals("$name background", blue, background.getPixel(108, 108))
            val art = requireNotNull(icon.foreground).render(216)
            // The 100-unit artwork starts at (25, 25) in the 150-unit viewport.
            fun px(value: Int) = (value + 25) * 216 / 150
            fun pixel(x: Int, y: Int) = art.getPixel(px(x), px(y))
            assertEquals("$name exposed background", 0, Color.alpha(pixel(5, 5)))
            assertEquals("$name left ear", Color.WHITE, pixel(39, 31))
            assertEquals("$name right ear", Color.WHITE, pixel(61, 31))
            assertEquals("$name lid", app.getColor(R.color.migo_lid), pixel(50, 30))
            assertEquals("$name case", Color.WHITE, pixel(35, 65))
            assertEquals("$name indicator", blue, pixel(50, 62))
        }
    }

    @Test fun notificationTitleMatchesMiGoInChineseAndEnglish() {
        val app = RuntimeEnvironment.getApplication()
        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.US)) {
            val config = Configuration(app.resources.configuration).apply { setLocale(locale) }
            val resources = app.createConfigurationContext(config).resources
            val name = resources.getString(R.string.app_name)
            assertEquals("$locale app name", "MiGo", name)
            assertEquals("$locale notification title", name, resources.getString(R.string.notification_title))
        }
    }

    @Test fun notificationSilhouetteHasSeparateEarsAndCutoutIndicator() {
        val app = RuntimeEnvironment.getApplication()
        val icon = requireNotNull(app.getDrawable(R.drawable.ic_notification)).render(240)
        // Sample the center of each 10 x 10 cell in the 24-unit vector.
        fun alpha(x: Int, y: Int) = Color.alpha(icon.getPixel(x * 10 + 5, y * 10 + 5))
        assertEquals("background", 0, alpha(0, 0))
        assertEquals("left ear", 255, alpha(8, 7))
        assertEquals("right ear", 255, alpha(16, 7))
        assertEquals("gap between ears", 0, alpha(12, 7))
        assertEquals("case", 255, alpha(7, 16))
        assertEquals("indicator cutout", 0, alpha(12, 16))
    }

    private fun Drawable.render(size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        setBounds(0, 0, size, size)
        draw(Canvas(bitmap))
        return bitmap
    }
}
