package me.hyperpods.bridge.ui

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 底槽分段（纯策略）：官方顺序 [关闭?] → 通透 → [自适应?] → 降噪。
 * 关键是「自适应」只在型号支持 ADAPTIVE_AUDIO 时出现、「关闭」只在开关开着时出现。
 */
class NoiseSegmentModesTest {

    @Test
    fun orderMatchesAppleWhenEverythingIsAvailable() {
        assertEquals(
            listOf(
                NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE, NoiseMode.NOISE_CANCELLATION
            ),
            noiseSegmentModes(withOff = true, withAdaptive = true)
        )
    }

    @Test
    fun adaptiveSegmentIsDroppedForModelsWithoutAdaptiveAudio() {
        assertEquals(
            "没有 ADAPTIVE_AUDIO 就不该有「自适应」那一格",
            listOf(NoiseMode.TRANSPARENCY, NoiseMode.NOISE_CANCELLATION),
            noiseSegmentModes(withOff = false, withAdaptive = false)
        )
        assertEquals(
            listOf(NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.NOISE_CANCELLATION),
            noiseSegmentModes(withOff = true, withAdaptive = false)
        )
    }

    @Test
    fun offSegmentOnlyAppearsWhenTheToggleIsOn() {
        assertEquals(
            listOf(NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE, NoiseMode.NOISE_CANCELLATION),
            noiseSegmentModes(withOff = false, withAdaptive = true)
        )
    }
}