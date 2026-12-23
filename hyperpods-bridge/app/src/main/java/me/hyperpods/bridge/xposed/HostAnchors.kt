package me.hyperpods.bridge.xposed

/**
 * 宿主 ROM 的锚点类名 —— **全仓唯一出处**。
 *
 * 为什么集中：这些字符串是"猜宿主内部结构"的接口，ROM 一升级就可能变。以前同一批类名
 * 在 FeatureUiInjector / SettingsInjector / BatteryUiInjector 各抄一份，改名时容易漏，
 * 漏了就是静默失效（某条注入链悄悄不工作，页面上还照旧）。现在：
 *  - 所有宿主类名字面量只在这里出现；
 *  - `HostAnchorsTest` 钉住这些字面量，改名必须是一次有意识的改动；
 *  - 各注入器的 `class not found` 日志仍各自打印缺的是哪一个锚点。
 *
 * 已知局限（本批未解决）：找不到锚点后**没有统一的降级 UI**，仍是日志可见、用户不可见。
 * 升级成"页面内可见的降级提示"需要单独批次（台账已记）。
 */
internal object HostAnchors {
    /** 设置页里 AirPods 相关的 Activity（JavaActivity，插件宿主）。 */
    const val JAVA_ACTIVITY = "plugin.settings.java.JavaActivity"

    /** AirPods 设置详情页 Fragment（页面注入的主锚点）。 */
    const val AIRPODS_FRAGMENT = "plugin.settings.java.airpods.MiuiAirpodsFragment"

    /** Native TextPreference: opens MiuiAirPodsAutoConnectHelpFragment, not a device switch. */
    const val AUTO_CONNECT_HELP = "AutoConnectHelp"

    /** 降噪控制（ANC）控制器。 */
    const val ANC_CONTROLLER = "plugin.settings.java.airpods.AncController"

    /** 佩戴检测设置控制器（开关同步用）。 */
    const val WEAR_CTRL = "plugin.settings.java.airpods.WearDetectionController"

    /** 官方电量卡的状态上下文：`getChargingState()` 是官方图标充电开关的来源。 */
    const val HEADSET_STATE = "plugin.settings.java.airpods.AirPodsHeadsetStateContext"

    /** 官方电量卡（AirPods 双子款）。 */
    const val TWS_AIRPODS = "plugin.settings.java.tws.MiuiHeadsetBatteryAirPods"

    /** 官方电量卡（AirPods 单子款）。 */
    const val TWS_AIRPODS_SINGLE = "plugin.settings.java.tws.MiuiHeadsetBatteryAirPodsSingle"

    /** 官方电量卡基类。 */
    const val TWS_BASE = "plugin.settings.java.tws.MiuiHeadsetBattery"
}
