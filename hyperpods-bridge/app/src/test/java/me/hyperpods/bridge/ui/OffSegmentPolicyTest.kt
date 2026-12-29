package me.hyperpods.bridge.ui

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * allow_off 三态策略：只有设备**确认不允许（false）**才隐藏「关闭」格。
 * 固件不回报（null，如 A3049 0x34）时默认保留且允许点击，避免灰色死格。
 */
class OffSegmentPolicyTest {

    @Test fun unknownReadFailureKeepsOffVisibleAndEnabled() {
        assertTrue("未回报不能当 false", offSegmentVisible(null))
        assertTrue("未回报默认允许点击「关闭」", offSegmentEnabled(null))
    }

    @Test fun allowedKeepsOffVisible() {
        assertTrue(offSegmentVisible(true))
        assertTrue(offSegmentEnabled(true))
    }

    @Test fun confirmedDisallowHidesOff() {
        assertFalse(offSegmentVisible(false))
        assertFalse(offSegmentEnabled(false))
    }

    @Test fun stateDefaultsToVisibleWhenTheProducerSaysNothing() {
        assertTrue("ReadingRowState 默认必须保留「关闭」格", ListeningRowState(false, false, false, -1).offAvailable)
    }

    @Test fun anUnreadPermissionKeepsTheSlotVisibleAndSelectable() {
        val state = ListeningRowState(false, false, false, -1,
            offAvailable = offSegmentVisible(null), offActionAllowed = offSegmentEnabled(null))
        assertTrue(state.offAvailable)
        assertTrue(state.offActionAllowed)
    }

    /** 与分段表组合：三态经 offSegmentVisible 后，只有 false 才真的少掉「关闭」格。 */
    @Test fun segmentTableFollowsTheTriState() {
        assertTrue(noiseSegmentModes(offSegmentVisible(null), true).contains(NoiseMode.OFF))
        assertTrue(noiseSegmentModes(offSegmentVisible(true), true).contains(NoiseMode.OFF))
        assertFalse(noiseSegmentModes(offSegmentVisible(false), true).contains(NoiseMode.OFF))
    }
}
