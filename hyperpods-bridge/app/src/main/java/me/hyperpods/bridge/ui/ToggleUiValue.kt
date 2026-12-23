package me.hyperpods.bridge.ui

/**
 * 「开关的界面真值 ↔ 设备真值」之间那道**方向映射**(纯对象,不碰 View / Binder,可单测)。
 *
 * 为什么需要它:`allow_off`(协议语义 = "允许聆听模式里出现「关闭」")在界面上被换了名字 ——
 * 行标题改叫「禁用关闭聆听模式」,UI 上打开 = **不许**关闭,与设备真值**正好相反**。
 * 于是这一个开关读要取反、写也要取反,而它旁边 40+ 个开关全是同向的;把取反散在
 * `IosRow.readBoolOf` / `writeBoolOf` 里,没人看得出来哪一行是特例。
 *
 * 收敛成一条判据:[INVERTED_IDS] 里点名的 id(**现在只有 `allow_off`**)才取反,其余原样。
 * 列表空着就整体退化成恒等 —— 反向这件事只关于 id,与开关当前值、与页面都无关。
 *
 * 两个方向都从这里过:
 *   · [toUi]    读:`getToggle(id)` 的成功结果 → 界面/开关该显示的值;(失败时调用方根本拿不到结果)
 *   · [toDevice] 写:开关被点的值 → 该写给 `setToggle(id, …)` 的值。
 * 二者互为逆运算([toUi] 之后再 [toDevice] 回到原值),单测 ToggleUiValueTest 钉死这一点。
 */
internal object ToggleUiValue {

    /** 界面方向与设备方向**相反**的 toggle id。新增一个反向开关 = 在这里加一行。 */
    val INVERTED_IDS: Set<String> = setOf("allow_off")

    /** 这个 id 的方向是不是反的。 */
    fun isInverted(id: String): Boolean = id in INVERTED_IDS

    /** 设备真值 → 界面值(读成功 [deviceValue] 之后调用;fallback 由调用方先按同一规则取反)。 */
    fun toUi(id: String, deviceValue: Boolean): Boolean =
        if (isInverted(id)) !deviceValue else deviceValue

    /** 界面值 → 该写进设备的值(开关被点之后调用)。 */
    fun toDevice(id: String, uiValue: Boolean): Boolean =
        if (isInverted(id)) !uiValue else uiValue
}