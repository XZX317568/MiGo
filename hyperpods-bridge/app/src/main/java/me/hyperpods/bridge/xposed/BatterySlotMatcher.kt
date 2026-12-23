package me.hyperpods.bridge.xposed

/**
 * Matches battery-card value views to 左 / 右 / 充电盒, including unknown components whose
 * old percentage must be replaced by "-".
 *
 * HyperOS 4 dropped every layout id that card used to expose, so the columns can only be found
 * through their label TextViews. The arithmetic lives here, away from the view tree, because the
 * failure mode is purely positional: the box placeholder has no reading most of the time, and a
 * "fill whatever is still empty" fallback put the left bud's level under 充电盒 twice.
 */
internal object BatterySlotMatcher {

    /** "Write nothing here." */
    const val LEAVE: Int = -1

    /**
     * @param valueCenterX screen centre x of every placeholder, in walk order
     * @param anchorLeft   screen left edge of every column label, in walk order
     * @param anchorRight  screen right edge of the same label
     * @param anchorSlot   slot of that label: 0 = 左, 1 = 右, 2 = 充电盒
     * @param wanted       current levels; unknown values still own their slot for clearing
     * @param tolerance    how far outside its label's span a placeholder may sit and still
     *                     count as belonging to that column
     * @return per placeholder: the slot to write, or [LEAVE]
     */
    fun plan(
        valueCenterX: IntArray,
        anchorLeft: IntArray,
        anchorRight: IntArray,
        anchorSlot: IntArray,
        wanted: IntArray,
        tolerance: Int
    ): IntArray {
        val out = IntArray(valueCenterX.size) { LEAVE }
        if (valueCenterX.isEmpty()) return out

        if (anchorLeft.isEmpty() || anchorLeft.size != anchorRight.size ||
            anchorLeft.size != anchorSlot.size
        ) {
            // No usable column labels: **write nothing**.
            //
            // 2026-10-20 审查 S2-12。旧行为是"按视觉顺序依次填"，理由写的是"older layouts"。
            // 但真正的触发场景不是旧布局，而是**语言**：标签锚点来自纯中文白名单
            // （BatteryUiInjector.collectLabelTextViews 只认「左耳 / 右耳 / 充电盒 / 左 / 右」），
            // 英文或任何其它语言的系统里一个都匹配不到，于是左耳的电量被写到了「右」的占位符下面 ——
            // 不是数字不显示，是**数字挂在错误的标签下**，比留 "-" 更糟，而且没人能察觉。
            //
            // 留 "-" 是诚实的失败（README「注入页靠中文标签定位电量」那条限制的正确落点）；
            // id 寻址的写入（setBatteryText 那几条 LEFT_IDS/RIGHT_IDS/CASE_IDS）在调用方另有通路，
            // 与本函数互不影响。
            return out
        }

        // 一个槽只能被一个占位符填：原来两个占位符可能都指向同一个槽（于是同一个电量被写两遍，
        // 而另一个列空着）。
        val used = BooleanArray(3)
        for (i in valueCenterX.indices) {
            val x = valueCenterX[i]
            var bestSlot = LEAVE
            var bestDx = Int.MAX_VALUE
            for (j in anchorLeft.indices) {
                val dx = spanDistance(x, anchorLeft[j], anchorRight[j])
                if (dx < bestDx) {
                    bestDx = dx
                    bestSlot = anchorSlot[j]
                }
            }
            if (bestSlot < 0 || bestDx > tolerance) continue
            if (bestSlot !in wanted.indices || bestSlot !in used.indices) continue
            if (bestSlot in used.indices && used[bestSlot]) continue
            if (bestSlot in used.indices) used[bestSlot] = true
            out[i] = bestSlot
        }
        return out
    }

    /** 0 while [x] sits inside the label's span, otherwise the distance to the nearer edge. */
    private fun spanDistance(x: Int, left: Int, right: Int): Int {
        if (x < left) return left - x
        if (x > right) return x - right
        return 0
    }
}
