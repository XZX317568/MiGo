package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** 磁贴一点就切下一个模式：顺序与"未知"的兜底都钉在这里。 */
class ModeCycleTest {

    @Test
    fun cyclesNoiseCancellationTransparencyAdaptive() {
        assertEquals(NoiseMode.TRANSPARENCY, ModeCycle.next(NoiseMode.NOISE_CANCELLATION))
        assertEquals(NoiseMode.ADAPTIVE, ModeCycle.next(NoiseMode.TRANSPARENCY))
        assertEquals(NoiseMode.NOISE_CANCELLATION, ModeCycle.next(NoiseMode.ADAPTIVE))
    }

    @Test
    fun devicesWithoutAdaptiveSkipStraightBackToNoiseCancellation() {
        // AirPods Pro 一代只有 LISTENING_MODE：确认态永远不会变成自适应，必须跳过这一格。
        assertEquals(
            NoiseMode.NOISE_CANCELLATION,
            ModeCycle.next(NoiseMode.TRANSPARENCY, adaptiveOk = false)
        )
        assertEquals(NoiseMode.ADAPTIVE, ModeCycle.next(NoiseMode.TRANSPARENCY, adaptiveOk = true))
    }

    @Test
    fun offlineOrUnknownFallsBackToNoiseCancellation() {
        assertEquals(NoiseMode.NOISE_CANCELLATION, ModeCycle.next(-1))
        assertEquals(NoiseMode.NOISE_CANCELLATION, ModeCycle.next(NoiseMode.OFF))
        assertEquals(NoiseMode.NOISE_CANCELLATION, ModeCycle.next(99))
    }
}
