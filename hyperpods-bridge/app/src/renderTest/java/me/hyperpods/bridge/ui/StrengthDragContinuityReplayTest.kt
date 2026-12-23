package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowToast
import org.robolectric.annotation.GraphicsMode

/** Regression: real shared views and delayed transport/snapshot delivery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class StrengthDragContinuityReplayTest {
    private lateinit var activity: ActivityController<Activity>
    private lateinit var root: FrameLayout
    private lateinit var editor: IosAdaptiveStrengthControl
    private val source = Source()
    private val releases = mutableListOf<CountDownLatch>()
    private var downAt = 0L
    private val writer get() = IosAdaptiveStrengthControl::class.java
        .getDeclaredField("WRITER").apply { isAccessible = true }.get(null) as ExecutorService

    private class Source : AdaptiveStrengthSource, ListeningRowSource {
        @Volatile var progress = 50
        @Volatile var mode = NoiseMode.ADAPTIVE
        @Volatile var token = 1L to "audit-device"
        @Volatile var capturedAt = 0L
        @Volatile var publishOnWrite = true
        @Volatile var result = 0
        val writes = java.util.Collections.synchronizedList(mutableListOf<Int>())
        override val strength get() = this
        override fun active() = mode == NoiseMode.ADAPTIVE
        override fun value() = progress
        override fun session() = token
        override fun observation() = AdaptiveStrengthObservation(progress, capturedAt)
        override fun write(value: Int): Int {
            writes += value
            if (publishOnWrite && result == 0) progress = value
            return result
        }
        override fun state() = ListeningRowState(true, true, true, mode)
        override fun select(mode: Int): Boolean { this.mode = mode; return true }
    }

    @Before fun setup() {
        ShadowToast.reset()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        activity = Robolectric.buildActivity(Activity::class.java).setup()
        activity.get().setTheme(R.style.Theme_HyperPodsBridge)
        root = FrameLayout(activity.get())
        editor = IosAdaptiveStrengthControl(activity.get(), source)
        root.addView(editor, FrameLayout.LayoutParams(280, 56))
        activity.get().setContentView(root)
        advance(16)
        layout()
        editor.sync()
        assertTrue(editor.isAttachedToWindow && editor.isShown)
        assertEquals(50, editor.progress)
    }

    @After fun cleanup() {
        releases.forEach { it.countDown() }
        awaitWriter()
        activity.close()
        awaitWriter()
    }

    @Test fun releasedLastSampleMustNotSnapBackBeforeTheWorkerRuns() {
        val release = blockWorker()
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        val dragged = editor.progress
        touch(MotionEvent.ACTION_UP, 182f)
        val onUp = editor.progress
        release.countDown()
        awaitWriter()
        editor.sync()
        println("same-point release: initial=50 dragged=$dragged onUp=$onUp afterWrite=${editor.progress}")
        assertEquals("UP must retain the last sampled target while transport is pending", dragged, onUp)
    }

    @Test fun unrelatedRefreshMustNotReplaceTheQueuedFinalTarget() {
        val release = blockWorker()
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 170f)
        touch(MotionEvent.ACTION_UP, 200f)
        val released = editor.progress
        editor.sync()
        val refreshed = editor.progress
        release.countDown()
        awaitWriter()
        editor.sync()
        println("extra-point release: target=$released unchangedSnapshot=$refreshed afterWrite=${editor.progress}")
        assertEquals("an unchanged snapshot cannot undo the pending final drag target", released, refreshed)
    }

    @Test fun inProgressDragAlreadyIgnoresOldStateRefresh() {
        val release = blockWorker()
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        val dragged = editor.progress
        source.progress = 25
        editor.sync()
        println("held drag: target=$dragged oldSnapshot=25 afterRefresh=${editor.progress}")
        assertEquals(dragged, editor.progress)
        touch(MotionEvent.ACTION_CANCEL, 182f)
        release.countDown()
    }

    @Test fun acceptedWriteWaitsForTheSharedSnapshotWithoutJumping() {
        source.publishOnWrite = false
        source.capturedAt = SystemClock.elapsedRealtime()
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        touch(MotionEvent.ACTION_UP, 200f)
        val target = editor.progress
        awaitWriter()
        editor.sync()
        assertEquals("Binder success alone cannot make the old snapshot current", target, editor.progress)
        advance(96)
        editor.sync()
        assertEquals(target, editor.progress)
        source.progress = target
        source.capturedAt = SystemClock.elapsedRealtime()
        editor.sync()
        assertEquals(target, editor.progress)
        source.progress = 25
        editor.sync()
        assertEquals("after handoff, ordinary shared-state updates must remain visible", 25, editor.progress)
    }

    @Test fun keyboardAlsoWaitsForDelayedSharedState() {
        source.publishOnWrite = false
        editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        awaitWriter()
        editor.sync()
        assertEquals(55, editor.progress)
        source.progress = 55
        editor.sync()
        source.progress = 30
        editor.sync()
        assertEquals(30, editor.progress)
    }

    @Test fun newerPostAcceptanceSnapshotCanShowFailureOrAnotherEntrysEdit() {
        source.publishOnWrite = false
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        touch(MotionEvent.ACTION_UP, 182f)
        awaitWriter()
        advance(16)
        source.progress = 40
        source.capturedAt = SystemClock.elapsedRealtime()
        editor.sync()
        assertEquals("local input cannot mask a newer authoritative value indefinitely", 40, editor.progress)
    }

    @Test fun rejectedTouchRestoresKnownValueAndReportsFailureOnce() {
        source.result = -4
        val release = blockWorker()
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        touch(MotionEvent.ACTION_UP, 182f)
        release.countDown()
        awaitWriter()
        advance(16)
        assertEquals(listOf(70), source.writes.toList())
        assertEquals(50, editor.progress)
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test fun switchingSessionDiscardsTheUnpublishedLocalTarget() {
        source.publishOnWrite = false
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        touch(MotionEvent.ACTION_UP, 182f)
        awaitWriter()
        source.token = 2L to "replacement-device"
        source.progress = 30
        editor.sync()
        assertEquals(30, editor.progress)
    }

    @Test fun anExplicitDisconnectRefreshCancelsAHeldGestureAndQueuedWrite() {
        val release = blockWorker()
        touch(MotionEvent.ACTION_DOWN, 140f)
        touch(MotionEvent.ACTION_MOVE, 182f)
        source.mode = NoiseMode.TRANSPARENCY
        editor.sync()
        assertFalse(editor.isDragging)
        release.countDown()
        awaitWriter()
        assertTrue(source.writes.isEmpty())
    }

    @Test fun aStationaryFingerMustNotChangeValueDuringTheParentExpansion() =
        stationaryFinger(releaseNormally = false)

    @Test fun releasingResumesTheExpansionAndPreservesTheFinalValue() =
        stationaryFinger(releaseNormally = true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun renderNativeExpansionAndReleaseLight() = stationaryFinger(true, "light")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun renderNativeExpansionAndReleaseDark() = stationaryFinger(true, "dark")

    private fun stationaryFinger(releaseNormally: Boolean, renderName: String? = null) {
        root.removeAllViews()
        source.mode = NoiseMode.TRANSPARENCY
        val row = IosSegmented(activity.get()).apply {
            useHostAppearance(object : ListeningRowAppearance {
                override fun icon(mode: Int, selected: Boolean) =
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.BLUE)
                override fun labelColor(selected: Boolean) = android.graphics.Color.BLACK
                override val textSize = 13f
                override val typeface = android.graphics.Typeface.DEFAULT
            })
            useExternalSource(source)
        }
        root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT))
        layout()
        editor = descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().single()
        source.mode = NoiseMode.ADAPTIVE
        row.refresh()
        awaitStrengthReveal(row)
        layout()
        assertTrue(editor.isShown)
        val animation = IosSegmented::class.java.getDeclaredField("layoutAnimation")
            .apply { isAccessible = true }.get(row) as android.animation.ValueAnimator?
        assertTrue("fixture must enter a live parent expansion", animation?.isRunning == true)
        val release = blockWorker()
        val initialWidth = editor.width
        val downScreenX = screenX(editor) + editor.width / 2f
        touchScreen(MotionEvent.ACTION_DOWN, downScreenX)
        touchScreen(MotionEvent.ACTION_MOVE, downScreenX + 8f)
        val before = editor.progress
        val xBefore = screenX(editor)
        assertTrue("DOWN must pause the running layout animation", animation?.isPaused == true)
        renderName?.let { capture("native-$it-held") }
        advance(96)
        layout()
        val widthAfter = editor.width
        val xAfter = screenX(editor)
        // The finger stays at exactly the same screen position.
        touchScreen(MotionEvent.ACTION_MOVE, downScreenX + 8f)
        val after = editor.progress
        println("stationary finger: before=$before after=$after width=$initialWidth->$widthAfter x=$xBefore->$xAfter dragging=${editor.isDragging}")
        assertEquals("track width must remain stable under the finger", initialWidth, widthAfter)
        assertEquals(xBefore, xAfter)
        touchScreen(if (releaseNormally) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL, downScreenX + 8f)
        if (releaseNormally) assertEquals(before, editor.progress)
        release.countDown()
        awaitWriter()
        advance(400)
        layout()
        assertFalse("release/cancel must resume the unfinished animation", animation?.isPaused == true)
        assertFalse(animation?.isRunning == true)
        if (releaseNormally) {
            assertEquals(before, editor.progress)
            assertEquals(listOf(before), source.writes.toList())
        }
        renderName?.let { capture("native-$it-released") }
        assertEquals("parent geometry must stop moving once the finger owns the slider", before, after)
    }

    /**
     * 有界等待显现，上限**从生产侧推导**而非写死。
     *
     * 设置页外观下强度条要等几何进度越过 `HOST_STRENGTH_REVEAL_START` 才从 GONE 变 VISIBLE
     * （`IosSegmented.kt:848` 的常量、`:579-580` 的 `revealedStrengthFraction` 与 visibility 赋值）。
     * 进度是「父级展开动画的插值输出」，所以第一次可见所需的线性时间 =
     * `min{x : interpolator(x) > HOST_STRENGTH_REVEAL_START} * animation.duration`。
     *
     * 这里不写死 280/0.55/PathInterpolator：常量用反射从生产类读，插值器和时长从这条行
     * **正在跑的** ValueAnimator 上读（`previewTransitionDurationMs/Interpolator` 若覆盖也会被读到）。
     * 于是产品改曲线时，推导结果跟着变；一旦推导出的上限不再严格小于动画时长，
     * `requireDeadlineLeavesRoomForPause()` 会以「推导不成立」响亮失败并打印整条推导过程 ——
     * 这正是要的：曲线漂移应当表现为常量不咬合，而不是被误读成夹具事故。
     *
     * 两个已知边界（qa 复核指出，只作记录、不冒充精确）：
     * 1. 推导隐含「本次展开从 fraction=0 起步」。本用例确实从 TRANSPARENCY→ADAPTIVE 起步，成立；
     *    将来若从非零 `adaptiveFraction` 起步，算出的等待会偏大 —— 方向安全（多等），但不再是精确值。
     * 2. `animation == null` 只挡住字面 null。`cancel()` 不会把字段清空，所以一个**已取消/陈旧**的
     *    animator 能过这道检查，那种情况只能由后面的超时兜底（失败信息里有 elapsed/deadline 与
     *    animatedFraction/running/paused，能分辨）。
     */
    private fun awaitStrengthReveal(row: IosSegmented) {
        val animation = IosSegmented::class.java.getDeclaredField("layoutAnimation")
            .apply { isAccessible = true }.get(row) as android.animation.ValueAnimator?
        if (animation == null) {
            fail("strength editor reveal needs a live parent expansion animator, but " +
                "IosSegmented.layoutAnimation is null — reveal can never change, so the fixture " +
                "cannot wait for it. This is a product change (expansion animation removed or " +
                "deferred), not a fixture timing issue.")
            return
        }
        val start = IosSegmented::class.java.getDeclaredField("HOST_STRENGTH_REVEAL_START")
            .apply { isAccessible = true }.getFloat(null)
        val duration = animation.duration
        val interpolator = animation.interpolator
        val crossingX = firstProgressAbove(interpolator, start, duration)
        val derivedMs = crossingX * duration
        // 推导值是线性时刻的理论值；实际可见要等动画帧回写再 measure/layout，实测晚 1–2 帧。
        // 这里加两帧量化余量，仍远小于动画时长，pause 断言的前提（展开尚未结束）保持成立。
        val deadline = Math.ceil(derivedMs.toDouble()).toLong() + 2 * FRAME_MS
        println("HP_STRENGTH_DERIVE start=$start durationMs=$duration " +
            "interpolator=${interpolator?.javaClass?.simpleName} " +
            "crossingX=$crossingX derivedMs=$derivedMs frameMs=$FRAME_MS deadlineMs=$deadline")
        requireDeadlineLeavesRoomForPause(deadline, duration, start, crossingX, derivedMs)

        var elapsed = 0L
        while (elapsed < deadline && !editor.isShown) {
            advance(FRAME_MS)
            elapsed += FRAME_MS
            layout()
        }
        println("HP_STRENGTH_REVEAL elapsedMs=$elapsed shown=${editor.isShown} " +
            "alpha=${editor.alpha} visibility=${editor.visibility} " +
            "animatedFraction=${animation.animatedFraction} running=${animation.isRunning} " +
            "deadlineMs=$deadline")
        if (!editor.isShown) {
            fail("strength editor must be shown once geometry passes HOST_STRENGTH_REVEAL_START; " +
                "waited ${elapsed}ms of derived deadline ${deadline}ms " +
                "(start=$start, duration=$duration, crossingX=$crossingX, " +
                "derivedMs=$derivedMs, interpolator=${interpolator?.javaClass?.simpleName}); " +
                "alpha=${editor.alpha}, visibility=${editor.visibility}, " +
                "animatedFraction=${animation.animatedFraction}, running=${animation.isRunning}, " +
                "paused=${animation.isPaused}")
        }
    }

    /**
     * 线性进度 x 与插值输出的对应关系由插值器决定；用扫描+二分找出**第一次**越过阈值的 x，
     * 不假设曲线形状（当前是 PathInterpolator(0.4,0,0.2,1)，未来换别的也照样算）。
     */
    private fun firstProgressAbove(
        interpolator: android.animation.TimeInterpolator?,
        start: Float,
        durationMs: Long
    ): Float {
        if (interpolator == null) {
            fail("parent expansion animator has no interpolator (duration=${durationMs}ms); " +
                "cannot derive the reveal deadline without knowing the progress curve.")
            return 0f
        }
        val steps = 1000
        var low = -1
        for (i in 0..steps) {
            if (interpolator.getInterpolation(i.toFloat() / steps) > start) { low = i; break }
        }
        if (low < 0) {
            fail("interpolator output never exceeds HOST_STRENGTH_REVEAL_START=$start " +
                "(${interpolator.javaClass.simpleName}, duration=${durationMs}ms); the strength editor " +
                "can never become visible in host appearance — product curve and fixture expectation " +
                "have diverged.")
            return 0f
        }
        // 二分细化到千分之一进度以内，取第一次真实越过阈值的 x。
        var lo = (low - 1).coerceAtLeast(0).toFloat() / steps
        var hi = low.toFloat() / steps
        repeat(20) {
            val mid = (lo + hi) / 2f
            if (interpolator.getInterpolation(mid) > start) hi = mid else lo = mid
        }
        return hi
    }

    /**
     * 等待必须在上限处仍留下「父级展开还在跑」的余量 —— 后续断言要求 `animation.isPaused`
     * 可观察、展开尚未结束。若产品把显现点推到动画末尾，这里先响亮失败，并打印完整推导。
     *
     * 判的是 `deadline + FRAME_MS`：循环是 `while (elapsed < deadline)` 且每步推进一帧，
     * 所以真正可能停到的最后一刻是 `deadline + FRAME_MS`。只判 `deadline < duration` 会留一个
     * 窄口子 —— 短动画下上限刚好差一点点时，循环能跑过动画末尾，`pause` 断言会以「等待超时」
     * 而不是「推导不成立」红，归因就错了。
     */
    private fun requireDeadlineLeavesRoomForPause(
        deadlineMs: Long,
        durationMs: Long,
        start: Float,
        crossingX: Float,
        derivedMs: Float
    ) {
        if (deadlineMs + FRAME_MS >= durationMs) {
            fail("derived reveal deadline ${deadlineMs}ms (+${FRAME_MS}ms frame granularity = " +
                "${deadlineMs + FRAME_MS}ms) is not strictly below the expansion duration " +
                "${durationMs}ms: with HOST_STRENGTH_REVEAL_START=$start the editor only becomes " +
                "visible at progress x=$crossingX (${derivedMs}ms), leaving no room for the pause " +
                "assertions that follow. The product curve moved; the fixture must be re-derived, " +
                "not silently widened.")
        }
    }

    private fun capture(name: String) {
        val image = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
        root.draw(android.graphics.Canvas(image))
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let {
            val file = java.io.File(it, "$name.png")
            file.parentFile?.mkdirs()
            assertFalse(file.exists())
            file.outputStream().use { out -> assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) }
        }
        image.recycle()
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun screenX(view: View): Float = IntArray(2).also(view::getLocationOnScreen)[0].toFloat()
    private fun touchScreen(action: Int, x: Float) = touch(action, x - screenX(editor))
    private fun touch(action: Int, x: Float) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, editor.height / 2f, 0)
        try { assertTrue(editor.dispatchTouchEvent(event)) } finally { event.recycle() }
    }
    private fun blockWorker(): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also(releases::add)
        writer.execute { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        return release
    }
    private fun awaitWriter() {
        repeat(2) { writer.submit {}.get(5, TimeUnit.SECONDS) }
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun advance(ms: Long) {
        var remaining = ms
        while (remaining > 0) {
            val step = minOf(16L, remaining)
            shadowOf(Looper.getMainLooper()).idleFor(step, TimeUnit.MILLISECONDS)
            remaining -= step
        }
    }
    private fun layout(width: Int = 400) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, 800)
    }

    private companion object {
        /** 与 [advance] 的推进粒度一致：动画按 16ms 帧走，可见可能比理论时刻晚一帧。 */
        const val FRAME_MS = 16L
    }
}
