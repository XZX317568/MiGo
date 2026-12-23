package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode

/**
 * What a tap on the mode tile should switch to.
 *
 * Order is the one people actually use: 降噪 → 通透 → 自适应 → 降噪. Unknown/offline falls back to
 * 降噪 (the safe default when the buds come into range). Kept pure so the tile and its test agree.
 */
internal object ModeCycle {
    /**
     * @param adaptiveOk 设备是否支持自适应音频（AirPods Pro 一代只有 LISTENING_MODE）。
     *   false 时「通透 → 自适应」那一格跳过，直接回降噪 —— 否则确认态永远不动，
     *   磁贴会卡在通透回不去（2026-10-27 磁贴复核 M3）。
     */
    fun next(current: Int, adaptiveOk: Boolean = true, modelNumber: String = ""): Int {
        if (!AirPodsModels.of(modelNumber).transparency) {
            return if (current == NoiseMode.NOISE_CANCELLATION) NoiseMode.OFF else NoiseMode.NOISE_CANCELLATION
        }
        return when (current) {
        NoiseMode.NOISE_CANCELLATION -> NoiseMode.TRANSPARENCY
        NoiseMode.TRANSPARENCY -> if (adaptiveOk) NoiseMode.ADAPTIVE else NoiseMode.NOISE_CANCELLATION
        NoiseMode.ADAPTIVE -> NoiseMode.NOISE_CANCELLATION
        else -> NoiseMode.NOISE_CANCELLATION
        }
    }
}
