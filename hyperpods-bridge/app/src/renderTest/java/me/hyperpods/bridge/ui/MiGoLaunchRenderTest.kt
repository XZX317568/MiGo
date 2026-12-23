package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ImageView
import java.time.Duration
import me.hyperpods.bridge.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w320dp-h640dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class MiGoLaunchRenderTest {
    @Test fun firstFrameShowsOriginalArtAboveHome() = withLaunch { root, launch ->
        val frame = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(frame))
        // migo_splash centers its 100-unit artwork in 144dp at mdpi. Sample solid interiors.
        fun pixel(x: Int, y: Int) = frame.getPixel(
            (root.width / 2 + (x - 50) * 1.44f).toInt(),
            (root.height / 2 + (y - 50) * 1.44f).toInt())
        val blue = root.context.getColor(R.color.ic_launcher_background)
        assertEquals("background", blue, pixel(5, 5))
        assertEquals("lid", root.context.getColor(R.color.migo_lid), pixel(50, 30))
        assertEquals("left ear", Color.WHITE, pixel(39, 31))
        assertEquals("right ear", Color.WHITE, pixel(61, 31))
        assertEquals("case", Color.WHITE, pixel(35, 65))
        assertEquals("indicator", blue, pixel(50, 62))
        launch.finishLaunch()
    }

    @Test fun cancelRestoresAllThreeTargets() = withLaunch { _, launch ->
        advance(96)
        launch.finishLaunch()
    }

    @Test fun landingRestoresAllThreeTargets() = withLaunch { root, launch ->
        advance(816)
        assertSame(root, launch.parent)
        assertFalse(launch.coversControls)
        // The moving layer draws the three targets before their parent takes back over.
        val frame = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        launch.draw(Canvas(frame))
        for (x in listOf(50, 150, 250)) assertEquals(Color.MAGENTA, frame.getPixel(x, 200))
        advance(128)
    }

    @Test fun missingTargetsFinishWithoutLanding() = withLaunch(threeColumns = false) { root, launch ->
        advance(400)
        assertSame(root, launch.parent)
        advance(160)
    }

    private fun advance(ms: Long) {
        // A paused Choreographer schedules each next vsync after dispatch of the previous one.
        val main = shadowOf(Looper.getMainLooper())
        var remaining = ms
        while (remaining > 0L) {
            val step = minOf(16L, remaining)
            main.idleFor(Duration.ofMillis(step))
            remaining -= step
        }
    }

    private fun withLaunch(threeColumns: Boolean = true, exercise: (FrameLayout, MiGoLaunchView) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            // Let the window attach and lay out before adding the clock-driven overlay.
            // Its first frame must still be at time zero when we sample it.
            advance(64)
            assertTrue("test window has not attached", root.isAttachedToWindow)
            val ids = listOf(R.id.heroProductImage, R.id.heroRightImage, R.id.heroCaseImage)
            val images = if (!threeColumns) emptyList() else ids.mapIndexed { index, targetId ->
                ImageView(activity).apply {
                    id = targetId
                    setImageDrawable(ColorDrawable(Color.MAGENTA))
                    root.addView(this, FrameLayout.LayoutParams(80, 80).apply {
                        leftMargin = 10 + index * 100
                        topMargin = 160
                    })
                }
            }
            var finishes = 0
            val launch = MiGoLaunchView(activity, root) { finishes++ }
            root.addView(launch)
            root.measure(MeasureSpec.makeMeasureSpec(300, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY))
            root.layout(0, 0, 300, 400)
            assertTrue(launch.isAttachedToWindow)
            launch.handoff(null)
            images.forEach { assertEquals(0f, it.transitionAlpha, 0f) }

            exercise(root, launch)
            assertNull(launch.parent)
            assertEquals(1, finishes)
            launch.finishLaunch()
            advance(64)
            assertEquals(1, finishes)
            images.forEach {
                assertTrue(it.isShown)
                assertEquals(1f, it.alpha, 0f)
                assertEquals(1f, it.transitionAlpha, 0f)
            }
        }
    }
}
