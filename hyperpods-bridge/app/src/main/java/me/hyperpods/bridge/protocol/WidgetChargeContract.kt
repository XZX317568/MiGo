package me.hyperpods.bridge.protocol

/**
 * 给主屏和负一屏的官方 MAML 小组件送同一份充电状态。
 *
 * 为什么需要：官方「电池」小组件的闪电角标写死了 `visibility=#chargeIcon_visibility**#is_phone_N`，
 * 只对手机槽生效（2×2 manifest 实测）。要让耳机槽也亮，只能改那份 MAML，
 * 并且由外部喂一个「耳机在充电」的布尔 —— 官方 provider 的 5 列里没有充电位。
 *
 * 发送方是本 App，接收方见 [WidgetHosts]。宿主拿不到我们的签名权限，
 * 所以这条广播不能用签名级权限当门槛；它只携带充电位、时效和公开图标编号，不含设备名/MAC。
 */
object WidgetChargeContract {

    const val ACTION = "me.hyperpods.bridge.action.WIDGET_CHARGE"

    /** 保留原主屏常量入口；实际发送通过 [WidgetHostBroadcasts] 覆盖两个宿主。 */
    val HOST = WidgetHosts.HOME.packageName

    /** 1 = 左耳在充电。 */
    const val EXTRA_CHARGE_LEFT = "chargeLeft"

    /** 1 = 右耳在充电。 */
    const val EXTRA_CHARGE_RIGHT = "chargeRight"

    /** 1 = 充电盒在充电。 */
    const val EXTRA_CHARGE_CASE = "chargeCase"
    /** Wall-clock expiry in ms (legacy/diagnostic); no device identity is included. */
    const val EXTRA_VALID_UNTIL = "validUntil"
    /**
     * Wall-clock expiry in epoch seconds (`int`) for MAML `<BroadcastBinder>`.
     * HyperOS 4 MAML binds `type="int"` reliably across all stock widgets, whereas `type="long"`
     * is unused in stock MAML binders and reads back as 0.
     */
    const val EXTRA_VALID_UNTIL_SEC = "validUntilSec"
    /** Public catalogue index only; contains no personal or pairing data. */
    const val EXTRA_ART_ID = "artId"

    /** Floors to whole seconds so public MAML never outlives the publisher lease. */
    fun validUntilSec(validUntilMs: Long): Int =
        if (validUntilMs <= 0L) 0 else (validUntilMs / 1000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
