package me.hyperpods.bridge.service

/**
 * 低电量提醒去重的持久化：保留已提醒耳机与 20 / 10 / 5% 当前档位，兼容只有耳机集合的旧记录。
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
        if (nowMs < atMs - CLOCK_TOLERANCE_MS) return emptySet()
        return if (nowMs - atMs <= TTL_MS) notified else emptySet()
    }

    fun encode(notified: Set<Int>): String = notified.sorted().joinToString(",")

    fun decode(raw: String?): Set<Int> = raw.orEmpty()
        .split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it >= 0 }
        .toSet()

    /** Additive stage record; an older saved bud id still resumes at the original 20% tier. */
    fun encodeThresholds(values: Map<Int, Int>): String = values.entries
        .filter { (bud, threshold) -> bud in LowBatteryAlert.BUDS && isThreshold(threshold) }
        .sortedBy { it.key }
        .joinToString(",") { (bud, threshold) -> "$bud:$threshold" }

    fun decodeThresholds(raw: String?, notified: Set<Int>): Map<Int, Int> {
        val decoded = raw.orEmpty().split(',').mapNotNull { token ->
            val fields = token.trim().split(':', limit = 2)
            if (fields.size != 2) return@mapNotNull null
            val bud = fields[0].toIntOrNull() ?: return@mapNotNull null
            val threshold = fields[1].toIntOrNull() ?: return@mapNotNull null
            if (bud !in LowBatteryAlert.BUDS || !isThreshold(threshold)) null else bud to threshold
        }.toMap()
        return notified.sorted().associateWith { decoded[it] ?: LowBatteryAlert.NOTIFY_AT_OR_BELOW }
    }

    private fun isThreshold(value: Int) = value == LowBatteryAlert.NOTIFY_AT_OR_BELOW ||
        value == LowBatteryAlert.NEXT_NOTIFY_AT_OR_BELOW || value == LowBatteryAlert.FINAL_NOTIFY_AT_OR_BELOW
}
