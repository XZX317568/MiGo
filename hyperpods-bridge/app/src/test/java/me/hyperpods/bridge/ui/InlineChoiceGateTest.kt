package me.hyperpods.bridge.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-inlinegate1：内联单选也要按型号能力隐藏（否则勾选动了、设备没变）。 */
class InlineChoiceGateTest {

    private val main: String
        get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)

    /** 四组内联单选都要查 AppFeatureTable 的能力映射。 */
    @Test
    fun theInlineChoiceGroupsAreCapabilityGated() {
        val sync = main.substringAfter("private fun syncInlineChoices()").substringBefore("private fun refresh()")
        assertTrue("要查能力", sync.contains("AppFeatureTable.capabilityOf(choice.choiceId)"))
        assertTrue("不支持要隐藏", sync.contains("row.visibility = target"))
        assertTrue("卡片要跟着收缩", sync.contains("row.recomputeContainingCard()"))
        assertTrue("不支持就别继续勾选", sync.contains("if (!supported) continue"))
    }

    /** 能力名必须真的在表里，否则门控是空转。 */
    @Test
    fun theThreeGatedChoiceIdsAreInTheTable() {
        for (id in listOf("volume_swipe_interval", "double_click_interval", "click_hold_interval")) {
            assertTrue("$id 缺能力映射", AppFeatureTable.capabilityOf(id) != null)
        }
    }
}