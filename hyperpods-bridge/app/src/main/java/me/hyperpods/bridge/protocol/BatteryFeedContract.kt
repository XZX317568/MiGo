package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.ModuleContract

/**
 * 「设备电量」跨进程契约：App 进程（AACP 回包）→ 手机管家进程（`WidgetProvider.query`）。
 *
 * 为什么必须单独抽出来（2026-10-22 `secbatt2`）：
 *  · 上一版发送方（`SecurityCenterBatteryFeed`）用的是 `…action.BATTERY_METADATA`，
 *    而所谓「接收器」`BatteryMetadataBridge.registerReceiver`（该文件 2026-11-22 已删）听的是 `…action.BT_BATTERY_META`，
 *    且那只接收器**只在蓝牙/设置进程装过、手机管家进程从来没装过** ——
 *    广播发出去等于扔进真空：小组件里永远没有 AirPods，日志却说"已发布"。
 *  · 现在发送侧与接收侧都只引用本文件常量；`SecurityCenterWiringTest` 钉住
 *    「这个 action 字面量全仓只许出现一次」，再出现两个不同的 action 会测试红。
 *
 * 权限沿用 manifest 里的签名级权限 `BATTERY_METADATA`：接收器注册在手机管家进程，
 * 发送方是本 App 进程 —— 跨进程不能用 uid 比对（retractions R17），交给 OS 按签名校验。
 * 接收器因此只能是 `RECEIVER_EXPORTED` + 该权限（非导出收不到别的 uid 的广播）。
 */
object BatteryFeedContract {

    /** 本模块 → 手机管家进程：电量更新 / 清槽位。 */
    const val ACTION = "me.hyperpods.bridge.action.SECURITY_CENTER_BATTERY"

    /** 与 manifest 里 `<permission android:name="…BATTERY_METADATA">` 同名（signature 级）。 */
    const val PERMISSION = ModuleContract.BATTERY_METADATA_PERMISSION

    const val EXTRA_ADDRESS = "address"
    const val EXTRA_LEFT = "left"
    const val EXTRA_RIGHT = "right"
    const val EXTRA_CASE = "case"
    const val EXTRA_CLEAR = "clear"
    /** elapsedRealtime of the actual battery report; repeating it must not extend its lifetime. */
    const val EXTRA_READING_AT = "readingAt"

    /** 手机管家「设备电量」MAML 的数据 URI（接收侧收到更新后 notifyChange 触发重查）。 */
    const val WIDGET_URI =
        "content://com.miui.securitycenter.widgetProvider/getWearableAndHeadSetData"

    /** 路径片段，与 [WIDGET_URI] 保持一致（query 里按 path 过滤用）。 */
    const val WIDGET_PATH = "getWearableAndHeadSetData"
}
