package me.hyperpods.bridge.xposed

/**
 * Safety-net cadence for the Settings battery card.
 *
 * HyperOS 4 can rewrite "-" placeholders and ten-percent readings. Host repaint hooks, text-change
 * repair and shared service snapshots handle those events immediately; a five-second read is only
 * a bounded fallback for missed callbacks or recycled child views. Hidden pages do no periodic work.
 *
 * The page lifecycle and repaint hooks restart the timer. Hidden pages have no timer.
 */
internal object BatteryPollPolicy {
    /** Visible-card fallback; ordinary state and repaint events do not wait for it. */
    const val VISIBLE_MS = 5_000L

    /** Zero means no scheduled pass. It must never be posted as a zero-delay loop. */
    const val OFF_SCREEN_MS = 0L

    fun nextDelayMs(visible: Boolean): Long = if (visible) VISIBLE_MS else OFF_SCREEN_MS
}
