package me.hyperpods.bridge.protocol

/**
 * 最近一次真实 AACP 电量报告，保留到控制通道**主动让出**（省电探针收尾）之后。
 *
 * 为什么需要它：官方 2×2「设备电量」只认 10 分钟内的读数（[WidgetBatteryFreshness]），
 * 而报告只在会话里收到。探针读完就关会话时，如果连读数一起抹掉，桌面会在“刚有数字”
 * 之后立刻变成空槽 —— 那是 BUG-02 的原始形态。真实断连 / 用户停止 / 换设备仍然清空，
 * 由 `ProtocolSession.clearBatteryFeed()` 负责。
 */
data class RetainedBatteryFeed(
    val address: String,
    val model: String,
    val left: Int,
    val right: Int,
    val case: Int,
    val leftCharging: Boolean,
    val rightCharging: Boolean,
    val caseCharging: Boolean,
    val readingAtMs: Long
) {
    fun hasReading(): Boolean = left in 0..100 || right in 0..100 || case in 0..100

    fun isFresh(nowMs: Long): Boolean =
        hasReading() && WidgetBatteryFreshness.isFresh(readingAtMs, nowMs)
}
