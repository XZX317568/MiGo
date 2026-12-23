package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mode row has to be found by its labels now: HyperOS 4's AirPods page carries only three
 * view ids and none of them belong to the 关闭 / 降噪 / 通透 cells.
 */
class ModeRowMatcherTest {

    @Test
    fun theNativeRowIsRecognised() {
        assertTrue(
            ModeRowMatcher.looksLikeModeRow(listOf("关闭", "降噪", "通透"))
        )
    }

    @Test
    fun englishLabelsCountToo() {
        assertTrue(
            ModeRowMatcher.looksLikeModeRow(listOf("Off", "Noise Cancellation", "Transparency"))
        )
    }

    /**
     * The trap this matcher exists to avoid: this module's own 「允许关闭降噪」 row has the summary
     * 让「关闭」也能在聆听模式里被选中, which contains both 关闭降噪 and 关闭. Substring matching
     * scored that single preference 2 and would have injected 自适应 into it.
     */
    @Test
    fun proseContainingTheWordsIsNotALabel() {
        val summary = "让「关闭」也能在聆听模式里被选中"
        assertEquals(0, ModeRowMatcher.hits("允许关闭降噪"))
        assertEquals(0, ModeRowMatcher.hits("允许关闭降噪$summary"))
        assertFalse(
            ModeRowMatcher.looksLikeModeRow(
                listOf("允许关闭降噪", "让「关闭」也能在聆听模式里被选中", "在聆听模式里被选中")
            )
        )
    }

    /**
     * The trap: 「关闭降噪」 is itself a known label (one hit), while two *separate* cells reading
     * 「关闭」 and 「降噪」 score two — which is exactly what makes a row.
     */
    @Test
    fun compoundLabelsCountOnce() {
        assertEquals(1, ModeRowMatcher.hits("关闭降噪"))
        assertFalse(ModeRowMatcher.looksLikeModeRow(listOf("关闭降噪")))
        assertTrue(ModeRowMatcher.looksLikeModeRow(listOf("关闭", "降噪")))
    }

    @Test
    fun aRowNeedingTwoLabelsStillPasses() {
        assertTrue(ModeRowMatcher.looksLikeModeRow(listOf("关闭", "通透模式")))
    }

    @Test
    fun unrelatedRowsAreRejected() {
        assertFalse(ModeRowMatcher.looksLikeModeRow(listOf("音量", "电池", "名称")))
        assertFalse(ModeRowMatcher.looksLikeModeRow(listOf("关闭充电盒", "查找耳机")))
        assertFalse(ModeRowMatcher.looksLikeModeRow(emptyList()))
    }

    /** 「关闭充电盒」 is prose, not the 关闭 cell — and on its own it is not a row either. */
    @Test
    fun aLongerLabelCellIsNotAMatch() {
        assertEquals(0, ModeRowMatcher.hits("关闭充电盒"))
        assertFalse(ModeRowMatcher.looksLikeModeRow(listOf("关闭充电盒")))
    }

    @Test
    fun emptyTextScoresNothing() {
        assertEquals(0, ModeRowMatcher.hits(""))
        assertEquals(0, ModeRowMatcher.score(listOf("", "   ", "")))
    }

    @Test
    fun scoreAddsUpAcrossCells() {
        assertEquals(3, ModeRowMatcher.score(listOf("关闭", "降噪", "通透")))
        assertEquals(2, ModeRowMatcher.score(listOf("通透", "音量", "降噪")))
    }
}