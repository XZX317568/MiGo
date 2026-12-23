package me.hyperpods.bridge.ui

/**
 * 行视图需要 Activity 才能做的事。行本身不认识 Activity / Intent / 页面栈，
 * 只把"用户点了什么"抛给宿主（MainActivity）。
 *
 * 2026-10-10 之后这里**不再有弹窗入口**：Apple 的选项是"进一个单选页"（右侧蓝勾），
 * 重命名也是"进一个带输入框的页"，所以一律走 [openChoicePage] / [openRenamePage]。
 * 用 Android 的 AlertDialog 会立刻露出"这不是 iOS"的马脚 —— 这正是本轮要消掉的东西。
 */
interface IosHost {
    /** 进二级页（pageId 见 MainActivity.PAGES）。 */
    fun openPage(pageId: String)

    /** 该行的选项 → 生成一个单选页（选项来自 row.choiceLabels()，当前值来自 row.choiceIndex()）。 */
    fun openChoicePage(row: IosRow)

    /** 重命名 → 生成一个带输入框的页（Apple「名称」页）。 */
    fun openRenamePage(row: IosRow)

    /**
     * 「按住 AirPods → 左/右」页（Apple 官方结构）：
     * 上半是「聆听模式 / Siri」单选，下半是「聆听模式」多选（带图标与副标题）+ 脚注。
     */
    fun openPressHoldPage(row: IosRow)

    /** 动作行：reconnect / system_settings / patch_widget / takeover / eq_reset / find_* … */
    fun runRowAction(action: String, row: IosRow)
}
