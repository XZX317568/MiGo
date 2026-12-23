package me.hyperpods.bridge.widget

import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R

/**
 * 聆听模式的标签/图标**唯一一张表**（复核 L5）：通知、组件、磁贴此前各写一份 when，
 * 三份漂移过风险（同一模式在通知和磁贴显示不同名字/图标）。
 */
internal object ModeVisuals {

    fun labelRes(mode: Int): Int = when (mode) {
        NoiseMode.NOISE_CANCELLATION -> R.string.mode_anc
        NoiseMode.TRANSPARENCY -> R.string.mode_transparency
        NoiseMode.ADAPTIVE -> R.string.mode_adaptive
        else -> R.string.mode_off
    }

    fun iconRes(mode: Int): Int = when (mode) {
        NoiseMode.NOISE_CANCELLATION -> R.drawable.ic_mode_anc
        NoiseMode.TRANSPARENCY -> R.drawable.ic_mode_transparency
        NoiseMode.ADAPTIVE -> R.drawable.ic_mode_adaptive
        else -> R.drawable.ic_mode_off
    }
}