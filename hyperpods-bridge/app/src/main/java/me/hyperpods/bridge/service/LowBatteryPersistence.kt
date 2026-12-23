package me.hyperpods.bridge.service

/**
 * 低电量提醒去重的持久化（复核 L3）：以前 `lowBatteryShown` 只在内存里，服务进程重启后
 * 仍 ≤20% 的耳机还会再提醒一次，与「一条会话只提醒一次」的承诺不符。
 *
 * 这里只管「值不值得恢复」与编解码；TTL 是安全网（进程死掉且没有收到断连回调时，
 * 旧记录不能无限期压掉新提醒）。
 */
internal object LowBatteryPersistence {
    const val TTL_MS = 6L * 60L * 60L * 1000L
    const val CLOCK_TOLERANCE_MS = 60_000L

    fun nowMs(): Long = runCatching { System.currentTimeMillis() }.getOrDefault(0L)

    fun shouldRestore(notified: Set<Int>, atMs: Long, nowMs: Long): Set<Int> {
        if (notified.isEmpty() || atMs <= 0L) return emptySet()
        if (nowMs < atMs - CLOCK_TOLERANCE_MS) return notified
        return if (nowMs - atMs <= TTL_MS) notified else emptySet()
    }

    fun encode(notified: Set<Int>): String = notified.sorted().joinToString(",")

    fun decode(raw: String?): Set<Int> = raw.orEmpty()
        .split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it >= 0 }
        .toSet()
}