package me.hyperpods.bridge.protocol

/** System widget caches expire from the received battery report, never from a repeat broadcast. */
object WidgetBatteryFreshness {
    const val TTL_MS = 10 * 60 * 1000L

    fun remainingMs(readingAtMs: Long, nowMs: Long): Long {
        if (readingAtMs <= 0L) return 0L
        val age = nowMs - readingAtMs
        return if (age in 0 until TTL_MS) TTL_MS - age else 0L
    }

    fun isFresh(readingAtMs: Long, nowMs: Long): Boolean = remainingMs(readingAtMs, nowMs) > 0L

    fun expiresAtWallMs(readingAtMs: Long, nowMs: Long, wallNowMs: Long): Long {
        val remaining = remainingMs(readingAtMs, nowMs)
        return if (remaining > 0L) wallNowMs + remaining else 0L
    }
}
