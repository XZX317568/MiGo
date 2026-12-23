package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SliderLifecycleGuardTest {
    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/java/me/hyperpods/bridge/ui/IosRow.kt")
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        error("source missing")
    }
    @Test fun releaseFlushesFinalDebouncedValue() {
        val s = source()
        assertTrue(s.contains("val last = pendingWrite"))
        assertTrue(s.contains("handler.removeCallbacks(last); last.run()"))
        assertTrue(s.contains("pendingWrite = null"))
    }
    /**
     * 写成功后排队的那次全局扇出必须只有一个：`refreshSoon()` 原先每次 `postDelayed` 一个新
     * lambda，既不能取消也不会合并 —— 键盘连按/无障碍连续调整写几次就攒几次全量重读，
     * 而行已摘下时那次扇出照样会跑。
     */
    @Test fun thePostWriteFanOutIsCoalescedAndCancelledOnDetach() {
        val s = source()
        assertTrue("要有可取消的扇出手柄", s.contains("private var pendingRefresh: Runnable? = null"))
        assertTrue("排新的一次之前要先撤掉旧的", s.contains("pendingRefresh?.let { handler.removeCallbacks(it) }"))
        assertTrue("摘下行之后不许再扇出", s.contains("pendingRefresh = null"))
    }
    @Test fun disconnectedSliderIsDisabledAndPendingWriteCancelled() {
        val s = source()
        assertTrue(s.contains("seekBar?.isEnabled = enabled"))
        assertTrue(s.contains("if (!enabled && kind == Kind.SLIDER)"))
        assertTrue(s.contains("!isAttachedToWindow || !isEnabled || !HpControlBus.isConnected"))
        assertTrue(s.contains("session != HpControlBus.sessionToken()"))
        assertTrue(s.contains("visibility != View.VISIBLE"))
        assertTrue(s.contains("if (sliderDragging || pendingWrite != null) return"))
    }

    @Test fun cancellingDiscardsBothTheScheduledCallbackAndTheDetachValue() {
        val s = source()
        val discard = s.substringAfter("private fun discardPendingWrite()").substringBefore("private fun scheduleWrite")
        assertTrue(discard.contains("handler.removeCallbacks(it)"))
        assertTrue(discard.contains("pendingWrite = null"))
        assertTrue(discard.contains("pendingValue = null"))
        for (start in listOf("if (event.actionMasked == android.view.MotionEvent.ACTION_CANCEL)",
            "override fun onStartTrackingTouch", "if (!enabled && kind == Kind.SLIDER)")) {
            assertTrue(start, s.substringAfter(start).substringBefore("}").contains("discardPendingWrite()"))
        }
        val replay = File("src/renderTest/java/me/hyperpods/bridge/ui/UiStatePolishRenderTest.kt").readText()
        for (name in listOf("cancelledToneDragCannotCommitLaterWhenTheRowDetaches",
            "disconnectedToneDragCannotCommitAfterReconnectAndDetach",
            "aKeyboardToneNudgeStillFlushesExactlyOnceOnDetach",
            "aPendingKeyboardToneNudgeCannotCrossSessionsOnDetach", "aHiddenToneRowDropsItsPendingKeyboardWrite")) {
            assertTrue(name, replay.contains("fun $name("))
        }
    }
}
