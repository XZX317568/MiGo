package me.hyperpods.bridge.protocol

/**
 * 手机管家进程 → 主屏和负一屏：告诉两个宿主往哪个槽里放了谁。
 *
 * 为什么要单独一条：MAML 的图标/闪电原本按 `device_type` 选，但「右耳」和「充电盒」都可能落在
 * 手柄槽或穿戴槽里，type 区分不了它们 —— 只能由决定槽位的那一侧（本模块的 Cursor 改写）告诉宿主。
 * 这条广播从手机管家进程（uid 1000，系统）发出，只带槽位归属和读数有效标记，不含设备身份信息。
 *
 * 反向还有一条 [ACTION_REQUEST]（App → 手机管家）：补丁重载宿主之后，「槽位归属」那一包很容易
 * 在 MAML 重新加载的那一刻丢掉，而补发只有手机管家在**查询时**才做（实测最长等 25 秒），
 * 这段时间第 2 格会画成官方的手柄图标。App 补完丁直接点一下这条请求，手机管家立刻重发一次。
 */
object WidgetLayoutContract {

    const val ACTION = "me.hyperpods.bridge.action.WIDGET_LAYOUT"
    val HOST = WidgetHosts.HOME.packageName

    /** App → 手机管家：请立刻把「槽位归属」再发一次（绕过 5 秒节流）。 */
    const val ACTION_REQUEST = "me.hyperpods.bridge.action.WIDGET_LAYOUT_REQUEST"

    /** 请求的接收方：WidgetProvider 与接收器实际运行于 com.miui.securitycenter.remote。 */
    const val REQUEST_TARGET = "com.miui.securitycenter"

    /** 手柄槽（第 2 格）里是谁：0 空 / 1 右耳 / 2 充电盒。 */
    const val EXTRA_SLOT_G = "slotG"

    /** 穿戴槽（第 3 格）里是谁：同上。 */
    const val EXTRA_SLOT_W = "slotW"

    /** 第一格是不是右耳：0 左耳或空，1 右耳（左耳没有读数时）。 */
    const val EXTRA_SLOT_0 = "slot0"
    /** The headset slot contains an actual reading, including 0%; not an uninitialized ROM zero. */
    const val EXTRA_HAS_HEADSET = "hasHeadset"
}
