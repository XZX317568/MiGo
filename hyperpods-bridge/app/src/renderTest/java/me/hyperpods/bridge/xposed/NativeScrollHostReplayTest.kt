package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.Parcelable
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceManager
import de.robv.android.xposed.XposedBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w360dp-h640dp-mdpi")
class NativeScrollHostReplayTest {
    class OldDerived(context: Context) : androidx.core.widget.NestedScrollView(context)
    class NewDerived(context: Context) : miuix.core.widget.NestedScrollView(context)
    // Give the recording reflection boundary an unambiguous nullable overload, like Xposed.
    class HostCategory(context: Context) : PreferenceCategory(context) {
        override fun setTitle(title: CharSequence?) { super.setTitle(title) }
    }
    class Manager {
        var restoreCalls = 0
        var resetCalls = 0
        fun onSaveInstanceState(): Parcelable = Bundle()
        fun onRestoreInstanceState(state: Parcelable) { restoreCalls++ }
        fun scrollToPosition(position: Int) { resetCalls++ }
    }
    class HostList(context: Context) : FrameLayout(context) {
        val layoutManager = Manager()
        fun stopScroll() = Unit
        fun setItemAnimator(animator: Any?) = Unit
    }
    class HostBar {
        var expandState = 1
        val height = 60
        fun resetCoordinateScrollView(view: View) = Unit
    }
    class HostFragment(val activity: Activity, val listView: HostList) {
        val preferenceManager = PreferenceManager(activity)
        val actionBar = HostBar()
        lateinit var home: Any
        fun setPreferenceScreen(screen: Any) {
            listView.layoutParams = listView.layoutParams.apply { height = if (screen === home) 1800 else 1000 }
        }
    }
    private class Fixture(kind: String, targetMatches: Boolean = true) : AutoCloseable {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get().apply { setTheme(androidx.appcompat.R.style.Theme_AppCompat) }
        val scroll: ViewGroup = when (kind) {
            "old" -> androidx.core.widget.NestedScrollView(activity)
            "new" -> miuix.core.widget.NestedScrollView(activity)
            "old-derived" -> OldDerived(activity)
            "new-derived" -> NewDerived(activity)
            else -> android.widget.ScrollView(activity)
        }
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val spring = miuix.springback.view.SpringBackLayout(activity)
        val header = FrameLayout(activity)
        val hiddenHeader = View(activity).apply { visibility = View.INVISIBLE }
        val list = HostList(activity)
        val listBranch = FrameLayout(activity)
        val footer = View(activity)
        val fragment = HostFragment(activity, list)
        val root = fragment.preferenceManager.createPreferenceScreen(activity)
        val navigator: NativePreferenceNavigator
        init {
            Settings.Global.putFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            content.addView(header, ViewGroup.LayoutParams(-1, 300))
            content.addView(hiddenHeader, ViewGroup.LayoutParams(-1, 30))
            listBranch.addView(list, ViewGroup.LayoutParams(-1, 1800))
            content.addView(listBranch)
            content.addView(footer, ViewGroup.LayoutParams(-1, 20))
            scroll.addView(content)
            spring.addView(scroll)
            spring.mTarget = if (targetMatches) scroll else View(activity)
            activity.setContentView(spring)
            fragment.home = root
            navigator = NativePreferenceNavigator(fragment, activity, root,
                Preference::class.java, HostCategory::class.java, {}, {})
            val groups = listOf("tone", "a11y").associateWith { key ->
                HostCategory(activity).apply {
                    this.key = key
                    root.addPreference(this)
                    addPreference(Preference(activity).apply { title = key })
                }
            }
            navigator.configure(groups, mapOf("tone" to "声音与播放", "a11y" to "无障碍"),
                0, linkedMapOf("tone" to listOf("tone"), "a11y" to listOf("a11y")), emptyMap())
            settle()
        }
        fun frame() {
            activity.window.decorView.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            activity.window.decorView.layout(0, 0, 360, 640)
            activity.window.decorView.viewTreeObserver.dispatchOnGlobalLayout()
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
        }
        fun settle() {
            repeat(4) {
                frame()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            }
        }
        // The recording Xposed boundary runs the real registered callback, then the real
        // framework dispatcher. No direct invocation of navigator gesture/restore logic.
        fun dispatch(action: Int, y: Float = 400f, elapsed: Long = 0, target: ViewGroup = scroll): Boolean {
            val now = android.os.SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now + elapsed, action, 100f, y, 0)
            return try {
                XposedBridge.invokeHooked(target.javaClass.getMethod("dispatchTouchEvent", MotionEvent::class.java),
                    target, event) as Boolean
            } finally { event.recycle() }
        }
        fun flag(name: String): Boolean = NativePreferenceNavigator::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.getBoolean(navigator)
        fun viewport(): Any? = NativePreferenceNavigator::class.java.getDeclaredMethod("discoverViewport")
            .apply { isAccessible = true }.invoke(navigator)
        fun reopen(): NativePreferenceNavigator {
            navigator.close()
            return NativePreferenceNavigator(fragment, activity, root,
                Preference::class.java, HostCategory::class.java, {}, {}).also { next ->
                val groups = listOf("tone", "a11y").associateWith { key ->
                    requireNotNull(root.findPreference<HostCategory>(key))
                }
                next.configure(groups, mapOf("tone" to "声音与播放", "a11y" to "无障碍"),
                    0, linkedMapOf("tone" to listOf("tone"), "a11y" to listOf("a11y")), emptyMap())
            }
        }
        override fun close() {
            navigator.close()
            Settings.Global.putFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            controller.pause().stop().destroy()
        }
    }

    private fun navValue(nav: NativePreferenceNavigator, name: String): Any? =
        NativePreferenceNavigator::class.java.getDeclaredField(name).apply { isAccessible = true }.get(nav)

    /** Capture the actual registered listener, not a replacement implementation of its guard. */
    private fun swapStarter(nav: NativePreferenceNavigator): android.view.ViewTreeObserver.OnPreDrawListener {
        val remover = requireNotNull(navValue(nav, "removeSwapStarter"))
        return remover.javaClass.declaredFields.mapNotNull { member ->
            member.isAccessible = true
            member.get(remover) as? android.view.ViewTreeObserver.OnPreDrawListener
        }.single()
    }

    /** Read actual API-35 VTO registrations; do not construct a stand-in restore callback. */
    private fun registeredPreDraws(observer: ViewTreeObserver): List<ViewTreeObserver.OnPreDrawListener> {
        val registrations = ViewTreeObserver::class.java.getDeclaredField("mOnPreDrawListeners")
            .apply { isAccessible = true }.get(observer) ?: return emptyList()
        val data = registrations.javaClass.getDeclaredField("mData")
            .apply { isAccessible = true }.get(registrations) as List<*>
        return data.filterIsInstance<ViewTreeObserver.OnPreDrawListener>().toList()
    }

    private fun savedReadingPosition(page: String = "home") = Bundle().apply {
        putStringArrayList("path", arrayListOf("home").also { if (page != "home") it += page })
        for (key in listOf("home", "tone")) {
            putParcelable("scroll:$key", Bundle())
            putInt("outer:$key", if (key == "home") 450 else 120)
        }
    }

    private fun registeredRestore(f: Fixture, nav: NativePreferenceNavigator): ViewTreeObserver.OnPreDrawListener {
        val observer = f.activity.window.decorView.viewTreeObserver
        val before = registeredPreDraws(observer)
        nav.restore(savedReadingPosition())
        return registeredPreDraws(observer).filter { added -> before.none { it === added } }.single()
    }

    @Test fun anAlreadyTakenRestorePreDrawCannotRevealOrRetireANewPageRestore(): Unit = Fixture("new").use { f ->
        val observer = f.activity.window.decorView.viewTreeObserver
        lateinit var oldRestore: ViewTreeObserver.OnPreDrawListener
        var replacementCancel: Any? = null
        var switched = false
        lateinit var switchBeforeOldRestore: ViewTreeObserver.OnPreDrawListener
        // Register before A. dispatchOnPreDraw() takes its CopyOnWriteArray before this
        // callback opens B, so removing A's registration cannot retract this delivery.
        switchBeforeOldRestore = ViewTreeObserver.OnPreDrawListener {
            observer.removeOnPreDrawListener(switchBeforeOldRestore)
            f.navigator.open("tone")
            replacementCancel = requireNotNull(navValue(f.navigator, "cancelPositionRestore"))
            assertEquals(0f, f.list.alpha, 0f)
            val y = f.scroll.scrollY
            val clip = f.scroll.clipChildren
            val listClip = f.list.clipChildren
            val restores = f.list.layoutManager.restoreCalls
            val resets = f.list.layoutManager.resetCalls
            oldRestore.onPreDraw() // A was a real VTO registration, already taken above.
            assertEquals("A cannot reveal B's hidden list", 0f, f.list.alpha, 0f)
            assertSame("A cannot clear B's touch/close cancellation", replacementCancel,
                navValue(f.navigator, "cancelPositionRestore"))
            assertEquals(y, f.scroll.scrollY)
            assertEquals(clip, f.scroll.clipChildren)
            assertEquals(listClip, f.list.clipChildren)
            assertEquals(restores, f.list.layoutManager.restoreCalls)
            assertEquals(resets, f.list.layoutManager.resetCalls)
            switched = true
            true
        }
        observer.addOnPreDrawListener(switchBeforeOldRestore)
        try {
            oldRestore = registeredRestore(f, f.navigator)
            assertEquals(0f, f.list.alpha, 0f)
            observer.dispatchOnPreDraw() // Also delivers A naturally after the switcher.
            assertTrue(switched)
            assertEquals(0f, f.list.alpha, 0f)
            assertSame(replacementCancel, navValue(f.navigator, "cancelPositionRestore"))
            f.dispatch(MotionEvent.ACTION_DOWN)
            assertEquals("B's real touch cancellation must still reveal it", 1f, f.list.alpha, 0f)
            assertNull(navValue(f.navigator, "cancelPositionRestore"))
            f.scroll.scrollTo(0, 100)
            f.settle()
            assertEquals("neither A nor B may pull against the touch", 100, f.scroll.scrollY)
            f.dispatch(MotionEvent.ACTION_CANCEL)
        } finally { observer.removeOnPreDrawListener(switchBeforeOldRestore) }
    }

    @Test fun anAlreadyTakenRestorePreDrawCannotTouchAReopenedNavigatorsHiddenRestore() = Fixture("new").use { f ->
        val observer = f.activity.window.decorView.viewTreeObserver
        lateinit var oldRestore: ViewTreeObserver.OnPreDrawListener
        var reopened: NativePreferenceNavigator? = null
        var replacementCancel: Any? = null
        var switched = false
        lateinit var reopenBeforeOldRestore: ViewTreeObserver.OnPreDrawListener
        reopenBeforeOldRestore = ViewTreeObserver.OnPreDrawListener {
            observer.removeOnPreDrawListener(reopenBeforeOldRestore)
            val next = f.reopen().also { reopened = it }
            next.restore(savedReadingPosition("tone"))
            replacementCancel = requireNotNull(navValue(next, "cancelPositionRestore"))
            assertEquals(0f, f.list.alpha, 0f)
            val y = f.scroll.scrollY
            val clip = f.scroll.clipChildren
            val listClip = f.list.clipChildren
            val restores = f.list.layoutManager.restoreCalls
            val resets = f.list.layoutManager.resetCalls
            oldRestore.onPreDraw()
            assertEquals("closed A cannot reveal the reopened owner's list", 0f, f.list.alpha, 0f)
            assertSame(replacementCancel, navValue(next, "cancelPositionRestore"))
            assertEquals(y, f.scroll.scrollY)
            assertEquals(clip, f.scroll.clipChildren)
            assertEquals(listClip, f.list.clipChildren)
            assertEquals(restores, f.list.layoutManager.restoreCalls)
            assertEquals(resets, f.list.layoutManager.resetCalls)
            switched = true
            true
        }
        observer.addOnPreDrawListener(reopenBeforeOldRestore)
        try {
            oldRestore = registeredRestore(f, f.navigator)
            assertEquals(0f, f.list.alpha, 0f)
            observer.dispatchOnPreDraw()
            val next = requireNotNull(reopened)
            assertTrue(switched)
            assertEquals(0f, f.list.alpha, 0f)
            assertSame(replacementCancel, navValue(next, "cancelPositionRestore"))
            val beforeCompletion = f.list.layoutManager.restoreCalls
            f.settle()
            assertTrue("B must still run its real restore", f.list.layoutManager.restoreCalls > beforeCompletion)
            assertEquals(1f, f.list.alpha, 0f)
            assertEquals(120, f.scroll.scrollY)
            next.restore(savedReadingPosition("tone"))
            assertEquals(0f, f.list.alpha, 0f)
            next.close()
            assertEquals("the current owner's close still restores host visibility", 1f, f.list.alpha, 0f)
            assertNull(navValue(next, "cancelPositionRestore"))
        } finally {
            observer.removeOnPreDrawListener(reopenBeforeOldRestore)
            reopened?.close()
        }
    }

    @Test fun aSecondAnimatedPageRetiresThePendingStarterAndSnapshot() = Fixture("new").use { f ->
        Settings.Global.putFloat(f.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val windowRoot = f.activity.findViewById<View>(android.R.id.content)
        val parent = windowRoot.parent as ViewGroup
        val originalClip = parent.clipChildren
        f.navigator.open("tone")
        val oldStarter = swapStarter(f.navigator)
        val oldOverlay = navValue(f.navigator, "swapOverlay") as View
        val oldSnapshot = navValue(f.navigator, "swapSnapshot") as android.graphics.Bitmap
        shadowOf(Looper.getMainLooper()).idle()
        f.navigator.open("a11y")
        val newOverlay = navValue(f.navigator, "swapOverlay")
        val newSnapshot = navValue(f.navigator, "swapSnapshot") as android.graphics.Bitmap
        val newTranslation = windowRoot.translationX
        assertTrue("the new root is waiting to slide in", newTranslation > 0f)
        assertNull(oldOverlay.parent)
        assertTrue("the replaced pre-draw snapshot is released immediately", oldSnapshot.isRecycled)
        oldStarter.onPreDraw()
        assertEquals("an already-dispatched stale starter cannot reset the new owner", newTranslation, windowRoot.translationX, 0f)
        assertSame(newOverlay, navValue(f.navigator, "swapOverlay"))
        assertFalse(newSnapshot.isRecycled)
        assertEquals(listOf("home", "tone", "a11y"), f.navigator.save().getStringArrayList("path"))
        f.settle()
        assertEquals(0f, windowRoot.translationX, 0f)
        assertNull(navValue(f.navigator, "swapOverlay"))
        assertTrue(newSnapshot.isRecycled)
        assertEquals(originalClip, parent.clipChildren)
        assertEquals(1f, f.list.alpha, 0f)
    }

    @Test fun anOldAnimationEndCannotResetANewerReverseTransition() {
        val wasPaused = org.robolectric.shadows.ShadowChoreographer.isPaused()
        val previousFrameDelay = org.robolectric.shadows.ShadowChoreographer.getFrameDelay()
        try {
            // Looper idling alone does not stop Robolectric's independent auto-vsync clock.
            org.robolectric.shadows.ShadowChoreographer.setPaused(true)
            org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            Fixture("new").use { f ->
                Settings.Global.putFloat(f.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
                val windowRoot = f.activity.findViewById<View>(android.R.id.content)
                f.navigator.open("tone"); f.frame()
                val oldAnimation = navValue(f.navigator, "runningTransition") as android.animation.AnimatorSet
                val oldEndActions = oldAnimation.listeners.orEmpty().toList()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
                assertSame("80ms still belongs to the same transition", oldAnimation,
                    navValue(f.navigator, "runningTransition"))
                assertTrue("the real transition remains in flight at 80ms",
                    oldAnimation.isStarted && oldAnimation.isRunning)
                assertTrue("the first transition has a real presentation offset", windowRoot.translationX > 0f)
                assertTrue(f.navigator.back())
                val newOverlay = navValue(f.navigator, "swapOverlay")
                val reverseTranslation = windowRoot.translationX
                assertTrue("back is accepted while the forward animation is still running", reverseTranslation < 0f)
                oldEndActions.forEach { it.onAnimationEnd(oldAnimation) }
                assertEquals(reverseTranslation, windowRoot.translationX, 0f)
                assertSame(newOverlay, navValue(f.navigator, "swapOverlay"))
                assertTrue(f.flag("animatingSwap"))
                f.settle()
                assertTrue(f.navigator.isHome)
                assertEquals(0f, windowRoot.translationX, 0f)
                assertNull(navValue(f.navigator, "swapOverlay"))
                assertEquals(View.VISIBLE, f.header.visibility)
            }
        } finally {
            org.robolectric.shadows.ShadowChoreographer.setFrameDelay(previousFrameDelay)
            org.robolectric.shadows.ShadowChoreographer.setPaused(wasPaused)
        }
    }

    @Test fun closeAndReopenLeaveNoOldStarterOrLateRestoreOverTheNewRoot(): Unit = Fixture("new").use { f ->
        Settings.Global.putFloat(f.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        f.navigator.open("tone")
        val oldStarter = swapStarter(f.navigator)
        val oldSnapshot = navValue(f.navigator, "swapSnapshot") as android.graphics.Bitmap
        val reopened = f.reopen()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            reopened.open("a11y")
            val windowRoot = f.activity.findViewById<View>(android.R.id.content)
            val newTranslation = windowRoot.translationX
            val newOverlay = navValue(reopened, "swapOverlay")
            oldStarter.onPreDraw()
            assertTrue(oldSnapshot.isRecycled)
            assertEquals(newTranslation, windowRoot.translationX, 0f)
            assertSame(newOverlay, navValue(reopened, "swapOverlay"))
            f.frame()
            f.dispatch(MotionEvent.ACTION_DOWN)
            f.scroll.scrollTo(0, 120)
            f.settle() // Includes all of the old navigator's 250/500/800ms restore callbacks.
            assertEquals("old restore callbacks cannot take over the reopened page", 120, f.scroll.scrollY)
            assertEquals(listOf("home", "a11y"), reopened.save().getStringArrayList("path"))
            assertEquals(0f, windowRoot.translationX, 0f)
            assertEquals(1f, f.list.alpha, 0f)
            assertNull(navValue(reopened, "swapOverlay"))
            f.dispatch(MotionEvent.ACTION_CANCEL)
        } finally { reopened.close() }
    }

    @Test fun oldContainerIsStillRecognizedWhenBothClassesExist() = Fixture("old").use {
        assertNotNull(Class.forName("miuix.core.widget.NestedScrollView"))
        assertNotNull(it.viewport())
    }
    @Test fun newContainerIsRecognizedWhenBothClassesExist() = Fixture("new").use {
        assertNotNull(Class.forName("androidx.core.widget.NestedScrollView"))
        assertNotNull(it.viewport())
    }
    @Test fun oldSubclassIsRecognized() = Fixture("old-derived").use { assertNotNull(it.viewport()) }
    @Test fun newSubclassIsRecognized() = Fixture("new-derived").use { assertNotNull(it.viewport()) }
    @Test fun unrelatedScrollContainerIsNotGuessedOrHidden() = Fixture("unknown").use {
        assertNull(it.viewport())
        it.navigator.open("tone"); it.settle()
        assertEquals(View.VISIBLE, it.header.visibility)
        assertEquals(View.VISIBLE, it.footer.visibility)
    }

    private fun roundTrip(kind: String) = Fixture(kind).use { f ->
        f.scroll.scrollTo(0, 450)
        val homeY = f.scroll.scrollY
        assertTrue(homeY > 0)
        repeat(2) {
            for (key in listOf("tone", "a11y")) {
                f.navigator.open(key); f.settle()
                assertFalse(f.navigator.isHome)
                assertEquals("$kind $key header", View.GONE, f.header.visibility)
                assertEquals(View.GONE, f.hiddenHeader.visibility)
                assertEquals("Only preceding siblings belong to home", View.VISIBLE, f.footer.visibility)
                assertEquals("First visit must not inherit home scroll", 0, f.scroll.scrollY)
                assertTrue(f.navigator.back()); f.settle()
                assertEquals(homeY, f.scroll.scrollY)
                assertEquals(View.VISIBLE, f.header.visibility)
                assertEquals(View.INVISIBLE, f.hiddenHeader.visibility)
            }
        }
        f.navigator.open("tone"); f.settle(); f.navigator.close()
        assertEquals(View.VISIBLE, f.header.visibility)
        assertEquals(View.INVISIBLE, f.hiddenHeader.visibility)
    }
    @Test fun oldPagesHideAndRestoreHeadersAndReadingPosition() = roundTrip("old")
    @Test fun newPagesHideAndRestoreHeadersAndReadingPosition() = roundTrip("new")

    private fun touchWins(kind: String) = Fixture(kind).use { f ->
        f.navigator.open("tone")
        f.dispatch(MotionEvent.ACTION_DOWN, 200f)
        f.scroll.scrollTo(0, 120)
        f.settle()
        assertEquals("Late correction must not take over the user's scroll", 120, f.scroll.scrollY)
    }
    @Test fun oldTouchCancelsLateRestore() = touchWins("old")
    @Test fun newTouchCancelsLateRestore() = touchWins("new")

    private fun clickableRowDrag(kind: String, returning: Boolean = false) = Fixture(kind).use { f ->
        f.list.isClickable = true
        if (returning) f.scroll.scrollTo(0, 450)
        f.navigator.open("tone")
        if (returning) { f.settle(); f.navigator.back() }
        f.frame()
        f.dispatch(MotionEvent.ACTION_DOWN)
        f.dispatch(MotionEvent.ACTION_MOVE, 350f, 16)
        f.dispatch(MotionEvent.ACTION_MOVE, 240f, 32)
        val dragged = f.scroll.scrollY
        assertTrue("The framework must really scroll", dragged > 0)
        f.settle()
        assertEquals("Late restoration must not overwrite a drag started on a clickable row", dragged, f.scroll.scrollY)
        assertTrue(f.flag("restoreUserTouched"))
        assertTrue(f.flag("pageScrolled"))
        f.dispatch(MotionEvent.ACTION_CANCEL, 240f, 1000)
        if (!returning) {
            f.navigator.back(); f.settle()
            f.navigator.open("tone"); f.settle()
            assertEquals("The actual user position is saved for re-entry", dragged, f.scroll.scrollY)
        }
    }
    @Test fun oldClickableRowDragCancelsLateRestore() = clickableRowDrag("old")
    @Test fun newClickableRowDragCancelsLateRestore() = clickableRowDrag("new")
    @Test fun oldDerivedClickableRowDragCancelsLateRestore() = clickableRowDrag("old-derived")
    @Test fun newDerivedClickableRowDragCancelsLateRestore() = clickableRowDrag("new-derived")
    @Test fun oldClickableRowDragWinsOnReturnHome() = clickableRowDrag("old", returning = true)
    @Test fun newClickableRowDragWinsOnReturnHome() = clickableRowDrag("new", returning = true)

    @Test fun childOwningTheWholeGestureStillCancelsRestoration() = Fixture("new").use { f ->
        val received = arrayListOf<Int>()
        f.list.setOnTouchListener { view, event ->
            received += event.actionMasked
            view.parent.requestDisallowInterceptTouchEvent(true)
            true
        }
        f.navigator.open("tone"); f.frame()
        assertTrue(f.dispatch(MotionEvent.ACTION_DOWN))
        assertTrue("Observe before a child can claim DOWN", f.flag("restoreUserTouched"))
        assertTrue(f.dispatch(MotionEvent.ACTION_MOVE, 240f, 32))
        f.settle()
        assertTrue(f.dispatch(MotionEvent.ACTION_UP, 240f, 1000))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), received)
    }

    @Test fun tappingAChildStillClicksOnceWithoutSavingAScroll() = Fixture("new").use { f ->
        var clicks = 0
        f.list.setOnClickListener { clicks++ }
        f.navigator.open("tone"); f.frame()
        assertTrue(f.dispatch(MotionEvent.ACTION_DOWN))
        assertTrue(f.dispatch(MotionEvent.ACTION_UP, elapsed = 32))
        f.settle()
        assertEquals(1, clicks)
        assertFalse("A tap must not be stored as a scrolled page", f.flag("pageScrolled"))
    }

    @Test fun hostTouchListenerIsPreservedAndUnrelatedInstancesAreIgnored() = Fixture("new").use { f ->
        var hostDowns = 0
        f.scroll.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) hostDowns++
            false
        }
        f.navigator.open("tone"); f.frame()
        val other = miuix.core.widget.NestedScrollView(f.activity)
        f.dispatch(MotionEvent.ACTION_DOWN, target = other)
        assertFalse(f.flag("restoreUserTouched"))
        f.dispatch(MotionEvent.ACTION_DOWN)
        assertEquals("Do not replace the host's OnTouchListener", 1, hostDowns)
        assertTrue(f.flag("restoreUserTouched"))
        f.dispatch(MotionEvent.ACTION_CANCEL)
        val dispatch = f.scroll.javaClass.getMethod("dispatchTouchEvent", MotionEvent::class.java)
        assertTrue(XposedBridge.hooks.containsKey(dispatch))
        f.navigator.close()
        assertFalse("The instance hook must be removed on close", XposedBridge.hooks.containsKey(dispatch))
        f.dispatch(MotionEvent.ACTION_DOWN)
        assertEquals("Closing must also leave the host listener alone", 2, hostDowns)
    }

    @Test fun newHostRetainsItsUpdatedInsetOnReturn() = Fixture("new").use { f ->
        val scroll = f.scroll as miuix.core.widget.NestedScrollView
        scroll.onContentInsetChanged(Rect(0, 60, 0, 0))
        f.navigator.open("tone"); f.settle()
        scroll.onContentInsetChanged(Rect(0, 90, 0, 0))
        f.navigator.back(); f.settle()
        assertEquals(90, scroll.paddingTop)
        assertTrue(scroll.aborts > 0)
    }

    private fun shortPageRoundTrip(kind: String) = Fixture(kind).use { f ->
        f.spring.mSpringBackMode = 2 // Restore the host's choice, not an assumed 3.
        f.navigator.open("tone"); f.settle()
        assertEquals("Long page keeps its edge spring", 2, f.spring.mSpringBackMode)
        f.list.layoutParams = f.list.layoutParams.apply { height = 150 }
        f.settle()
        assertEquals("A short detail page must not elastically drag", 0, f.spring.mSpringBackMode)
        assertTrue("Do not disable controls or nested scrolling", f.scroll.isEnabled)
        f.list.layoutParams = f.list.layoutParams.apply { height = 1400 }
        f.settle()
        assertEquals("Dynamic content can become scrollable", 2, f.spring.mSpringBackMode)
        f.list.layoutParams = f.list.layoutParams.apply { height = 150 }
        f.settle()
        assertEquals(0, f.spring.mSpringBackMode)
        f.navigator.back(); f.settle()
        assertEquals("Home always retains the original spring", 2, f.spring.mSpringBackMode)
        f.navigator.open("a11y"); f.settle()
        f.list.layoutParams = f.list.layoutParams.apply { height = 150 }
        f.settle()
        assertEquals(0, f.spring.mSpringBackMode)
        f.navigator.close()
        assertEquals("Closing restores the host even while on a short page", 2, f.spring.mSpringBackMode)
        f.spring.mSpringBackMode = 1
        f.settle()
        assertEquals("No listener survives close", 1, f.spring.mSpringBackMode)
    }
    @Test fun oldShortPageDisablesOnlyTheSpringAndRestoresIt() = shortPageRoundTrip("old")
    @Test fun newShortPageDisablesOnlyTheSpringAndRestoresIt() = shortPageRoundTrip("new")
    @Test fun derivedOldShortPageUsesTheSamePolicy() = shortPageRoundTrip("old-derived")
    @Test fun derivedNewShortPageUsesTheSamePolicy() = shortPageRoundTrip("new-derived")

    @Test fun shortPageMustAccountForTheActualHostInsets() = Fixture("new").use { f ->
        f.navigator.open("tone"); f.settle()
        f.list.layoutParams = f.list.layoutParams.apply { height = 450 }
        f.settle()
        assertEquals(0, f.spring.mSpringBackMode)
        (f.scroll as miuix.core.widget.NestedScrollView).onContentInsetChanged(Rect(0, 250, 0, 0))
        f.settle()
        assertEquals("Reduced viewport needs real scrolling and edge spring", 3, f.spring.mSpringBackMode)
    }

    @Test fun unsupportedScrollDoesNotChangeSpringMode() = Fixture("unknown").use { f ->
        f.navigator.open("tone"); f.settle()
        f.list.layoutParams = f.list.layoutParams.apply { height = 150 }
        f.settle()
        assertEquals(3, f.spring.mSpringBackMode)
    }

    @Test fun springWithAnotherTargetIsNotChanged() = Fixture("new", targetMatches = false).use { f ->
        f.navigator.open("tone"); f.settle()
        f.list.layoutParams = f.list.layoutParams.apply { height = 150 }
        f.settle()
        assertEquals(3, f.spring.mSpringBackMode)
    }

    @Test fun alreadyDisabledHostSpringIsNotEnabledOnReturn() = Fixture("old").use { f ->
        f.spring.mSpringBackMode = 0
        f.navigator.open("tone"); f.settle()
        f.list.layoutParams = f.list.layoutParams.apply { height = 150 }
        f.settle()
        f.navigator.back(); f.settle()
        assertEquals(0, f.spring.mSpringBackMode)
    }
}
