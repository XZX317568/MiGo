package me.hyperpods.bridge.service

import me.hyperpods.bridge.AirPodsResult

/**
 * 「控制通道刚好在待命」时那次模式点击的重试节奏（纯策略，可单测）。
 *
 * 背景（2026-10-19 hubmode1）：融合设备中心那张原生卡片的噪声按钮由我们接管后，
 * 点击会先请服务把控制通道拉起来（`request_connect`），再下发模式。刚发的重建请求
 * 不可能立刻完成 —— 第一次 `setNoiseMode` 会返回 [AirPodsResult.ERR_NOT_CONNECTED]。
 * 直接放弃等于"点了没反应"，所以给两次有界重试；**只对"未连接"重试**，其它错误绝不重发
 * （避免把一次失败变成两次写入，见 mode-loop 的教训）。
 */
internal object ModeRetryPolicy {

    /** 第 1、2 次重试的延迟；用完就放弃并记日志。 */
    private val DELAYS_MS = longArrayOf(1_500L, 3_500L)

    /**
     * @param attempt 已经重试过几次（0 = 首次下发之后）
     * @param firstResult 首次 `setNoiseMode` 的返回码
     * @return 还要等多少毫秒再试；null = 不再重试
     */
    fun nextDelayMs(attempt: Int, firstResult: Int): Long? {
        if (firstResult != AirPodsResult.ERR_NOT_CONNECTED) return null
        return DELAYS_MS.getOrNull(attempt)
    }

    /** 日志用：总共会尝试几次（含首次）。 */
    fun maxAttempts(): Int = DELAYS_MS.size + 1
}
