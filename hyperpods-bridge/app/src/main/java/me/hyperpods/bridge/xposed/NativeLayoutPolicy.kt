package me.hyperpods.bridge.xposed

import kotlin.math.roundToInt

internal object NativeLayoutPolicy {
    const val SPLIT_WIDTH_DP = 840
    const val SIDEBAR_WIDTH_DP = 264

    data class Padding(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun isWide(availableWidthPx: Int, density: Float): Boolean =
        density.isFinite() && density > 0 && availableWidthPx / density >= SPLIT_WIDTH_DP

    fun sidebarWidth(density: Float): Int = (SIDEBAR_WIDTH_DP * density).roundToInt()

    /**
     * 详情页顶部内边距 = 宿主原 padding 与**「标题栏压住的高度」**取较大值。
     *
     * 2026-10-19 两次真机结论合起来看：
     *  · padfix3：宿主自己把 `NestedScrollView.top` 排到了标题栏高度（331px）时，我们再补 inset
     *    就是纯多出来的空白（用户原话「上面留白一片，滑了也没动」）→ 那种情况 overlap = 0，本函数原样返回；
     *  · layout2d：进二级页时 `NestedScrollView.top = 0`、内容 `LinearLayout.top = 42`，
     *    第一张卡的上沿被标题栏压住 331px → 用户看到的"进去不在最上面，在中间"。
     *    这时 overlap = inset.top - scroll.top = 331，必须补上这段，卡片才会从标题栏下面开始。
     *
     * 所以调用方传的是**已经被压住的高度**（overlap），不是裸的 inset；取 `max` 而不是相加，
     * 避免"宿主自己留了 padding + 我们再加一次"的双重留白。
     */
    @Suppress("UNUSED_PARAMETER")
    fun detailPadding(original: Padding, overlapTop: Int): Padding =
        Padding(original.left, maxOf(original.top, overlapTop.coerceAtLeast(0)), original.right, original.bottom)
}
