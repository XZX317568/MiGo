package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real shared App/Settings view nodes: unknown is not the gesture's clamped 0% placeholder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
// Stacking depends on real font metrics; LEGACY ShadowPaint only measures character counts.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AdaptiveStrengthA11yReplayTest {
    private var activity: ActivityController<Activity>? = null

    private class Source : ListeningRowSource, AdaptiveStrengthSource {
        var connected = true
        var unknown = true
        var progress = -1
        var pending = false
        var failure: ModeRequestFeedback.Failure? = null
        var writes = 0
        override val strength get() = this
        override fun state() = ListeningRowState(connected, true, true, NoiseMode.ADAPTIVE,
            strengthUnknown = unknown, modePending = pending, modeFailure = failure)
        override fun select(mode: Int) = false
        override fun active() = connected && !unknown
        override fun value() = progress
        override fun session() = 1L to "a11y-current-device"
        override fun write(value: Int): Int { writes++; return 0 }
    }

    @After fun cleanup() {
        activity?.close()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun unknownAndConfirmedStrengthHaveDifferentRealAccessibleTargets() = replay(400, 1f, false)

    @Test @Config(qualifiers = "en-w320dp-h640dp-mdpi")
    fun narrowLargeTextKeepsUnknownHonestInTheStackedLayout() = replay(320, 1.8f, true)

    private fun replay(width: Int, fontScale: Float, expectStacked: Boolean) {
        RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(Activity::class.java).setup().also { activity = it }
        val host = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        assertEquals("exercise the requested system text size", fontScale,
            host.resources.configuration.fontScale, 0.01f)
        val source = Source()
        val segmented = IosSegmented(host).apply { useExternalSource(source) }
        val root = FrameLayout(host).apply {
            addView(segmented, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        host.setContentView(root)
        fun refresh() {
            segmented.refresh()
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, 800)
            assertEquals("measure the actual shared row at the requested width", width, segmented.measuredWidth)
        }
        refresh()
        val stacked = IosSegmented::class.java.getDeclaredField("stackedLayout")
            .apply { isAccessible = true }.getBoolean(segmented)
        assertEquals("exercise the intended horizontal/stacked branch", expectStacked, stacked)
        val editor = descendants(segmented).filterIsInstance<IosAdaptiveStrengthControl>().single()
        val cell = editor.parent as ViewGroup
        val adaptiveLabel = descendants(segmented).filterIsInstance<TextView>()
            .single { it.text.toString() == host.getString(R.string.mode_adaptive) }
        val setProgress = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
        val arguments = Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 70f)
        }

        val unknown = cell.createAccessibilityNodeInfo()
        assertTrue(cell.isShown)
        assertTrue(cell.isFocusable)
        assertNotEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, cell.importantForAccessibility)
        assertEquals(host.getString(R.string.adaptive_strength_unknown), unknown.stateDescription.toString())
        assertFalse("the readable unknown state cannot claim a made-up percentage",
            unknown.contentDescription.toString().contains("0%"))
        assertEquals(View.GONE, editor.visibility)
        assertFalse(editor.isEnabled)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, editor.importantForAccessibility)
        assertFalse(editor.createAccessibilityNodeInfo().actionList.any { it.id == setProgress })
        assertFalse(editor.performAccessibilityAction(setProgress, arguments))
        assertEquals(0, source.writes)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, adaptiveLabel.importantForAccessibility)
        assertFalse(adaptiveLabel.isFocusable)
        val modeNames = setOf(R.string.mode_off, R.string.mode_transparency, R.string.mode_adaptive,
            R.string.mode_anc).map { host.getString(it) }.toSet()
        val modeLabels = descendants(segmented).filterIsInstance<TextView>()
            .filter { it.text.toString() in modeNames }
        assertEquals(4, modeLabels.size)
        modeLabels.forEach { label ->
            assertFalse("only the real mode cell/editor can receive keyboard focus: ${label.text}", label.isFocusable)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, label.importantForAccessibility)
        }

        source.unknown = false
        source.progress = 62
        refresh()
        assertTrue(editor.isShown)
        assertTrue(editor.isEnabled)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, cell.importantForAccessibility)
        val known = editor.createAccessibilityNodeInfo()
        assertEquals("android.widget.SeekBar", known.className.toString())
        assertEquals(62f, requireNotNull(known.rangeInfo).current, 0f)
        assertTrue(known.actionList.any { it.id == setProgress })
        assertTrue(known.contentDescription.toString().contains("62"))
        assertNull(known.stateDescription)

        source.pending = true
        refresh()
        assertEquals(host.getString(R.string.notification_card_pending, host.getString(R.string.mode_adaptive)),
            editor.createAccessibilityNodeInfo().stateDescription.toString())
        source.pending = false
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        refresh()
        assertEquals(host.getString(R.string.mode_change_unconfirmed),
            editor.createAccessibilityNodeInfo().stateDescription.toString())
        source.failure = ModeRequestFeedback.Failure.SEND_FAILED
        refresh()
        assertEquals(host.getString(R.string.mode_change_send_failed),
            editor.createAccessibilityNodeInfo().stateDescription.toString())
        source.failure = null
        refresh()
        assertNull(editor.createAccessibilityNodeInfo().stateDescription)

        source.connected = false
        refresh()
        assertFalse(editor.isEnabled)
        assertFalse(editor.performAccessibilityAction(setProgress, arguments))
        assertFalse(editor.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals("unknown/disabled input must never reach the transport", 0, source.writes)
        modeLabels.forEach { assertFalse("refresh must not restore decorative label focus", it.isFocusable) }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
