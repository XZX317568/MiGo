package me.hyperpods.bridge.protocol

/**
 * Screen-visible battery publication cadence. Event-driven state changes still publish
 * immediately; this policy only controls the bounded catch-up tick while the screen is on.
 */
object BatteryPushPolicy {
    const val FAST_TICK_MS = 10_000L
    const val STABLE_TICK_MS = 30_000L
    const val FAST_WINDOW_MS = 30_000L
    /** Source-compatible alias for callers/tests that used the old cadence. */
    const val TICK_MS = FAST_TICK_MS
    const val KEEPALIVE_MS = 60_000L

    fun shouldTick(connected: Boolean, screenInteractive: Boolean): Boolean =
        connected && screenInteractive

    /** Delay for the next repeat, measured from the current connected-screen epoch. */
    fun nextDelayMs(connectedSinceMs: Long, nowMs: Long): Long {
        if (connectedSinceMs <= 0L) return FAST_TICK_MS
        return if (nowMs - connectedSinceMs < FAST_WINDOW_MS) FAST_TICK_MS else STABLE_TICK_MS
    }
}
