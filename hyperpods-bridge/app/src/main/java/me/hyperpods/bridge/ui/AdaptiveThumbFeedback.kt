package me.hyperpods.bridge.ui

import kotlin.math.abs

/** Touch-only feedback. At rest, the approved thumb geometry and paint are unchanged. */
internal object AdaptiveThumbFeedback {
    /**
     * 2026-10-19 用户反馈「拖动时有些不跟手 / 些许不好」后，**按下放大全部取消**：
     * 手指按下的 110ms 里拇指一边变大一边跟手，视觉上就是"尺寸在动、位置也在动"，
     * 这种双运动最容易让人感觉不精准。现在按下只加重阴影（高度/宽度/透明度都不变）。
     */
    fun widthScale(lift: Float) = 1f
    fun heightScale(lift: Float) = 1f
    fun opacity(lift: Float) = 1f

    /** A small resisted visual displacement; never part of the transmitted strength. */
    fun edgeOffset(rawProgress: Float, travel: Float, density: Float): Float {
        val excess = (rawProgress - rawProgress.coerceIn(0f, 100f)) * travel / 100f
        val limit = 2f * density
        return excess / (1f + abs(excess) / limit)
    }
}
