package me.hyperpods.bridge.ui

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * allow_off 三态策略（OI-K173/K174）：只有设备**确认不允许**才收起「关闭」格。
 * 读不到（null）必须保留——否则冷启动/控制通道读取失败那一瞬会少一格，属于可见回归。
 */
class OffSegmentPolicyTest {

    @Test fun unknownReadFailureKeepsOffVisible() {
        assertTrue("读不到不能当 false", offSegmentVisible(null))
    }

    @Test fun allowedKeepsOffVisible() {
        assertTrue(offSegmentVisible(true))
    }

    @Test fun confirmedDisallowHidesOff() {
        assertFalse(offSegmentVisible(false))
    }

    @Test fun stateDefaultsToVisibleWhenTheProducerSaysNothing() {
        assertTrue("ReadingRowState 默认必须保留「关闭」格", ListeningRowState(false, false, false, -1).offAvailable)
    }

    /** 与分段表组合：三态经 offSegmentVisible 后，只有 false 才真的少掉「关闭」格。 */
    @Test fun segmentTableFollowsTheTriState() {
        assertTrue(noiseSegmentModes(offSegmentVisible(null), true).contains(NoiseMode.OFF))
        assertTrue(noiseSegmentModes(offSegmentVisible(true), true).contains(NoiseMode.OFF))
        assertFalse(noiseSegmentModes(offSegmentVisible(false), true).contains(NoiseMode.OFF))
    }
}