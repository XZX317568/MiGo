package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 槽位分配：上排 左耳 / 右耳，下排 充电盒 / 手机。
 *
 * MAML 追加顺序是「耳机 → 手柄 → 穿戴 → 手机」，所以右耳进**手柄槽**、盒子进**穿戴槽**；
 * 真手表 / 真手柄占着时一律让位（宁可少显示，也不抢别人的槽）。
 */
class OfficialHeadsetSlotLayoutTest {

    private fun k(s: OfficialHeadsetSlotLayout.Slots) = s.gameKind.name + "/" + s.wearKind.name

    @Test
    fun rightEarTakesTheSecondCellAndCaseTheThird() {
        val s = OfficialHeadsetSlotLayout.resolve(88, 79, 55, null, -1, -1)
        assertEquals(88, s.headset)
        assertEquals("右耳进手柄槽（第 2 格）", 79, s.gamepad)
        assertEquals(OfficialHeadsetSlotLayout.Kind.RIGHT_EAR, s.gameKind)
        assertEquals("盒子进穿戴槽（第 3 格）", "55", s.wearable)
        assertEquals(OfficialHeadsetSlotLayout.Kind.CASE, s.wearKind)
    }

    @Test
    fun aRealWatchPushesTheCaseOut() {
        val s = OfficialHeadsetSlotLayout.resolve(88, 79, 55, "65", 1, -1)
        assertEquals("手表槽不动", "65", s.wearable)
        assertEquals(1, s.wearableType)
        assertEquals(OfficialHeadsetSlotLayout.Kind.NONE, s.wearKind)
        assertEquals("右耳留在手柄槽", 79, s.gamepad)
        assertEquals(OfficialHeadsetSlotLayout.Kind.RIGHT_EAR, s.gameKind)
    }

    @Test
    fun aRealGamepadPushesTheRightEarToTheWearableCell() {
        val s = OfficialHeadsetSlotLayout.resolve(88, 79, 55, null, -1, 42)
        assertEquals("真手柄槽不动", 42, s.gamepad)
        assertEquals(OfficialHeadsetSlotLayout.Kind.NONE, s.gameKind)
        assertEquals("右耳退到穿戴槽", "79", s.wearable)
        assertEquals(OfficialHeadsetSlotLayout.Kind.RIGHT_EAR, s.wearKind)
    }

    @Test
    fun oneEarStillPlacesTheCase() {
        val s = OfficialHeadsetSlotLayout.resolve(64, -1, 55, null, -1, -1)
        assertEquals(64, s.headset)
        assertFalse(s.headsetIsRight)
        assertEquals(-1, s.gamepad)
        assertEquals(OfficialHeadsetSlotLayout.Kind.NONE, s.gameKind)
        assertEquals("55", s.wearable)
        assertEquals(OfficialHeadsetSlotLayout.Kind.CASE, s.wearKind)
    }

    @Test
    fun onlyTheRightEarOccupiesTheFirstCell() {
        val s = OfficialHeadsetSlotLayout.resolve(-1, 80, 40, null, -1, -1)
        assertEquals(80, s.headset)
        assertTrue(s.headsetIsRight)
        assertEquals(OfficialHeadsetSlotLayout.Kind.NONE, s.gameKind)
        assertEquals(OfficialHeadsetSlotLayout.Kind.CASE, s.wearKind)
    }

    @Test
    fun bothEarsKeepTheLeftEarInTheFirstCell() {
        val s = OfficialHeadsetSlotLayout.resolve(90, 70, 40, null, -1, -1)
        assertEquals(90, s.headset)
        assertFalse(s.headsetIsRight)
        assertEquals(OfficialHeadsetSlotLayout.Kind.RIGHT_EAR, s.gameKind)
    }

    /**
     * 2026-10-22 审查 H6：`wearableType` 未知（-1 / 0）时，`wearableBattery` 里可能正躺着一块真手表。
     * 以前判据是 `realWearableType > 0`，于是 type 未知被当成"空槽"，右耳/盒子把**真手表顶掉**。
     * 判据只该看「有没有值」。
     */
    @Test
    fun aWatchWithUnknownTypeIsStillAWatch() {
        for (type in intArrayOf(-1, 0)) {
            val s = OfficialHeadsetSlotLayout.resolve(88, 79, 55, "65", type, -1)
            assertEquals("type=$type 时手表不能被顶掉", "65", s.wearable)
            assertEquals("type=$type 时类型保持原值", type, s.wearableType)
            assertEquals("type=$type 时穿戴槽不属于耳机", OfficialHeadsetSlotLayout.Kind.NONE, s.wearKind)
        }
    }

    @Test
    fun zeroKeepsItsSlotWhileOutOfRangeIsMissing() {
        val s = OfficialHeadsetSlotLayout.resolve(0, 101, 0, null, -1, -1)
        assertEquals(0, s.headset)
        assertEquals("0", s.wearable)
        assertEquals(-1, s.gamepad)
    }

    @Test fun zeroLeftAndZeroCaseKeepTheOriginalOrderEvenWithTheRomEmptyGamepadValue() {
        val s = OfficialHeadsetSlotLayout.resolve(0, 74, 0, null, -1, 0)
        assertEquals(0, s.headset)
        assertFalse(s.headsetIsRight)
        assertEquals(74, s.gamepad)
        assertEquals(OfficialHeadsetSlotLayout.Kind.RIGHT_EAR, s.gameKind)
        assertEquals("0", s.wearable)
        assertEquals(OfficialHeadsetSlotLayout.Kind.CASE, s.wearKind)
    }
}
