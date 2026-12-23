package me.hyperpods.bridge.ui

import me.hyperpods.bridge.NoiseMode

/** Reference row geometry in pixels. No state writes belong to a layout transition. */
internal object AppleModeGeometry {
    fun widths(total: Float, modes: List<Int>, selected: Int): List<Float> {
        if (modes.isEmpty()) return emptyList()
        val available = total.coerceAtLeast(0f)
        if (selected != NoiseMode.ADAPTIVE || NoiseMode.ADAPTIVE !in modes)
            return List(modes.size) { available / modes.size }
        // Approved original proportions, with a modestly shorter editor (60% -> 50%).
        val sideCount = modes.count { it != NoiseMode.OFF && it != NoiseMode.ADAPTIVE }
        return modes.map {
            when (it) {
                NoiseMode.OFF -> 0f
                NoiseMode.ADAPTIVE -> available * .5f
                else -> available * .5f / sideCount
            }
        }
    }

    fun thumbWidth(total: Float, density: Float): Float =
        (total * .175f).coerceIn(0f, 72f * density)

    /** 当前模式还在不在可见分段里：allow_off=false 时「关闭」可能被整格拿掉。 */
    fun hasVisibleSelection(modes: List<Int>, selected: Int): Boolean = selected in modes

    fun selectedCenter(widths: List<Float>, modes: List<Int>, selected: Int): Float {
        val index = modes.indexOf(selected)
        if (index < 0) return 0f
        return widths.take(index).sum() + widths[index] / 2
    }

    /** Clamp spring overshoot so disappearing cells never acquire negative bounds. */
    fun interpolate(from: List<Float>, to: List<Float>, fraction: Float): List<Float> {
        require(from.size == to.size)
        val t = fraction.coerceIn(0f, 1f)
        return from.indices.map { from[it] + (to[it] - from[it]) * t }
    }
}
