package me.hyperpods.bridge.protocol

/**
 * 连接期间「再要一次电量」的纯判据。
 *
 * 官方 2×2「设备电量」的读数寿命是 [WidgetBatteryFreshness.TTL_MS]（10 分钟），
 * 但 AACP 只在握手/准入时请求一次通知，之后耳机不主动报就再没有新包 ——
 * 于是稳定连着超过 10 分钟，桌面必然空，直到下一次重连/开合盖/写模式。
 *
 * 这里把续读限定成**有界**的：只在已准入的会话里、每 [MIN_GAP_MS] 最多一次，
 * 连续多次没有回包就退到 5 分钟节奏，不把耳机拖成常驻轮询。
 */
internal object BatteryRefreshPolicy {
    /** 两次请求之间的最短间隔。 */
    const val MIN_GAP_MS = 5 * 60 * 1000L
    /** 已有读数时提前多久续读（TTL 10 分钟 → 8 分钟开始续）。 */
    const val REFRESH_LEAD_MS = 2 * 60 * 1000L
    /** 连上却一直没有读数（或已经过期）时的最短重试间隔。 */
    const val MISSING_RETRY_MS = 60 * 1000L
    /** 连续多少次请求没有换来新读数后，退到 [MIN_GAP_MS]。 */
    const val MISSES_BEFORE_BACKOFF = 3

    /**
     * @param readingAtMs 最近一次真实读数时刻（单调时钟）；0 = 本会话还没读到。
     * @param lastRequestAtMs 上一次续读请求时刻；0 = 本会话还没请求过（由准入初始化）。
     * @param missesSinceReading 上次读数之后已发出、仍未见新包的请求数。
     */
    fun shouldRefresh(
        readingAtMs: Long,
        lastRequestAtMs: Long,
        nowMs: Long,
        missesSinceReading: Int = 0
    ): Boolean {
        if (lastRequestAtMs <= 0L || nowMs < lastRequestAtMs) return false
        val gap = nowMs - lastRequestAtMs
        val retry = if (missesSinceReading >= MISSES_BEFORE_BACKOFF) MIN_GAP_MS else MISSING_RETRY_MS
        if (readingAtMs <= 0L) return gap >= retry
        if (readingAtMs > nowMs) return false
        val age = nowMs - readingAtMs
        // 进入续读窗口（或已过期）之后按 60 秒重试；只有连续没回包才退到 5 分钟。
        if (age >= WidgetBatteryFreshness.TTL_MS - REFRESH_LEAD_MS) return gap >= retry
        return false
    }
}
