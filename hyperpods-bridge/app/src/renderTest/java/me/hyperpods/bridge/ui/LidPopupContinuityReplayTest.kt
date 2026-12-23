package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

/** Real popup Views and production animator/touch ownership, driven at exact play times. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w320dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class LidPopupContinuityReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var originalDurationScale = 1f
    private var originalChoreographerPaused = false
    private var originalFrameDelay = Duration.ofMillis(1)

    @Before fun prepare() {
        originalDurationScale = ValueAnimator::class.java.getDeclaredMethod("getDurationScale").invoke(null) as Float
        originalChoreographerPaused = ShadowChoreographer.isPaused()
        originalFrameDelay = ShadowChoreographer.getFrameDelay()
        // PAUSED Looper alone does not pause automatic vsync/animation advancement.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        durationScale(1f)
        LidPopupWindow.hide()
    }

    @After fun cleanup() {
        try {
            LidPopupWindow.hide()
        } finally {
            durationScale(originalDurationScale)
            ShadowChoreographer.setFrameDelay(originalFrameDelay)
            ShadowChoreographer.setPaused(originalChoreographerPaused)
        }
    }

    private fun durationScale(value: Float) {
        ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .invoke(null, value)
    }

    private fun show(): LidPopupWindow.PopupContainer {
        assertTrue(LidPopupWindow.show(app, null, Long.MAX_VALUE))
        val view = requireNotNull(current()) as LidPopupWindow.PopupContainer
        val entrance = view.motion.animation
        if (ValueAnimator.areAnimatorsEnabled()) {
            assertNotNull("normal motion creates the real entrance before first traversal", entrance)
        } else {
            assertNull("reduced motion must not manufacture an entrance animator", entrance)
        }
        // One controlled vsync attaches the real ViewRoot without draining the entrance animation.
        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        assertTrue("exercise a real attached overlay before input or external detach", view.isAttachedToWindow)
        assertSame("first traversal must retain the original entrance animator", entrance, view.motion.animation)
        entrance?.let {
            assertTrue("the attached entrance must still be running", it.isStarted && it.isRunning)
            assertTrue("one frame must not finish the entrance", it.currentPlayTime < it.duration)
        }
        view.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        return view
    }

    private fun current(): View? = LidPopupWindow::class.java.getDeclaredField("current")
        .apply { isAccessible = true }.get(LidPopupWindow) as? View

    private fun touch(card: View, action: Int, y: Float, dt: Long = 0L, x: Float = card.width / 2f) {
        val time = SystemClock.uptimeMillis()
        MotionEvent.obtain(time, time + dt, action, x, y, 0).also {
            assertTrue(card.dispatchTouchEvent(it))
            it.recycle()
        }
    }

    private fun assertRest(card: View) {
        assertEquals(1f, card.alpha, .0001f)
        assertEquals(1f, card.scaleX, .0001f)
        assertEquals(1f, card.scaleY, .0001f)
        assertEquals(0f, card.translationY, .0001f)
        assertEquals(0f, card.translationX, .0001f)
    }

    @Test fun grabbingEntranceAtTwentyFiftyAndEightyPercentKeepsPresentationAndCancelRestoresAllProperties() {
        for (fraction in listOf(.2f, .5f, .8f)) {
            val outer = show()
            val card = outer.getChildAt(0)
            requireNotNull(outer.motion.animation).currentPlayTime = (260L * fraction).toLong()
            val y = card.translationY
            val alpha = card.alpha
            val sx = card.scaleX
            val sy = card.scaleY
            touch(card, MotionEvent.ACTION_DOWN, 160f)
            assertNull(outer.motion.animation)
            assertEquals(y, card.translationY, .0001f)
            assertEquals(alpha, card.alpha, .0001f)
            assertEquals(sx, card.scaleX, .0001f)
            assertEquals(sy, card.scaleY, .0001f)
            touch(card, MotionEvent.ACTION_MOVE, 140f, 16)
            assertEquals("drag is relative to the grabbed presentation, not zero", y - 20f, card.translationY, .0001f)
            assertEquals(sx, card.scaleX, .0001f)
            assertEquals(sy, card.scaleY, .0001f)
            touch(card, MotionEvent.ACTION_CANCEL, 140f, 32)
            requireNotNull(outer.motion.animation).end()
            assertRest(card)
            assertSame(outer, current())
            LidPopupWindow.hide()
        }
    }

    @Test fun grabbingExitAndReversingCannotRunItsOldRemovalCompletion() {
        val outer = show()
        val card = outer.getChildAt(0)
        requireNotNull(outer.motion.animation).end()
        outer.motion.exit()
        val oldExit = requireNotNull(outer.motion.animation)
        oldExit.currentPlayTime = 90L
        val grabbedY = card.translationY
        val grabbedScale = card.scaleX
        touch(card, MotionEvent.ACTION_DOWN, 150f)
        touch(card, MotionEvent.ACTION_MOVE, 180f, 16)
        assertTrue(card.translationY > grabbedY)
        assertEquals(grabbedScale, card.scaleX, .0001f)
        touch(card, MotionEvent.ACTION_CANCEL, 180f, 32)
        oldExit.end()
        assertSame("cancelled exit cannot remove an interrupted card", outer, current())
        requireNotNull(outer.motion.animation).end()
        assertRest(card)
    }

    @Test fun cancelledGrabWithoutMoveAndReducedMotionRestoreTheSameFinalState() {
        val outer = show()
        val card = outer.getChildAt(0)
        requireNotNull(outer.motion.animation).currentPlayTime = 52L
        touch(card, MotionEvent.ACTION_DOWN, 150f)
        durationScale(0f)
        touch(card, MotionEvent.ACTION_CANCEL, 150f, 16)
        assertNull(outer.motion.animation)
        assertRest(card)
        LidPopupWindow.hide()
        val reduced = show()
        assertNull(reduced.motion.animation)
        assertRest(reduced.getChildAt(0))
    }

    @Test fun replacementAndExternalDetachDisposeGestureAndLateAnimatorWithoutTouchingTheNewCard() {
        val old = show()
        val oldCard = old.getChildAt(0)
        val stale = requireNotNull(old.motion.animation)
        touch(oldCard, MotionEvent.ACTION_DOWN, 150f)
        val replacement = show()
        stale.end()
        assertSame(replacement, current())
        assertNull(old.motion.animation)
        assertRest(oldCard)
        val tracker = old.motion.javaClass.getDeclaredField("tracker").apply { isAccessible = true }
        assertNull("replacement recycles the captured VelocityTracker", tracker.get(old.motion))
        assertTrue("external detach starts from a genuinely attached replacement", replacement.isAttachedToWindow)
        app.getSystemService(android.view.WindowManager::class.java).removeViewImmediate(replacement)
        assertFalse(replacement.isAttachedToWindow)
        assertNull(current())
        assertNull(replacement.motion.animation)
        assertNull(tracker.get(replacement.motion))
        assertRest(replacement.getChildAt(0))
    }

    @Test fun leftAndRightSwipesBeyondSlopNeverOpenTheAppWithOrWithoutReturningToTheStart() {
        for (direction in listOf(-1, 1)) for (returnInside in listOf(false, true)) {
            val outer = show()
            val card = outer.getChildAt(0)
            requireNotNull(outer.motion.animation).end()
            val x = card.width / 2f
            val y = card.height / 2f
            val movedX = x + direction * (ViewConfiguration.get(app).scaledTouchSlop + 8f)
            touch(card, MotionEvent.ACTION_DOWN, y, x = x)
            touch(card, MotionEvent.ACTION_MOVE, y, 16, movedX)
            if (returnInside) touch(card, MotionEvent.ACTION_MOVE, y, 32, x)
            touch(card, MotionEvent.ACTION_UP, y, 48, if (returnInside) x else movedX)
            assertNull("horizontal swipe must not start MainActivity", shadowOf(app).nextStartedActivity)
            assertSame(outer, current())
            requireNotNull(outer.motion.animation).end()
            assertRest(card)
            LidPopupWindow.hide()
        }
    }

    @Test fun leavingAnyCardEdgeWithinSlopPermanentlyCancelsTapEligibility() {
        for (edge in 0..3) {
            val outer = show()
            val card = outer.getChildAt(0)
            requireNotNull(outer.motion.animation).end()
            val x = when (edge) { 0 -> 1f; 1 -> card.width - 2f; else -> card.width / 2f }
            val y = when (edge) { 2 -> 1f; 3 -> card.height - 2f; else -> card.height / 2f }
            val outsideX = when (edge) { 0 -> -1f; 1 -> card.width + 1f; else -> x }
            val outsideY = when (edge) { 2 -> -1f; 3 -> card.height + 1f; else -> y }
            touch(card, MotionEvent.ACTION_DOWN, y, x = x)
            touch(card, MotionEvent.ACTION_MOVE, outsideY, 16, outsideX)
            touch(card, MotionEvent.ACTION_MOVE, y, 32, x)
            touch(card, MotionEvent.ACTION_UP, y, 48, x)
            assertNull("leaving edge $edge must not open the app after re-entry", shadowOf(app).nextStartedActivity)
            assertSame(outer, current())
            requireNotNull(outer.motion.animation).end()
            assertRest(card)
            LidPopupWindow.hide()
        }
    }

    @Test fun releaseBeyondSlopWithoutMoveIsNotATapButNormalAndAccessibleClicksStillOpenTheApp() {
        val outer = show()
        val card = outer.getChildAt(0)
        requireNotNull(outer.motion.animation).end()
        val y = card.height / 2f
        val x = card.width / 2f
        touch(card, MotionEvent.ACTION_DOWN, y, x = x)
        touch(card, MotionEvent.ACTION_UP, y, 16, x + ViewConfiguration.get(app).scaledTouchSlop + 8f)
        assertNull(shadowOf(app).nextStartedActivity)
        assertSame(outer, current())
        requireNotNull(outer.motion.animation).end()
        touch(card, MotionEvent.ACTION_DOWN, y, x = x)
        touch(card, MotionEvent.ACTION_UP, y + 1f, 16, x + 1f)
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
        assertNull("a real tap keeps the production open-and-remove action", current())

        val accessible = show().getChildAt(0)
        assertTrue(accessible.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
        assertNull(current())
    }

    @Test fun verticalSwipeStillDismissesWithoutOpeningTheApp() {
        val outer = show()
        val card = outer.getChildAt(0)
        requireNotNull(outer.motion.animation).end()
        val y = card.height / 2f
        val distance = 48f * app.resources.displayMetrics.density
        touch(card, MotionEvent.ACTION_DOWN, y)
        touch(card, MotionEvent.ACTION_MOVE, y - distance, 16)
        touch(card, MotionEvent.ACTION_UP, y - distance, 32)
        requireNotNull(outer.motion.animation).end()
        assertNull(shadowOf(app).nextStartedActivity)
        assertNull(current())
    }

    @Test fun unknownBatteryIsSpokenAsUnreadAndAccessibleDismissRemovesTheActualWindow() {
        val outer = show()
        fun descendants(view: View): List<View> = buildList {
            add(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
        }
        val unread = app.getString(me.hyperpods.bridge.R.string.device_info_unread)
        assertTrue(descendants(outer).any { it.contentDescription?.contains(unread) == true })
        val card = outer.getChildAt(0)
        assertTrue(card.createAccessibilityNodeInfo().actionList.any {
            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id })
        assertTrue(card.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id, null))
        assertNull(current())
    }
}
