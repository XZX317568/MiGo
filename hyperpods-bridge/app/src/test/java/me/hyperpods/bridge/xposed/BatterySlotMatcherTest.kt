package me.hyperpods.bridge.xposed

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * Coordinates below are the ones a real HyperOS 4 AirPods battery card reports: the label
 * TextViews carry no id, and each label is left-aligned with the "-" placeholder of its column.
 */
class BatterySlotMatcherTest {

    // 左 @204, 右 @605, 充电盒 @970 (device dump), placeholders 17 px wide.
    private val leftSpan = intArrayOf(204, 204 + 51)
    private val rightSpan = intArrayOf(605, 605 + 51)
    private val caseSpan = intArrayOf(970, 970 + 153)
    private val anchorsLeft = intArrayOf(leftSpan[0], rightSpan[0], caseSpan[0])
    private val anchorsRight = intArrayOf(leftSpan[1], rightSpan[1], caseSpan[1])
    private val slots = intArrayOf(0, 1, 2)

    private fun plan(valueX: IntArray, wanted: IntArray) = BatterySlotMatcher.plan(
        valueX, anchorsLeft, anchorsRight, slots, wanted, 200
    )

    @Test
    fun eachPlaceholderTakesTheLevelOfTheColumnItSitsIn() {
        val plan = plan(intArrayOf(205 + 8, 604 + 8, 967 + 8), intArrayOf(79, 81, -1))
        assertArrayEquals(intArrayOf(0, 1, 2), plan)
    }

    /** Unknown case owns its own "-" target; neither ear may supply that column's value. */
    @Test
    fun unknownCaseKeepsItsOwnSlotSoAnOldPercentageCanBeCleared() {
        val plan = plan(intArrayOf(967 + 8), intArrayOf(79, 81, -1))
        assertArrayEquals(intArrayOf(2), plan)
    }

    @Test
    fun aBudThatIsStillOnDashIsRepairedOnItsOwnColumn() {
        assertArrayEquals(intArrayOf(0), plan(intArrayOf(205 + 8), intArrayOf(79, 81, -1)))
        assertArrayEquals(intArrayOf(1), plan(intArrayOf(604 + 8), intArrayOf(79, 81, -1)))
        assertArrayEquals(intArrayOf(2), plan(intArrayOf(967 + 8), intArrayOf(79, 81, 55)))
    }

    /** A label centred in a much wider column must still own only its own placeholder. */
    @Test
    fun wideCentredLabelDoesNotStealTheNextColumn() {
        val wideLeft = intArrayOf(204, 204 + 380)
        val plan = BatterySlotMatcher.plan(
            intArrayOf(205 + 8, 967 + 8),
            intArrayOf(wideLeft[0], rightSpan[0], caseSpan[0]),
            intArrayOf(wideLeft[1], rightSpan[1], caseSpan[1]),
            slots,
            intArrayOf(79, 81, -1),
            200
        )
        assertArrayEquals(intArrayOf(0, 2), plan)
    }

    /** A stray "-" far away from every label (another section) must not be touched. */
    @Test
    fun placeholderOutsideEveryLabelSpanIsIgnored() {
        assertArrayEquals(intArrayOf(BatterySlotMatcher.LEAVE), plan(intArrayOf(1400), intArrayOf(79, 81, -1)))
    }

    /**
     * 2026-10-20 审查 S2-12：没有标签锚点时**不许猜**。
     *
     * 旧行为是"按视觉顺序依次填"。而标签白名单是纯中文（「左耳 / 右耳 / 充电盒」，见
     * BatteryUiInjector.collectLabelTextViews）—— 英文或其它语言的系统里一个都匹配不到，
     * 于是左耳的电量被写到了「右」的占位符下面：**不是不显示，是显示错的**。
     * 留 "-" 至少是诚实的，也是 README「注入页靠中文标签定位电量」那条限制的正确落点。
     */
    @Test
    fun missingLabelsLeaveEveryPlaceholderAloneInsteadOfGuessing() {
        val plan = BatterySlotMatcher.plan(
            intArrayOf(975, 213),
            IntArray(0), IntArray(0), IntArray(0),
            intArrayOf(79, 81, -1),
            200
        )
        assertArrayEquals(
            "没有标签锚点时必须一律 LEAVE（宁可留 '-'，也不能把数字挂到错误标签下）",
            intArrayOf(BatterySlotMatcher.LEAVE, BatterySlotMatcher.LEAVE),
            plan
        )
    }

    /**
     * 一个槽只填一次：同一个槽若被两个占位符选中，就会把同一个电量写两遍，另一个列还空着。
     */
    @Test
    fun aSlotIsFilledAtMostOnce() {
        // 两个占位符都落在「左」的 200px 容差内，但左耳也有真实电量。
        val plan = plan(intArrayOf(205 + 8, 250 + 8), intArrayOf(79, 81, 55))
        assertArrayEquals(
            "第一个占位符拿槽 0，第二个必须 LEAVE",
            intArrayOf(0, BatterySlotMatcher.LEAVE),
            plan
        )
    }

    @Test
    fun noPlaceholdersMeansNoWork() {
        assertArrayEquals(IntArray(0), plan(IntArray(0), intArrayOf(79, 81, -1)))
    }
}
