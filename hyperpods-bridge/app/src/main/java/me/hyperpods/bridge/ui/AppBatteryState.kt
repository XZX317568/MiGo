package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.AppBatterySnapshot

/** Correlates the initial App request, then accepts ordered reports from that physical session. */
internal class AppBatteryState {
    private var requestId = ""
    private var sessionId: Long? = null
    var snapshot = AppBatterySnapshot()
        private set

    /** 这次请求"应该早就回来了"的时刻：过了它就不再等带 id 的回包。 */
    private var requestDeadlineMs = 0L

    fun beginRequest(
        id: String,
        nowMs: Long = System.currentTimeMillis(),
        timeoutMs: Long = REQUEST_TIMEOUT_MS
    ) {
        requestId = id
        sessionId = null
        snapshot = AppBatterySnapshot()
        receivedAtMs = 0L
        requestDeadlineMs = nowMs + timeoutMs
    }

    fun hasNewPhysicalSession(report: AppBatterySnapshot): Boolean =
        sessionId?.let { report.sessionId > it } == true

    /** 最近一次接受回包的墙钟时间（0 = 从未收到）。 */
    private var receivedAtMs = 0L

    /**
     * 当前快照是不是已经不可信了。
     *
     * 连接**保持**不代表电量还在更新：`batteryInfo.size != 22` 时服务端只更新旧字段、不写这份
     * App 快照（磁贴那边早就用 `WidgetPresentation.STALE_AFTER_MS` 做了同样的判断，App 头图此前
     * 完全没有），于是头图会把很久以前的百分比当当前值一直显示。
     * 未知（从未收到 / 过期 / 时钟倒错超出宽限）一律按未知处理，渲染成「—」。
     */
    fun isStale(nowMs: Long, staleAfterMs: Long, clockToleranceMs: Long): Boolean {
        if (receivedAtMs <= 0L) return true
        val age = nowMs - receivedAtMs
        if (age < -clockToleranceMs) return true
        return age > staleAfterMs
    }

    fun accept(
        id: String?,
        report: AppBatterySnapshot,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (requestId.isEmpty()) return false
        if (!id.isNullOrEmpty()) {
            if (id != requestId) return false
        } else if (sessionId != report.sessionId && nowMs < requestDeadlineMs) {
            // 请求还在飞行中：只接受与已知会话一致的推送，别让旧会话的数字抢先。
            // 过了 deadline（服务端 destroyed / 后端未初始化时**根本不回包**，广播也可能丢），
            // 就接受这些无 id 推送 —— 否则 sessionId 永远为空、整场显示「—」，
            // 直到下一次 onResume 重发请求。
            return false
        }
        if (sessionId == report.sessionId && report.sequence < snapshot.sequence) return false
        sessionId = report.sessionId
        snapshot = report
        receivedAtMs = System.currentTimeMillis()
        return true
    }

    fun clear() = beginRequest("")

    internal companion object {
        /** 请求回包的最长等待；超时后不再"只认带 id 的回包"。 */
        const val REQUEST_TIMEOUT_MS = 3_000L
    }
}
