package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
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
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class OnboardingFeaturePreviewTest {
    @After fun restoreSystemSettings() {
        durationScale(1f)
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun allSixHaveDistinctReducedMotionPostersAndSpokenExamples() {
        durationScale(0f)
        withPreview { _, preview ->
            val seen = mutableSetOf<Int>()
            val terms = mapOf(
                Feature.ADAPTIVE_VOLUME to listOf("环境声", "音量"),
                Feature.HEAD_GESTURES to listOf("实验", "点头接听", "摇头拒绝"),
                Feature.LID_ISLAND to listOf("胶囊", "展开", "86%", "收起", "系统版本"),
                Feature.LID_POPUP to listOf("左耳 86%", "右耳 84%", "充电盒 72%"),
                Feature.MULTI_DEVICE to listOf("手机", "iPad", "不会切换音源"),
                Feature.CONVERSATION to listOf("说话", "变小", "恢复", "不使用麦克风"))
            for (feature in Feature.entries) {
                preview.bind(feature)
                layout(preview)
                val art = scene(preview)
                val words = art.contentDescription.toString()
                assertTrue(words, words.startsWith("本机示例"))
                terms.getValue(feature).forEach { assertTrue(words, it in words) }
                assertTrue(art.isScreenReaderFocusable)
                val poster = pixels(art)
                assertTrue("Each feature needs its own image: " + feature, seen.add(poster.contentHashCode()))
                assertTrue(replayButton(preview).performClick())
                assertNull(player(preview))
                assertArrayEquals("Replay with motion disabled must keep the poster", poster, pixels(art))
            }
        }
    }

    @Test fun oneShotFramesShowRisingVolumeTwoGesturesSourceChoiceAndMusicRecovery() {
        durationScale(1f)
        withPreview { activity, preview ->
            fun start(feature: Feature): ValueAnimator {
                preview.bind(feature)
                layout(preview)
                return requireNotNull(player(preview))
            }
            fun frame(animation: ValueAnimator, fraction: Float): IntArray {
                animation.setCurrentFraction(fraction)
                return pixels(scene(preview))
            }
            val blue = activity.getColor(R.color.hp_tint)
            val teal = activity.getColor(R.color.hp_teal)
            val orange = activity.getColor(R.color.hp_orange)
            val volume = start(Feature.ADAPTIVE_VOLUME)
            val quiet = frame(volume, 0f); val street = frame(volume, .85f)
            assertTrue(street.count { it == blue } > quiet.count { it == blue })
            assertTrue(street.count { it == teal } > quiet.count { it == teal })
            val gestures = start(Feature.HEAD_GESTURES)
            val neutral = frame(gestures, 0f)
            val nod = frame(gestures, .25f); val shake = frame(gestures, .635f)
            assertFalse(regionSame(neutral, nod, 27, 28, 104, 106))
            assertTrue(regionSame(neutral, nod, 188, 34, 250, 103))
            assertFalse(regionSame(neutral, shake, 188, 34, 250, 103))
            val source = start(Feature.MULTI_DEVICE)
            val onPhone = frame(source, 0f); val onTablet = frame(source, .8f)
            assertEquals(blue, onPhone[74 * 300 + 54]); assertEquals(blue, onTablet[74 * 300 + 248])
            assertNotEquals(blue, onTablet[74 * 300 + 54])
            val conversation = start(Feature.CONVERSATION)
            val before = frame(conversation, 0f); val talking = frame(conversation, .55f)
            val after = frame(conversation, 1f)
            assertTrue(talking.count { it == orange } < before.count { it == orange })
            assertTrue(talking.count { it == teal } > before.count { it == teal })
            assertArrayEquals("Voice stops and the original music level returns", before, after)
        }
    }

    @Test fun headGesturesKeepBothEarpiecesVisibleThroughEachTurn() {
        durationScale(1f)
        withPreview { activity, preview ->
            preview.bind(Feature.HEAD_GESTURES)
            layout(preview)
            val art = scene(preview)
            val animation = requireNotNull(player(preview))
            val ink = activity.getColor(R.color.hp_label)
            fun render(fraction: Float): IntArray {
                animation.setCurrentFraction(fraction)
                return pixels(art)
            }
            val neutral = render(0f)
            val nod = render(.25f)
            val right = render(.66f)
            val left = render(.85f)
            assertArrayEquals(neutral, render(1f))
            assertArrayEquals(neutral, render(.56f)) // Reduced-motion poster.
            assertTrue(regionSame(neutral, nod, 175, 10, 275, 111))
            assertFalse(regionSame(neutral, nod, 54, 58, 72, 81))
            for (x in listOf(189, 245)) {
                assertFalse("Both ears must turn with the face", regionSame(left, right, x, 57, x + 16, 82))
                for (frame in listOf(neutral, left, right)) {
                    assertTrue("Missing rim on the outside of the head", (59..76).any { y ->
                        (x until x + 16).any { i -> (i < 198 || i > 251) && Color.red(frame[y * 300 + i]) < Color.red(ink) + 65 }
                    })
                }
            }
            exportView(art, "head-gestures-light.png")
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h780dp-night-xxhdpi")
    fun headGestureNightPreviewResetsAfterReplay() {
        durationScale(1f)
        withPreview { _, preview ->
            preview.bind(Feature.HEAD_GESTURES)
            layout(preview, 900)
            val art = scene(preview)
            val animation = requireNotNull(player(preview))
            animation.setCurrentFraction(0f)
            val neutral = pixels(art)
            exportView(art, "head-gestures-night.png")
            for ((pose, fraction) in listOf("nod" to .25f, "right" to .66f, "left" to .85f)) {
                animation.setCurrentFraction(fraction)
                assertFalse(neutral.contentEquals(pixels(art)))
                exportView(art, "head-gestures-$pose.png")
            }
            replayButton(preview).performClick()
            assertArrayEquals(neutral, pixels(art))
        }
    }

    /** QA: HP_RENDER_EVIDENCE_DIR points at a fresh folder. Both PNGs are the product View. */
    @Test fun islandExpansionAndOpenLidCardLocalExamples() {
        durationScale(1f)
        withPreview { activity, preview ->
            preview.bind(Feature.LID_ISLAND)
            layout(preview)
            val island = requireNotNull(player(preview))
            island.setCurrentFraction(0f)
            val compact = pixels(scene(preview))
            island.setCurrentFraction(.56f)
            val expanded = pixels(scene(preview))
            // A point inside the expanded capsule but outside its compact width and artwork.
            val capsuleEdge = 35 * 300 + 190
            assertNotEquals(Color.BLACK, compact[capsuleEdge])
            assertEquals(Color.BLACK, expanded[capsuleEdge])
            assertTrue("The top capsule expands around its contents", expanded.count { it == Color.BLACK } >
                compact.count { it == Color.BLACK } + 1800)
            assertTrue(scene(preview).contentDescription.contains("示例电量 86%"))
            exportView(preview, "onboarding-local-example-island-expanded.png")
            island.setCurrentFraction(1f)
            assertArrayEquals("After unfolding, the island contracts again", compact, pixels(scene(preview)))

            preview.bind(Feature.LID_POPUP)
            layout(preview)
            val popup = requireNotNull(player(preview))
            popup.setCurrentFraction(0f)
            val closed = pixels(scene(preview))
            popup.setCurrentFraction(.22f)
            assertFalse("Opening the pictured lid precedes the incoming card", closed.contentEquals(pixels(scene(preview))))
            popup.setCurrentFraction(.56f)
            val card = pixels(scene(preview))
            assertEquals(activity.getColor(R.color.hp_card_bg), card[capsuleEdge])
            assertFalse(card.contentEquals(expanded))
            val words = scene(preview).contentDescription
            listOf("左耳 86%", "右耳 84%", "充电盒 72%").forEach { assertTrue(it in words) }
            exportView(preview, "onboarding-local-example-popup-open.png")
        }
    }

    @Test fun replayRebindHideDetachAndLeaveNeverOpenSettingsOrTouchADevice() {
        durationScale(1f)
        withPreview { activity, preview ->
            val app = RuntimeEnvironment.getApplication()
            val prefs = app.getSharedPreferences("hyperpods_settings", 0)
            val saved = prefs.all.toMap()
            val notifications = app.getSystemService(NotificationManager::class.java)
            val count = notifications.activeNotifications.size
            val parent = preview.parent as FrameLayout
            preview.bind(Feature.LID_ISLAND)
            val oldPage = requireNotNull(player(preview))
            preview.bind(Feature.LID_POPUP)
            assertFalse("Changing feature must cancel the previous scene", oldPage.isStarted)
            for (feature in Feature.entries) {
                preview.bind(feature)
                val first = requireNotNull(player(preview))
                preview.bind(feature)
                assertSame("Refreshing the same page must not restart it", first, player(preview))
                assertTrue(replayButton(preview).performClick())
                assertFalse(first.isStarted)
                val second = requireNotNull(player(preview))
                preview.replay()
                assertFalse(second.isStarted)
                val third = requireNotNull(player(preview))
                preview.visibility = View.GONE
                assertFalse(third.isStarted)
                preview.visibility = View.VISIBLE
                assertNull(player(preview))
                preview.replay()
                val detached = requireNotNull(player(preview))
                parent.removeView(preview)
                assertFalse(detached.isStarted)
                parent.addView(preview)
                assertNull(player(preview))
                preview.replay()
                val leaving = requireNotNull(player(preview))
                preview.leave()
                assertFalse(leaving.isStarted)
                preview.replay()
                assertNull(player(preview))
                assertEquals(View.GONE, preview.visibility)
            }
            shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
            assertNull(player(preview))
            assertEquals(saved, prefs.all)
            assertEquals(count, notifications.activeNotifications.size)
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertNull(shadowOf(app).nextStartedService)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun englishLargeTextWrapsOnNarrowDarkPageAndReplayRemainsReachable() {
        RuntimeEnvironment.setFontScale(1.8f)
        durationScale(0f)
        withPreview { _, preview ->
            for (feature in Feature.entries) {
                preview.bind(feature)
                layout(preview, 272) // 320dp minus the guide's two 24dp insets.
                assertTrue(scene(preview).contentDescription.startsWith("On-device example"))
                val replay = replayButton(preview)
                assertEquals("Replay example", replay.contentDescription)
                assertTrue(replay.width >= 48 && replay.height >= 48 && replay.isShown)
                for (text in labels(preview)) {
                    val lines = requireNotNull(text.layout)
                    assertEquals(text.text.length, lines.getLineEnd(lines.lineCount - 1))
                    for (i in 0 until lines.lineCount) {
                        assertEquals(0, lines.getEllipsisCount(i))
                        assertTrue(text.text.toString(), lines.getLineMax(i) <= text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
                    }
                    assertTrue(lines.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                }
            }
        }
    }

    private fun withPreview(block: (Activity, OnboardingFeaturePreview) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val host = FrameLayout(activity)
            activity.setContentView(host)
            val preview = OnboardingFeaturePreview(DisplayOnlyContext(activity))
            host.addView(preview, FrameLayout.LayoutParams(-1, -2))
            block(activity, preview)
        } finally { controller.close() }
    }

    private class DisplayOnlyContext(base: Context) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            throw AssertionError("Preview accessed preferences: " + name)
        override fun startActivity(intent: Intent): Unit = throw AssertionError("Preview launched an activity")
        override fun startService(service: Intent): ComponentName? = throw AssertionError("Preview launched a service")
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean =
            throw AssertionError("Preview bound a service")
        override fun getSystemService(name: String): Any? = when (name) {
            AUDIO_SERVICE, BLUETOOTH_SERVICE, SENSOR_SERVICE, NOTIFICATION_SERVICE, TELECOM_SERVICE ->
                throw AssertionError("Preview accessed device service: " + name)
            else -> super.getSystemService(name)
        }
    }

    private fun player(view: OnboardingFeaturePreview): ValueAnimator? = ReflectionHelpers.getField(view, "player")
    private fun scene(view: View): View = view.findViewWithTag("onboarding-preview-art")
    private fun replayButton(view: View): ImageButton = view.findViewWithTag("onboarding-preview-replay")
    private fun durationScale(scale: Float) {
        ReflectionHelpers.callStaticMethod<Void>(ValueAnimator::class.java, "setDurationScale",
            ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
    }
    private fun layout(view: View, width: Int = 300) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, width, view.measuredHeight)
    }
    private fun labels(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun regionSame(a: IntArray, b: IntArray, l: Int, t: Int, r: Int, bottom: Int) =
        (t until bottom).all { y -> (l until r).all { x -> a[y * 300 + x] == b[y * 300 + x] } }
    private inline fun <T> drawing(view: View, inspect: (Bitmap) -> T): T {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(view.context.getColor(R.color.hp_grouped_bg))
            view.draw(Canvas(bitmap))
            return inspect(bitmap)
        } finally { bitmap.recycle() }
    }
    private fun pixels(view: View) = drawing(view) { bitmap ->
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }
    }
    private fun exportView(view: View, name: String) {
        val dir = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val file = File(dir, name)
        assertFalse("Do not overwrite earlier evidence", file.exists())
        drawing(view) { bitmap -> file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
    }
}
