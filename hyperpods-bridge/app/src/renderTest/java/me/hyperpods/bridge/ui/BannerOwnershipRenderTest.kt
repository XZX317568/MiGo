package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.animation.TimeInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import java.time.Duration
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.widget.ModeVisuals
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

/**
 * 临时状态横幅的**真实范围**回归网（A1 第一段：只改测试，不碰生产）。
 *
 * 横幅是挂在 overlay root 上的一独立 TextView，不在这两个页面行里 —— 原断言查「行内 TextView」，
 * 既读不到横幅，也无法证明它真的可见。这里只做测试侧三件事：查真实根、对真实根 measure/layout、
 * 画含横幅的根；不给 main 加 reset/hide/test API，也不调用尚不存在的清理入口。
 */
internal object BannerScope {
    private const val BANNER_GRAVITY = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL

    /** 只在挂载时捕获生产实际父；detach 后不得重新按 anchor 定位。 */
    fun overlayParentOf(anchor: View): FrameLayout {
        assertTrue("capture the overlay parent before detaching the anchor", anchor.isAttachedToWindow)
        (anchor.rootView as? FrameLayout)?.let { return it }
        var context = anchor.context
        while (context is android.content.ContextWrapper) {
            if (context is Activity) return requireNotNull(context.window.decorView as? FrameLayout)
            context = context.baseContext
        }
        error("Missing overlay parent: root=${anchor.rootView.javaClass.name}, context=${anchor.context.javaClass.name}")
    }

    /** 精确 49，直接父；默认 gravity=-1 的模式标签不能冒充横幅。 */
    fun bannersIn(parent: FrameLayout): List<TextView> =
        (0 until parent.childCount).mapNotNull { parent.getChildAt(it) as? TextView }
            .filter { (it.layoutParams as? FrameLayout.LayoutParams)?.gravity == BANNER_GRAVITY }

    fun banners(activity: Activity): List<TextView> =
        bannersIn(requireNotNull(activity.window.decorView as? FrameLayout))

    /** 只用于文本/存在性；不据此宣称已完成淡入或可读。 */
    fun textsIn(parent: FrameLayout): List<String> =
        bannersIn(parent).filter { it.isShown }.map { it.text.toString() }

    fun texts(activity: Activity): List<String> =
        textsIn(requireNotNull(activity.window.decorView as? FrameLayout))

