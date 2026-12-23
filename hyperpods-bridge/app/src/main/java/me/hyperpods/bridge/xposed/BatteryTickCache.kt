package me.hyperpods.bridge.xposed

/**
 * 设置页电量卡：这一拍要不要走整棵视图树。
 *
 * 背景（2026-10-25，阶段 1A）：卡片可见时使用短间隔安全轮询，而每一拍原来都要
 * ① `collectValueTextViews` 走一遍视图树（预算 4000 节点）、② 按 16 个 id 名各走一遍
 * （LEFT_IDS 6 + RIGHT_IDS 6 + CASE_IDS 4）、③ `collectLabelTextViews` 再走两遍。
 * 根视图退化成整页 decor 时，一次修复拍就是**十万级**节点访问，全在设置进程主线程上。
 *
 * 但**绝大多数拍根本没有东西要修**：宿主没改写我们的数字，树也没重建。
 * 那种情况下只要把「上一次写进去的文本」和「控件现在的文本」比一下，
 * 就能确定这一拍可以跳过全部遍历。
 *
 * 可见时的低频轮询只作兜底；正常状态变化和宿主改写由推送/监听立即修复。
 * 本缓存省掉的是兜底拍里的整棵视图树遍历，而不是改变事件响应路径。
 *
 * ## 为什么把状态放在这个类里
 *
 * 第一版把判据写成无状态的 `decide(cached, actual, ...)`，调用方在注入器里拼参数。
 * 负向自测时把注入器改成"两边都读实时文本"，**测试没抓到** —— 因为守卫只查源码字符串。
 * 现在状态和判据在同一个类里，测试驱动真实的状态迁移（写 → 被宿主改写 → 再判），
 * 那种变异会让测试红。
 */
internal class BatteryTickCache {

    /** 这一拍走便宜路径还是完整路径。 */
    enum class Pass { CHEAP, FULL }

    /** 上一次完整路径写进去的文本（不是控件现在的文本）。 */
    private var stored: List<String?> = emptyList()
    private var primed = false
    private var ticksSinceFullPass = 0

    /** 供测试断言：缓存里现在记着几条。 */
    internal fun storedSize(): Int = stored.size

    /** 供测试断言：距上次完整路径过了几拍。 */
    internal fun ticks(): Int = ticksSinceFullPass

    /**
     * 决定这一拍怎么走。
     *
     * @param liveTexts 控件**现在**的文本（与上次 [remember] 的列表同序）
     * @param attached 这些控件现在是否还挂在窗口上（同序）
     * @param rootChanged 根视图换了（页面重建），或调用方要求强制完整路径
     */
    fun decide(
        liveTexts: List<String?>,
        attached: List<Boolean>,
        rootChanged: Boolean
    ): Pass {
        if (rootChanged) return Pass.FULL
        if (!primed) return Pass.FULL
        if (stored.size != liveTexts.size) return Pass.FULL
        if (stored.size != attached.size) return Pass.FULL
        for (i in stored.indices) {
            // 脱窗 = 卡片重建了，缓存里的视图已经不代表屏幕上的东西。
            if (!attached[i]) return Pass.FULL
            // 宿主把我们的数字改回去了（HyperOS 4 会自己写 10% 级旧值 / 写回 "-"）。
            if (stored[i] != liveTexts[i]) return Pass.FULL
        }
        // 兜底：视图可能在**同一棵根**里被换成新的子视图（宿主重新 inflate 一块），
        // 而旧视图仍挂在窗口上、文本也没变。那种情况下只有重新走一遍树才看得见。
        if (ticksSinceFullPass >= FULL_PASS_EVERY_TICKS) return Pass.FULL
        return Pass.CHEAP
    }

    /** 完整路径走完之后，记下这一拍真正写进去的文本。 */
    fun remember(writtenTexts: List<String?>) {
        stored = writtenTexts.toList()
        primed = true
        ticksSinceFullPass = 0
    }

    /** 便宜路径走完一拍：只推进计数，**不动** stored（动了就等于自己把证据擦了）。 */
    fun noteCheapTick() {
        ticksSinceFullPass++
    }

    /** 页面释放 / 根视图换了：整张作废。 */
    fun forget() {
        stored = emptyList()
        primed = false
        ticksSinceFullPass = 0
    }

    /**
     * 两次完整路径之间允许的便宜拍数。
     *
     * Host text-change and repaint events repair immediately. This only backs up a child replacement
     * that emits no callback: two five-second ticks bound that case to ten seconds.
     */
    companion object {
        const val FULL_PASS_EVERY_TICKS = 1
    }
}
