package me.hyperpods.bridge.ui

/** Pixel geometry shared by drawing, touch mapping and layout tests. */
internal object AdaptiveCapsuleGeometry {
    fun widths(available: Float, count: Int, adaptiveIndex: Int, sideWidth: Float): List<Float> {
        if (count <= 0) return emptyList()
        val total = available.coerceAtLeast(0f)
        if (adaptiveIndex !in 0 until count) return List(count) { total / count }
        val side = sideWidth.coerceAtMost(total / (count + 1))
        return List(count) { if (it == adaptiveIndex) total - side * (count - 1) else side }
    }

    fun thumbWidth(width: Float, maximum: Float) = (width * .55f).coerceAtMost(maximum)

    /**
     * 滑块中心位置。
     *
     * [inset] 是与上下**一致的左右内缩**：2026-10-19 用户指出「边缘有缝隙，不美观」——
     * 拇指上下内缩了 2dp，左右却没内缩，于是滑到两端时拇指的圆头和轨道的圆头不同心，
     * 端部露出一小块灰色月牙，看着就是一条缝。左右也内缩同样距离后两头同心，缝就均匀了。
     */
    fun center(width: Float, thumb: Float, progress: Int, inset: Float = 0f) =
        inset + thumb / 2 +
            (width - 2 * inset - thumb).coerceAtLeast(0f) * progress.coerceIn(0, 100) / 100f
}
