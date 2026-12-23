package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 去抖的锚点必须固定：否则成串的播放配置回调会互相把窗口往后推，一次都不处理。
 */
class PlaybackDebounceTest {

    @Test
    fun aBurstOfCallbacksDoesNotPushTheWindowForever() {
        val debounce = PlaybackDebounce(300L)
        assertTrue("第一次要处理", debounce.accept(1_000L))
        // 成串到达、始终落在 300ms 窗口内。滑动窗口实现会因为每次都把锚点刷成"现在"，
        // 让这一串全部被吞掉；固定锚点的实现只吞掉窗口内的那些，窗口一过就放行。
        for (t in 1_250L downTo 1_050L step 50L) {
            assertFalse("窗口内 ($t) 不该处理", debounce.accept(t))
        }
        assertTrue("距上一次被处理的回调满窗口后必须重新放行", debounce.accept(1_300L))
        assertFalse("新锚点生效：再近的一次又要等满窗口", debounce.accept(1_500L))
        assertTrue(debounce.accept(1_600L))
    }

    @Test
    fun justInsideTheWindowIsIgnoredAndTheBoundaryIsAccepted() {
        val debounce = PlaybackDebounce(300L)
        assertTrue(debounce.accept(0L))
        assertFalse(debounce.accept(299L))
        assertTrue(debounce.accept(300L))
    }

    @Test
    fun resetForgetsTheAnchor() {
        val debounce = PlaybackDebounce(300L)
        assertTrue(debounce.accept(1_000L))
        assertFalse(debounce.accept(1_100L))
        debounce.reset()
        assertTrue("换代后应立刻放行", debounce.accept(1_150L))
    }
}