package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-20 审查 S2-13：均衡器拖动的写入节流。
 *
 * 背景：曲线每变 1 个整数台阶就回调一次，一路走到 `writeEq` —— 那里每次都是
 * `sessionToken` + `readEqSnapshot`(4) + `setCustomEq` ≈ 7 次主线程同步 Binder。
 * 一次全幅拖动 ≈ 700 次跨进程往返，跟手感直接崩。同页强度滑杆早有"松手才写"，
 * EQ 漏了 —— 这里把"什么时候该写"抽成纯判据钉住。
 */
class EqWriteThrottleTest {

    private val bands = intArrayOf(60, 50, 40)

    @Test
    fun firstDragMoveSubmitsImmediately() {
        val t = EqWriteThrottle()
        assertTrue(
            "拖动开始后的第一次应当立刻提交（不能等 250ms 才有反应）",
            t.shouldSubmitWhileDragging(1_000L, bands, lastSubmitted = null)
        )
    }

    @Test
    fun rapidMovesInsideTheWindowDoNotSubmit() {
        val t = EqWriteThrottle()
        t.markSubmitted(1_000L)
        assertFalse(
            "同一个 250ms 窗口内不得再写（这就是 7×Binder × 台阶的根源）",
            t.shouldSubmitWhileDragging(1_100L, intArrayOf(61, 50, 40), intArrayOf(60, 50, 40))
        )
        assertFalse(t.shouldSubmitWhileDragging(1_249L, intArrayOf(62, 50, 40), intArrayOf(60, 50, 40)))
    }

    @Test
    fun afterTheWindowTheNextMoveSubmitsAgain() {
        val t = EqWriteThrottle()
        t.markSubmitted(1_000L)
        assertTrue(
            "过了窗口应当允许一次中间反馈，否则长按拖动全程没有反馈",
            t.shouldSubmitWhileDragging(1_250L, intArrayOf(70, 50, 40), intArrayOf(60, 50, 40))
        )
    }

    @Test
    fun unchangedValuesNeverSubmitEvenAfterTheWindow() {
        val t = EqWriteThrottle()
        t.markSubmitted(1_000L)
        assertFalse(
            "值没变就不该写（拖动可能只是手指抖动）",
            t.shouldSubmitWhileDragging(9_999L, bands.copyOf(), bands.copyOf())
        )
    }

    @Test
    fun releaseSubmitsWhenTheFinalValueDiffers() {
        val t = EqWriteThrottle()
        assertTrue(
            "抬手必须提交最终值",
            t.shouldSubmitOnRelease(intArrayOf(60, 50, 40), intArrayOf(77, 50, 40))
        )
    }

    @Test
    fun releaseDoesNotRewriteAnAlreadySubmittedValue() {
        val t = EqWriteThrottle()
        assertFalse(
            "抬手时值没变就别再写一次（省掉一次 7 连 Binder）",
            t.shouldSubmitOnRelease(intArrayOf(77, 50, 40), intArrayOf(77, 50, 40))
        )
    }

    /**
     * 2026-10-21：`withinSettle()`/`SETTLE_MS` 已删除 —— 它从未被生产代码调用，
     * 而且拖动间隙的 THROTTLE_MS(250ms) 本来就大于它想要的 120ms 冷却（写进去也不生效）。
     * 这里改成钉住"节流窗口"这个真正生效的判据。
     */
    @Test
    fun theThrottleWindowBlocksImmediateFollowUpWrites() {
        val t = EqWriteThrottle()
        t.markSubmitted(1_000L)
        assertFalse("窗口内的连续提交要被压掉", t.shouldSubmitWhileDragging(1_050L, intArrayOf(1, 2, 3), null))
        assertTrue("窗口过后可以再提交", t.shouldSubmitWhileDragging(1_300L, intArrayOf(1, 2, 3), null))
    }

    @Test
    fun resetClearsTheThrottleSoANewPageCanSubmitAtOnce() {
        val t = EqWriteThrottle()
        t.markSubmitted(1_000L)
        t.reset()
        assertTrue(
            "换页后第一次拖动不应被上一页的时间戳卡住",
            t.shouldSubmitWhileDragging(1_001L, bands, lastSubmitted = null)
        )
    }
}
