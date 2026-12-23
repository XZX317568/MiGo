package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.ui.AdaptiveCapsuleGeometry

/** Host circles need more room than App glyphs; keep an 8dp gap and 8dp outer inset. */
internal object NativeModeRowGeometry {
    data class Cell(val width: Int, val left: Int, val right: Int)

    fun cells(total: Int, count: Int, adaptiveIndex: Int, density: Float): List<Cell> {
        if (count <= 0) return emptyList()
        val halfGap = (4 * density).toInt().coerceAtMost(total.coerceAtLeast(0) / (count * 2 + 2))
        val available = (total - halfGap * (count * 2 + 2)).coerceAtLeast(0)
        val widths = AdaptiveCapsuleGeometry.widths(available.toFloat(), count, adaptiveIndex, 76 * density)
        var used = 0
        return List(count) { index ->
            val width = if (index == count - 1) available - used else widths[index].toInt()
            used += width
            Cell(width, halfGap * if (index == 0) 2 else 1,
                halfGap * if (index == count - 1) 2 else 1)
        }
    }
}
