package me.hyperpods.bridge.protocol

/** Freshness contract for the Settings charging indicator and its screen-on catch-up tick. */
internal object ChargingSignalFreshness {
    /** A delayed foreground dispatch must not hide a charging glyph before the next fallback. */
    const val DELIVERY_GRACE_MS = 5_000L
    const val MAX_AGE_MS = BatteryPushPolicy.STABLE_TICK_MS + DELIVERY_GRACE_MS

    fun isFresh(observedAtMs: Long, nowMs: Long): Boolean =
        observedAtMs > 0L && nowMs >= observedAtMs && nowMs - observedAtMs <= MAX_AGE_MS
}
