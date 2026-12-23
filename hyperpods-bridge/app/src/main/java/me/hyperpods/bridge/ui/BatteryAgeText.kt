package me.hyperpods.bridge.ui

import android.content.Context
import me.hyperpods.bridge.R

/** Rounded relative ages shared by App battery and notification presentation. */
internal object BatteryAgeText {
    enum class Unit { NOW, MINUTE, HOUR, DAY }
    data class Age(val unit: Unit, val amount: Long = 0)

    fun age(observedAtMs: Long, nowMs: Long): Age {
        val elapsed = (nowMs - observedAtMs).coerceAtLeast(0L)
        return when {
            elapsed < 60_000 -> Age(Unit.NOW)
            elapsed < 3_600_000 -> Age(Unit.MINUTE, ((elapsed + 30_000) / 60_000).coerceAtMost(59))
            elapsed < 86_400_000 -> Age(Unit.HOUR, ((elapsed + 1_800_000) / 3_600_000).coerceAtMost(23))
            else -> Age(Unit.DAY, (elapsed + 43_200_000) / 86_400_000)
        }
    }

    fun relative(context: Context, observedAtMs: Long, nowMs: Long): String {
        val age = age(observedAtMs, nowMs)
        return when (age.unit) {
            Unit.NOW -> context.getString(R.string.battery_age_now)
            Unit.MINUTE -> context.getString(R.string.battery_age_minutes, age.amount)
            Unit.HOUR -> context.getString(R.string.battery_age_hours, age.amount)
            Unit.DAY -> context.getString(R.string.battery_age_days, age.amount)
        }
    }

    fun report(context: Context, observedAtMs: Long, nowMs: Long, approximate: Boolean): String =
        context.getString(if (approximate) R.string.battery_age_broadcast else R.string.battery_age_report,
            knownRelative(context, observedAtMs, nowMs))

    private fun knownRelative(context: Context, observedAtMs: Long, nowMs: Long): String =
        if (observedAtMs > 0L && observedAtMs <= nowMs) relative(context, observedAtMs, nowMs)
        else context.getString(R.string.battery_age_unknown)

    fun caseReport(context: Context, observedAtMs: Long, nowMs: Long, historical: Boolean): String =
        context.getString(if (historical) R.string.battery_case_history_age else R.string.battery_case_report_age,
            knownRelative(context, observedAtMs, nowMs))

    fun summary(context: Context, reading: me.hyperpods.bridge.backend.BatteryDisplaySnapshot, nowMs: Long): String =
        buildList {
            if (reading.left.level >= 0 || reading.right.level >= 0 ||
                (reading.case.level >= 0 && reading.observedAtElapsedMs > 0L))
                add(report(context, reading.observedAtElapsedMs, nowMs, reading.approximate))
            if (reading.case.level >= 0 && separateCaseAge(reading, nowMs))
                add(caseReport(context, reading.caseObservedAtElapsedMs, nowMs, reading.caseHistorical))
        }.joinToString("\n")

    private fun separateCaseAge(reading: me.hyperpods.bridge.backend.BatteryDisplaySnapshot, nowMs: Long) =
        reading.caseHistorical || reading.caseObservedAtElapsedMs !in 1..nowMs ||
            reading.observedAtElapsedMs !in 1..nowMs ||
            age(reading.caseObservedAtElapsedMs, nowMs) != age(reading.observedAtElapsedMs, nowMs)

    /** 10 分钟内的常规读数不再在首页写一行时间：Apple 的页面根本没有这一行。 */
    internal const val QUIET_FRESH_MS = 10 * 60_000L

    /**
     * 首页那行「耳机报告 · 约 N 分钟前」只在**用户无法从别处知道**时出现：
     * 广播估算、充电盒历史读数、读不到时间，或读数已经超过 10 分钟（接近过期）。
     * 常规的「刚刚 / 约 5 分钟前」只是噪声。
     */
    fun worthAnnouncing(
        reading: me.hyperpods.bridge.backend.BatteryDisplaySnapshot,
        nowMs: Long
    ): Boolean {
        if (reading.left.level < 0 && reading.right.level < 0 && reading.case.level < 0) return false
        if (reading.approximate) return true
        fun stale(at: Long) = at <= 0L || at > nowMs || nowMs - at >= QUIET_FRESH_MS
        if (stale(reading.observedAtElapsedMs)) return true
        return reading.case.level >= 0 && !reading.caseHistorical && stale(reading.caseObservedAtElapsedMs)
    }
}
