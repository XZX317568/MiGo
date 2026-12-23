package me.hyperpods.bridge.protocol

/**
 * 电量读数新鲜度（复核 M1）：以前四个面各判各的 —— App 判「最后一次读数 >20min → —」，
 * 通知/注入页完全不判，组件/磁贴判的是「快照写入年龄」而不是读数年龄。
 * 半死会话里同一刻会出现 App「—」/ 通知「左 88%」/ 组件仍显示旧值。
 *
 * 现在服务端只认一个判据：读数时刻距今超过 [STALE_AFTER_MS] 就把电量当未知（-1），
 * 通知/注入页/组件/磁贴都从这条链取值。
 */
internal object BatteryFreshness {
    const val STALE_AFTER_MS = 20L * 60L * 1000L
    const val CLOCK_TOLERANCE_MS = 60_000L

    fun isFresh(
        readingAtMs: Long,
        nowMs: Long,
        staleAfterMs: Long = STALE_AFTER_MS,
        clockToleranceMs: Long = CLOCK_TOLERANCE_MS
    ): Boolean {
        if (readingAtMs <= 0L) return false
        val age = nowMs - readingAtMs
        if (age < -clockToleranceMs) return false
        return age <= staleAfterMs
    }
}