package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageVisibilityWakeTest {
    private fun settle() {
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
    }
    @Test fun observingBeforeAttachmentStillPaintsWhenThePageAppears() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val a = controller.get()
        val root = FrameLayout(a)
        var paints = 0
        val wake = PageVisibilityWake({ paints++ }, {})
        wake.observe(root)
        settle()
        assertEquals(0, paints)
        a.setContentView(root)
        settle()
        assertTrue("Attached target is required", root.isAttachedToWindow)
        assertTrue("The page must actually be visible", root.isShown)
        assertEquals(View.VISIBLE, root.windowVisibility)
        assertEquals(1, paints)
        wake.clear()
        controller.close()
    }

    @Test fun pausedPageHasNoQueuedPaintAndResumeRefreshesItOnce() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val root = FrameLayout(controller.get())
        controller.get().setContentView(root)
        var paints = 0
        val wake = PageVisibilityWake({ paints++ }, {})
        wake.pause()
        wake.observe(root)
        root.viewTreeObserver.javaClass.getDeclaredMethod("dispatchOnWindowFocusChange",
            java.lang.Boolean.TYPE).apply { isAccessible = true }.invoke(root.viewTreeObserver, true)
        settle()
        assertEquals(0, paints)
        wake.resume()
        wake.resume()
        settle()
        assertEquals(1, paints)
        wake.clear()
        controller.close()
    }

    @Test fun replacedOrReleasedRootCannotRestartWork() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val container = FrameLayout(controller.get())
        controller.get().setContentView(container)
        val old = View(controller.get())
        val current = View(controller.get())
        container.addView(old); container.addView(current)
        val painted = mutableListOf<View>()
        var hidden = 0
        val wake = PageVisibilityWake({ painted += it }, { hidden++ })
        wake.observe(old)
        wake.observe(current)
        settle()
        assertTrue("Current target must be attached", current.isAttachedToWindow)
        assertTrue("Current target must be visible", current.isShown)
        assertEquals(View.VISIBLE, current.windowVisibility)
        assertEquals(listOf(current), painted)
        container.removeView(old)
        assertEquals(0, hidden)
        container.removeView(current)
        assertEquals(1, hidden)
        wake.clear()
        container.addView(current)
        settle()
        assertEquals(listOf(current), painted)
        controller.close()
    }

    @Test fun aPageInitiallyHiddenInTheSameWindowStartsWhenItsAncestorIsShown() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val parent = FrameLayout(controller.get()).apply { visibility = View.GONE }
        val root = View(controller.get())
        parent.addView(root)
        controller.get().setContentView(parent)
        var paints = 0
        val wake = PageVisibilityWake({ paints++ }, {})
        try {
            wake.observe(root)
            settle()
            assertTrue(root.isAttachedToWindow)
            assertEquals(View.VISIBLE, root.windowVisibility)
            assertFalse(root.isShown)
            assertEquals(0, paints)
            parent.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            settle()
            assertTrue(root.isShown)
            assertEquals("showing an attached page does not require a new window focus", 1, paints)
            repeat(20) { root.viewTreeObserver.dispatchOnGlobalLayout() }
            settle()
            assertEquals("ordinary layouts must not become extra refreshes", 1, paints)
        } finally { wake.clear(); controller.close() }
    }

    @Test fun hidingAnAncestorStopsWorkOnceAndReshowingRestartsOnce() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val parent = FrameLayout(controller.get())
        val root = View(controller.get())
        parent.addView(root)
        controller.get().setContentView(parent)
        var paints = 0
        var stops = 0
        val wake = PageVisibilityWake({ paints++ }, { stops++ })
        try {
            wake.observe(root)
            settle()
            assertEquals(1, paints)
            parent.visibility = View.INVISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            assertEquals("a visibility edge must withdraw page work", 1, stops)
            repeat(20) { root.viewTreeObserver.dispatchOnGlobalLayout() }
            root.visibility = View.GONE
            root.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            settle()
            assertEquals(1, stops)
            assertEquals(1, paints)
            parent.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            settle()
            assertEquals(2, paints)
        } finally { wake.clear(); controller.close() }
    }

    @Test fun hidingBeforeTheQueuedPaintCancelsItAndStillAllowsLaterRecovery() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val root = FrameLayout(controller.get())
        controller.get().setContentView(root)
        var paints = 0
        val wake = PageVisibilityWake({ paints++ }, {})
        try {
            wake.observe(root)
            root.visibility = View.GONE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            settle()
            assertEquals(0, paints)
            root.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            repeat(20) { root.viewTreeObserver.dispatchOnGlobalLayout() }
            settle()
            assertEquals(1, paints)
        } finally { wake.clear(); controller.close() }
    }

    @Test fun visibilityEventsCannotResumeAPausedPageOrAReleasedObserver() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val root = FrameLayout(controller.get())
        controller.get().setContentView(root)
        var paints = 0
        val wake = PageVisibilityWake({ paints++ }, {})
        try {
            wake.observe(root)
            settle()
            wake.pause()
            root.visibility = View.GONE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            root.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            settle()
            assertEquals(1, paints)
            wake.resume()
            settle()
            assertEquals(2, paints)
            wake.clear()
            root.visibility = View.GONE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            root.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            settle()
            assertEquals(2, paints)
        } finally { wake.clear(); controller.close() }
    }
}