    /** 对真实 decor 父布局，不手工 measure/layout 横幅子节点。 */
    fun fit(activity: Activity, widthPx: Int, heightPx: Int = 0) {
        val decor = activity.window.decorView
        val width = widthPx.coerceAtLeast(1)
        val height = if (heightPx > 0) heightPx else decor.height.takeIf { it > 0 } ?: width * 2
        repeat(2) {
            decor.requestLayout()
            decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, width, height)
        }
    }

    /** 同帧可见/不可见对照：像素只证明画出，不替代真机可读性验收。 */
    fun assertRendered(activity: Activity, anchor: View, banner: TextView, shownAt: Long) {
        val parent = overlayParentOf(anchor)
        val decor = activity.window.decorView
        org.junit.Assert.assertSame("this fixture's production overlay must be decor", decor, parent)
        org.junit.Assert.assertSame("the real overlay parent must own the banner", parent, banner.parent)
        assertTrue("banner must be laid out by its parent", banner.isLaidOut && banner.width > 0 && banner.height > 0)
        assertTrue("banner bounds must stay inside the parent", banner.left >= 0 && banner.top >= 0 &&
            banner.right <= parent.width && banner.bottom <= parent.height)
        assertTrue("fade-in must finish naturally: alpha=${banner.alpha}", banner.alpha >= 0.99f)
        assertEquals("fade-in translation must finish", 0f, banner.translationY, 0.01f)
        val elapsed = SystemClock.uptimeMillis() - shownAt
        assertTrue("evidence must stay inside the hold: elapsed=$elapsed", elapsed in 200L..2600L)
        val width = decor.width
        val height = decor.height
        assertTrue("decor must have positive drawing dimensions", width > 0 && height > 0)
        fun pixels(): IntArray {
            val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                decor.draw(android.graphics.Canvas(bitmap))
                return IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
            } finally { bitmap.recycle() }
        }
        assertEquals(View.VISIBLE, banner.visibility)
        val shown = pixels()
        val hidden = try {
            banner.visibility = View.INVISIBLE
            pixels()
        } finally { banner.visibility = View.VISIBLE }
        val location = IntArray(2).also { banner.getLocationInWindow(it) }
        val origin = IntArray(2).also { decor.getLocationInWindow(it) }
        val left = location[0] - origin[0]
        val top = location[1] - origin[1]
        val right = left + banner.width
        val bottom = top + banner.height
        var changed = 0
        var inside = 0
        for (y in 0 until height) for (x in 0 until width) {
            if (shown[y * width + x] != hidden[y * width + x]) {
                changed++
                if (x in left until right && y in top until bottom) inside++
            }
        }
        val outside = changed - inside
        println("BANNER_RENDER alpha=${banner.alpha} elapsedMs=$elapsed size=${width}x$height changed=$changed inside=$inside outside=$outside bounds=$left,$top,$right,$bottom")
        assertTrue("banner must actually be painted: changed=$changed", changed >= 2_000)
        assertTrue("at least 95% of changes must be inside the banner: inside=$inside/$changed", inside.toLong() * 100 >= changed.toLong() * 95)
        assertTrue("outside changes must be less than 0.5% of the frame: outside=$outside", outside.toLong() * 200 < width.toLong() * height)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BannerOwnershipRenderTest {
    private val controllers = ArrayList<ActivityController<Activity>>()

    @Before fun useExplicitFrameClock() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    @After fun closeAll() {
        HpControlBus.attach(null)
        for (controller in controllers.asReversed()) controller.close()
        controllers.clear()
    }

    private fun advance(ms: Long) {
        val deadline = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(
                minOf(16L, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)
        }
        assertEquals("only explicit frame steps advance the test clock", deadline, SystemClock.uptimeMillis())
    }

    private class Source : ListeningRowSource, AdaptiveStrengthSource {
        @Volatile var mode = NoiseMode.ADAPTIVE
        @Volatile var pending = false
        @Volatile var failure: ModeRequestFeedback.Failure? = null
        override val strength: AdaptiveStrengthSource = this
        override fun state() = ListeningRowState(true, true, true, mode,
            modePending = pending, modeFailure = failure)
        override fun select(mode: Int): Boolean { this.mode = mode; return true }
        override fun active() = mode == NoiseMode.ADAPTIVE
        override fun value() = 50
        override fun session() = 1L to "banner-ownership"
        override fun write(value: Int): Int = 0
    }

    /** 真实 Activity content 页；挂窗后断言 anchor 的实际 overlay 父，而不猜 content/decor。 */
    private fun page(): Triple<Activity, IosSegmented, Source> {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        val source = Source()
        val row = IosSegmented(activity).apply { useExternalSource(source) }
        val root = FrameLayout(activity).apply {
            addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        activity.setContentView(root)
        advance(16)
        assertTrue("the page row must really be attached", row.isAttachedToWindow)
        org.junit.Assert.assertSame("this mounted fixture must use the actual decor overlay",
            activity.window.decorView, BannerScope.overlayParentOf(row))
        row.refresh()
        return Triple(activity, row, source)
    }

    @Test fun pendingStateAddsNoBannerAndNoRowFooter() {
        val (activity, row, source) = page()
        source.pending = true
        row.refresh()
        advance(64)
        assertTrue("pending must not raise a banner: ${BannerScope.texts(activity)}",
            BannerScope.banners(activity).isEmpty())
        val pendingCopy = activity.getString(R.string.notification_card_pending,
            activity.getString(ModeVisuals.labelRes(NoiseMode.ADAPTIVE)))
        assertTrue("the row must not keep a permanent pending footer",
            descendants(row).filterIsInstance<TextView>().none {
                it.isShown && it.text.toString() == pendingCopy
            })
    }

    @Test fun retryPendingClearsTheOldFailureAndTheSameFailureCanShowAgain() {
        val (activity, row, source) = page()
        val parent = BannerScope.overlayParentOf(row)
        val copy = activity.getString(R.string.mode_change_unconfirmed)
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        row.refresh()
        advance(200)
        assertEquals("the original failure must really be present; texts=${BannerScope.textsIn(parent)}",
            listOf(copy), BannerScope.textsIn(parent))

        source.pending = true
        row.refresh()
        advance(200)
        assertTrue("the captured overlay must remain attached during retry", parent.isAttachedToWindow)
        assertTrue("pending must revoke its old structural failure before 1.3s; bannerCount=${BannerScope.bannersIn(parent).size}; texts=${BannerScope.textsIn(parent)}",
            BannerScope.bannersIn(parent).isEmpty())

        source.pending = false
        // Same text and same owner: clearing the dedup state must permit the next failure.
        row.refresh()
        advance(200)
        assertEquals("the next identical failure must create exactly one banner",
            1, BannerScope.bannersIn(parent).size)
        assertEquals(listOf(copy), BannerScope.textsIn(parent))
        row.refresh()
        advance(200)
        assertEquals("repeated refresh of the new failure must not stack or re-arm it",
            1, BannerScope.bannersIn(parent).size)
        advance(3_000)
        assertTrue("the re-shown failure must still retire on its own original hold; texts=${BannerScope.textsIn(parent)}",
            BannerScope.bannersIn(parent).isEmpty())
    }

    @Test fun repeatedRefreshDoesNotStackBanners() {
        val (activity, row, source) = page()
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        row.refresh()
        advance(64)
        assertEquals("one failure must show exactly one banner",
            1, BannerScope.banners(activity).size)
        row.refresh()
        row.refresh()
        advance(64)
        assertEquals("repeated refresh must not stack banners",
            1, BannerScope.banners(activity).size)
        assertEquals(listOf(activity.getString(R.string.mode_change_unconfirmed)),
            BannerScope.texts(activity))
    }

    @Test fun failureBannerHidesOnItsOwnHoldWindowWithoutBeingExtended() {
        val (activity, row, source) = page()
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        val copy = activity.getString(R.string.mode_change_unconfirmed)
        row.refresh()
        advance(64)
        assertEquals("the failure banner must be on screen before we time it",
            listOf(copy), BannerScope.texts(activity))
        // 1.5s 处再刷同一状态：去重后不得重新计时（不无故续期）。
        advance(1_500)
        row.refresh()
        advance(64)
        assertEquals("a repeated refresh must not re-arm the hold", listOf(copy), BannerScope.texts(activity))
        // 越过原始 3000ms + 淡出后必须自己消失（本用例是唯一允许等 3 秒的地方）。
        advance(1_900)
        assertTrue("the banner must retire on its own hold window: ${BannerScope.texts(activity)}",
            BannerScope.banners(activity).isEmpty())
    }

    @Test fun anotherWindowKeepsItsOwnBannerAndEachRetiresOnItsOwnHold() {
        val (first, firstRow, firstSource) = page()
        val (second, secondRow, secondSource) = page()
        val firstParent = BannerScope.overlayParentOf(firstRow)
        val secondParent = BannerScope.overlayParentOf(secondRow)
        org.junit.Assert.assertSame(first.window.decorView, firstParent)
        org.junit.Assert.assertSame(second.window.decorView, secondParent)
        org.junit.Assert.assertNotSame(firstParent, secondParent)
        firstSource.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        firstRow.refresh()
        advance(64)
        assertEquals("first page must own a banner",
            listOf(first.getString(R.string.mode_change_unconfirmed)), BannerScope.textsIn(firstParent))
        advance(1_000)
        secondSource.failure = ModeRequestFeedback.Failure.SEND_FAILED
        secondRow.refresh()
        advance(64)
        assertEquals("the new page must own its own failure banner",
            listOf(second.getString(R.string.mode_change_send_failed)), BannerScope.textsIn(secondParent))
        assertEquals("another root must not disturb the first banner",
            listOf(first.getString(R.string.mode_change_unconfirmed)), BannerScope.textsIn(firstParent))
        advance(2_100)
        assertTrue("the first banner must retire on its own hold: ${BannerScope.textsIn(firstParent)}",
            BannerScope.bannersIn(firstParent).isEmpty())
        assertEquals("the second root must keep its independent hold",
            listOf(second.getString(R.string.mode_change_send_failed)), BannerScope.textsIn(secondParent))
        advance(1_200)
        assertTrue("the second banner must also retire on its own hold", BannerScope.bannersIn(secondParent).isEmpty())
    }

    @Test fun detachingTheOwnerClearsOnlyItsBannerBeforeTheHoldExpires() {
        val (activity, row, source) = page()
        val (otherActivity, otherRow, otherSource) = page()
        val parent = BannerScope.overlayParentOf(row)
        val otherParent = BannerScope.overlayParentOf(otherRow)
        org.junit.Assert.assertSame(activity.window.decorView, parent)
        org.junit.Assert.assertSame(otherActivity.window.decorView, otherParent)
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        row.refresh()
        advance(64)
        assertEquals("the departing page must own a banner before detach", 1, BannerScope.bannersIn(parent).size)
        otherSource.failure = ModeRequestFeedback.Failure.SEND_FAILED
        otherRow.refresh()
        advance(64)
        assertEquals("the other page must also own a banner", 1, BannerScope.bannersIn(otherParent).size)
        (row.parent as ViewGroup).removeView(row)
        org.junit.Assert.assertFalse(row.isAttachedToWindow)
        advance(200)
        assertTrue("the captured overlay must remain attached after the row leaves", parent.isAttachedToWindow)
        assertTrue("detach must remove the structural banner before 1.3s: ${BannerScope.textsIn(parent)}",
            BannerScope.bannersIn(parent).isEmpty())
        assertEquals("detach must not clear another root", 1, BannerScope.bannersIn(otherParent).size)
        advance(1_000)
        assertTrue(BannerScope.bannersIn(parent).isEmpty())
        assertEquals("the other root is still before its own hold", 1, BannerScope.bannersIn(otherParent).size)
    }

    @Test fun reattachingTheSameOwnerShowsTheRetainedFailureOnce() {
        val (activity, row, source) = page()
        val parent = BannerScope.overlayParentOf(row)
        org.junit.Assert.assertSame(activity.window.decorView, parent)
        val rowParent = row.parent as ViewGroup
        val params = row.layoutParams
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        row.refresh()
        advance(64)
        assertEquals(1, BannerScope.bannersIn(parent).size)
        rowParent.removeView(row)
        advance(200)
        assertTrue("detach must remove the old structural banner", BannerScope.bannersIn(parent).isEmpty())
        rowParent.addView(row, params)
        advance(200)
        assertTrue(row.isAttachedToWindow)
        org.junit.Assert.assertSame(parent, BannerScope.overlayParentOf(row))
        assertEquals("reattachment must show the still-valid failure once", 1, BannerScope.bannersIn(parent).size)
        row.refresh()
        advance(200)
        assertEquals("reattachment must not disable deduplication", 1, BannerScope.bannersIn(parent).size)
    }

    @Test fun lateDetachOfTheOldAnchorKeepsTheNewBanner() {
        val (activity, row, _) = page()
        val other = IosSegmented(activity).apply { useExternalSource(Source()) }
        (row.parent as ViewGroup).addView(other, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        advance(16)
        ModeStatusBanner.show(row, activity.getString(R.string.mode_change_unconfirmed))
        advance(64)
        ModeStatusBanner.show(other, activity.getString(R.string.mode_change_send_failed))
        advance(64)
        assertEquals("the newer owner's banner must be the visible one",
            listOf(activity.getString(R.string.mode_change_send_failed)), BannerScope.texts(activity))
        // 旧 anchor 晚些才 detach：不得清掉新 anchor 的提示。
        (row.parent as ViewGroup).removeView(row)
        advance(64)
        assertEquals("a late detach of the old anchor must not clear the new banner",
            listOf(activity.getString(R.string.mode_change_send_failed)), BannerScope.texts(activity))
    }

    @Test fun oldTimerDoesNotDismissTheNewBanner() {
        val (activity, row, _) = page()
        ModeStatusBanner.show(row, activity.getString(R.string.mode_change_unconfirmed))
        advance(64)
        advance(1_000)
        ModeStatusBanner.show(row, activity.getString(R.string.mode_change_send_failed))
        advance(64)
        // 越过第一条提示原本的 3000ms 到期点，但还没到第二条的。
        advance(2_000)
        assertEquals("an old hold timer must not dismiss the newer banner",
            listOf(activity.getString(R.string.mode_change_send_failed)), BannerScope.texts(activity))
    }

    @Test fun closingTheWindowDefersStructuralRemovalUntilAfterDetachTraversal() {
        val (activity, row, source) = page()
        val parent = BannerScope.overlayParentOf(row)
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        row.refresh()
        advance(216)
        val banner = BannerScope.bannersIn(parent).single()
        assertEquals(View.VISIBLE, banner.visibility)
        val controller = controllers.single()

        // Real WindowManager/ViewRootImpl teardown must complete without mutating
        // the decor children array while Android is dispatching detach.
        controller.close()
        controllers.remove(controller)
        org.junit.Assert.assertFalse(parent.isAttachedToWindow)
        assertEquals("the retiring notice must be hidden before the queued removal", View.GONE, banner.visibility)
        advance(16)
        org.junit.Assert.assertNull("the old structural banner must also be removed", banner.parent)
        assertTrue(BannerScope.bannersIn(parent).isEmpty())
    }

    @Test fun queuedRetirementDoesNotRemoveTheImmediateReplacement() {
        val (activity, row, source) = page()
        val parent = BannerScope.overlayParentOf(row)
        source.failure = ModeRequestFeedback.Failure.UNCONFIRMED
        row.refresh()
        advance(216)
        val old = BannerScope.bannersIn(parent).single()

        source.pending = true
        row.refresh()
        assertEquals("retry must hide the old notice synchronously", View.GONE, old.visibility)
        org.junit.Assert.assertSame("structural removal must wait until after the callback", parent, old.parent)
        source.pending = false
        source.failure = ModeRequestFeedback.Failure.SEND_FAILED
        row.refresh()
        val replacement = BannerScope.bannersIn(parent).single { it !== old }
        assertEquals(activity.getString(R.string.mode_change_send_failed), replacement.text.toString())
        advance(216)
        org.junit.Assert.assertNull(old.parent)
        org.junit.Assert.assertSame("queued old cleanup cannot remove the replacement", replacement,
            BannerScope.bannersIn(parent).single())
        advance(3_200)
        assertTrue("the replacement still has its own original hold", BannerScope.bannersIn(parent).isEmpty())
    }

    @Test fun aNewFailureDuringFadeOutSurvivesTheOldEndAction() {
        val (activity, row, _) = page()
        val parent = BannerScope.overlayParentOf(row)
        val shownAt = SystemClock.uptimeMillis()
        ModeStatusBanner.show(row, activity.getString(R.string.mode_change_unconfirmed))
        BannerScope.fit(activity, 320, 900)
        advance(216)
        val banner = BannerScope.bannersIn(parent).single()
        assertEquals("the first notice must finish its real fade-in", 1f, banner.alpha, 0.01f)
        advance(3_000 - (SystemClock.uptimeMillis() - shownAt))
        // ViewPropertyAnimator's first scheduled frame can still have fraction 0.
        // Sample real 16ms frames only within the original 160ms fade-out;
        // do not hand-set alpha, skip the fade-out, or alter either production duration.
        while (banner.alpha == 1f && SystemClock.uptimeMillis() - shownAt < 3_160) advance(16)
        val fadeElapsed = SystemClock.uptimeMillis() - shownAt
        val firstAlpha = banner.alpha
        println("BANNER_FADE_BOUNDARY elapsedMs=$fadeElapsed alpha=$firstAlpha")
        assertTrue("fade-out must be sampled before its original endpoint: $fadeElapsed", fadeElapsed in 3_000L until 3_160L)
        // 再走一帧：只有两个采样点都各自对上本帧推导值、且确实在下降，才能排除「alpha 被固定在某个值」。
        advance(16)
        val secondElapsed = SystemClock.uptimeMillis() - shownAt
        val secondAlpha = banner.alpha
        val first = derivedFadeAlphaRange(banner, fadeElapsed)
        val second = derivedFadeAlphaRange(banner, secondElapsed)
        println("BANNER_FADE_ALPHA derived1=${first.range.start}..${first.range.endInclusive} alpha1=$firstAlpha " +
            "derived2=${second.range.start}..${second.range.endInclusive} alpha2=$secondAlpha " +
            "elapsedMs2=$secondElapsed duration=${first.duration} " +
            "interpolator=${first.interpolatorName}")
        assertTrue("the first sample must be what that frame's own fade-out produces " +
            "(alpha=$firstAlpha expected=${first.range.start}..${first.range.endInclusive} " +
            "elapsedMs=$fadeElapsed); merely being between 0 and 1 is not fade-out evidence",
            firstAlpha in (first.range.start - ALPHA_TOLERANCE)..(first.range.endInclusive + ALPHA_TOLERANCE))
        assertTrue("the second sample must be what that frame's own fade-out produces " +
            "(alpha=$secondAlpha expected=${second.range.start}..${second.range.endInclusive} " +
            "elapsedMs=$secondElapsed)",
            secondAlpha in (second.range.start - ALPHA_TOLERANCE)..(second.range.endInclusive + ALPHA_TOLERANCE))
        assertTrue("alpha must keep falling while the fade-out runs, not sit at one sampled value " +
            "(first=$firstAlpha second=$secondAlpha)", secondAlpha < firstAlpha)
        val copy = activity.getString(R.string.mode_change_send_failed)
        ModeStatusBanner.show(row, copy)
        advance(216)
        org.junit.Assert.assertSame("cancelled old fade-out must not remove the reused notice", banner,
            BannerScope.bannersIn(parent).single())
        assertEquals(listOf(copy), BannerScope.textsIn(parent))
        assertEquals(1f, banner.alpha, 0.01f)
        advance(3_000)
        assertTrue(BannerScope.bannersIn(parent).isEmpty())
    }

    /**
     * 用**这一帧正在跑的**淡出动画推导 alpha 的合法区间，取代原来「0 < alpha < 1」那种过宽判据：
     * 后者只要 alpha 不是恰好 0 或 1 就放行，所以拦不住任何「看起来像在淡出」的情形。
     *
     * 这条判据证明的是「alpha 与这一帧的动画进度一致」，**不是**「时长或曲线没被改」——推导读的就是这个
     * 正在跑的 animator 的 duration 与 interpolator，产品把它改成 400ms 或换成线性时，推导会跟着变、
     * 这里仍然会绿。要锁死 160ms 与 AccelerateDecelerate，需要另加针对常量的断言。
     *
     * 插值器按实测取：`animate().interpolator` 非空时用它本身；为空时才回落到平台默认的
     * `AccelerateDecelerateInterpolator`。返回的 duration 与类名同时用于打印，保证打印与推导同源。
     *
     * 起点按 show 的 HOLD（3s，与本例上一行 `advance(3_000 - …)` 同一口径）计；采样点与动画起点
     * 之间允许一帧（16ms）的帧栅格误差，因此两端各算一次、取闭区间。两端当极值的前提是曲线单调：
     * 将来若换成带过冲的回弹曲线，这里要改成按实际极值搜索。
     */
    private fun derivedFadeAlphaRange(
        banner: View,
        fadeElapsedMs: Long,
        holdMs: Long = 3_000L
    ): FadeAlphaExpectation {
        val animator = banner.animate()
        val duration = animator.duration
        assertTrue("the fade-out must have a real positive duration: $duration", duration > 0L)
        val interpolator: TimeInterpolator =
            animator.interpolator ?: AccelerateDecelerateInterpolator()
        fun alphaAt(elapsed: Long): Float {
            val offset = (elapsed - holdMs).coerceIn(0L, duration)
            return 1f - interpolator.getInterpolation(offset.toFloat() / duration.toFloat())
        }
        val newer = alphaAt(fadeElapsedMs)
        val older = alphaAt(fadeElapsedMs - FRAME_MS)
        return FadeAlphaExpectation(
            range = minOf(newer, older)..maxOf(newer, older),
            duration = duration,
            interpolatorName = interpolator.javaClass.simpleName
        )
    }

    /**
     * 推导结果连同**这次推导实际用到的**时长与插值器一起返回：打印行直接取自这里，而不是另外去读
     * `banner.animate()`。两者在正常情况下同源，但反向补丁只替换推导内部那一行，若打印另行读取就会
     * 报出与推导不符的曲线名，让读者误以为反向与正向不是同一套判据。
     */
    private data class FadeAlphaExpectation(
        val range: ClosedFloatingPointRange<Float>,
        val duration: Long,
        val interpolatorName: String
    )

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else emptyList()

    private companion object {
        /** 与 `ShadowChoreographer.setFrameDelay(16ms)` 一致：推导时允许的帧栅格误差。 */
        const val FRAME_MS = 16L

        /** 浮点插值在 Robolectric 与解析求值间可能有末位差，取 1e-3 远小于任何曲线形态差异。 */
        const val ALPHA_TOLERANCE = 1e-3f
    }
}
