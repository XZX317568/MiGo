package me.hyperpods.bridge.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 低电量提醒的规矩：20 / 10 / 5% 三档更新，档内读数变化不重复提示；
 * 充上电隐藏通知但保留档位，回到 25% 以上重新开始；
 * 断连清空；电量未知（-1）不算低电量，但**0% 是真实读数**。
 *
 * 2026-10-21：返回值从 Set 改成 [LowBatteryAlert.State]（notified 粘性 + visible 当时可见）。
 * 原来"充电中/读数未知就直接从集合里剔掉"，会让「提示过 → 放回充电盒 → 取出 18%」再弹一次。
 */
class LowBatteryAlertTest {

    private fun next(
        shown: Set<Int> = emptySet(),
        shownThresholds: Map<Int, Int> = emptyMap(),
        left: Int = 90,
        right: Int = 90,
        chargingLeft: Boolean = false,
        chargingRight: Boolean = false,
        connected: Boolean = true
    ) = LowBatteryAlert.next(shown, left, right, chargingLeft, chargingRight, connected, shownThresholds)

    @Test
    fun twentyPercentIsLowEnough() {
        assertEquals(setOf(LowBatteryAlert.LEFT), next(left = LowBatteryAlert.NOTIFY_AT_OR_BELOW).notified)
    }

    @Test
    fun onePercentAboveTheThresholdIsQuiet() {
        assertTrue(next(left = LowBatteryAlert.NOTIFY_AT_OR_BELOW + 1).notified.isEmpty())
    }

    @Test
    fun unknownIsQuietButZeroIsARealReading() {
        assertTrue(next(left = -1).notified.isEmpty())
        assertTrue(next(right = -1).notified.isEmpty())
        // 0% 是"没电了"，不是"不知道" —— 原来 `in 1..100` 把它当未知，通知写「—」且不提醒。
        assertEquals(setOf(LowBatteryAlert.LEFT), next(left = 0).visible)
    }

    @Test
    fun chargingNeverShowsTheAlert() {
        assertFalse(next(left = 5, chargingLeft = true).show)
    }

    @Test
    fun aShownAlertSurvivesSmallChangesButNotAFullRecovery() {
        val shown = setOf(LowBatteryAlert.LEFT)
        assertEquals(setOf(LowBatteryAlert.LEFT), next(shown, left = 18).notified)
        assertEquals(setOf(LowBatteryAlert.LEFT), next(shown, left = LowBatteryAlert.KEEP_UNTIL_ABOVE).notified)
        assertTrue(next(shown, left = LowBatteryAlert.KEEP_UNTIL_ABOVE + 1).notified.isEmpty())
        val charging = next(shown, left = 15, chargingLeft = true)
        assertFalse("充上电就不再显示", charging.show)
        assertTrue("但「已经提示过」必须留着", charging.notified.contains(LowBatteryAlert.LEFT))
    }

    /** 回归：提示过 → 充电 → 取出仍 18%，不能再弹一次。 */
    @Test
    fun rechargingDoesNotReArmTheAlert() {
        val shown = setOf(LowBatteryAlert.LEFT)
        val charging = next(shown, left = 15, chargingLeft = true)
        val backOut = next(charging.notified, left = 18)
        assertEquals(setOf(LowBatteryAlert.LEFT), charging.notified)
        assertEquals("取出来仍低电量 → 仍显示，但不是「新」提醒", setOf(LowBatteryAlert.LEFT), backOut.notified)
    }

    @Test
    fun chargingPastRecoveryEndsTheOldCycleBeforeTheBudsAreRemoved() {
        var state = next(left = 18, right = 19)
        assertEquals(setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), state.visible)
        state = next(state.notified, left = 26, right = 25, chargingLeft = true, chargingRight = true)
        assertEquals("only the earbud that crossed recovery starts a new cycle",
            setOf(LowBatteryAlert.RIGHT), state.notified)
        assertFalse(state.show)
        state = next(state.notified, left = 24, right = 24)
        assertEquals("a recovered earbud above the low threshold must remain quiet",
            setOf(LowBatteryAlert.RIGHT), state.visible)
        state = next(state.notified, left = 20, right = 24)
        assertEquals("the recovered earbud can alert again when it actually becomes low",
            setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), state.visible)
    }

    @Test
    fun disconnectingClearsEverything() {
        val state = next(setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), left = 5, connected = false)
        assertTrue(state.notified.isEmpty())
        assertTrue(state.visible.isEmpty())
    }

    @Test
    fun bothBudsCanBeLowAndLeftComesFirst() {
        val state = next(left = 10, right = 12)
        assertEquals(setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), state.notified)
        assertEquals(listOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), state.visible.toList())
        assertEquals(mapOf(LowBatteryAlert.LEFT to 10, LowBatteryAlert.RIGHT to 20), state.thresholds)
    }

    @Test
    fun notificationTierAdvancesAtTwentyTenAndFiveWithoutRepeatingWithinATier() {
        var state = next(left = 20)
        assertEquals(20, state.thresholds[LowBatteryAlert.LEFT])
        state = next(shown = state.notified, shownThresholds = state.thresholds, left = 18)
        assertEquals("18% stays in the 20% tier", 20, state.thresholds[LowBatteryAlert.LEFT])
        state = next(shown = state.notified, shownThresholds = state.thresholds, left = 10)
        assertEquals(10, state.thresholds[LowBatteryAlert.LEFT])
        state = next(shown = state.notified, shownThresholds = state.thresholds, left = 5)
        assertEquals(5, state.thresholds[LowBatteryAlert.LEFT])
        state = next(shown = state.notified, shownThresholds = state.thresholds, left = 4)
        assertEquals("4% stays in the 5% tier", 5, state.thresholds[LowBatteryAlert.LEFT])
    }

    @Test
    fun aSkippedReadingStartsAtTheMostUrgentObservedTier() {
        val state = next(left = 4)
        assertEquals(setOf(LowBatteryAlert.LEFT), state.notified)
        assertEquals(5, state.thresholds[LowBatteryAlert.LEFT])
    }

    @Test
    fun chargingAndUnknownReadsPreserveTheCurrentTierWithoutDisplayingIt() {
        val first = next(left = 20)
        val charging = next(shown = first.notified, shownThresholds = first.thresholds,
            left = 9, chargingLeft = true)
        assertEquals(20, charging.thresholds[LowBatteryAlert.LEFT])
        assertFalse(charging.show)
        val unknown = next(shown = charging.notified, shownThresholds = charging.thresholds, left = -1)
        assertEquals(20, unknown.thresholds[LowBatteryAlert.LEFT])
        assertFalse(unknown.show)
        val removed = next(shown = unknown.notified, shownThresholds = unknown.thresholds, left = 9)
        assertEquals(10, removed.thresholds[LowBatteryAlert.LEFT])
        assertTrue(removed.show)
    }

    @Test
    fun theSameInputGivesTheSameOutput() {
        // 服务每次状态变化都会重算；重复调用不能"再提示一次"。
        val once = next(left = 15)
        val twice = next(shown = once.notified, left = 15)
        assertEquals(once.notified, twice.notified)
    }

    @Test
    fun theBudNameMappingIsStable() {
        assertTrue(LowBatteryAlert.budNameRes(LowBatteryAlert.LEFT) != LowBatteryAlert.budNameRes(LowBatteryAlert.RIGHT))
    }
}
