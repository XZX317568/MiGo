package me.hyperpods.bridge.protocol

/**
 * 「音频在对端」这条记忆的有效期（connection-review M3）。
 *
 * 以前它是 App 侧一枚没有过期时间的持久布尔：蓝牙侧 A2DP 的 10 分钟 TTL 会被它反复续期，
 * A2DP 掉了也不自愈（蓝牙侧自己写过这个教训）。现在写入时带时间戳，读/同步时按 TTL 失效。
 */
internal object PeerHoldPolicy {
    const val TTL_MS = 10L * 60L * 1000L

    /** Small clock adjustments retain the old tolerance; a larger rollback invalidates memory. */
    const val CLOCK_TOLERANCE_MS = 60_000L

    /** 墙钟放在这里，别写进 ProtocolSession（它有「不用墙钟做判断」的守卫测试）。 */
    fun nowMs(): Long = runCatching { System.currentTimeMillis() }.getOrDefault(0L)

    fun active(holds: Boolean, atMs: Long, nowMs: Long): Boolean {
        if (!holds || atMs <= 0L) return false
        return nowMs - atMs in -CLOCK_TOLERANCE_MS..TTL_MS
    }
}
