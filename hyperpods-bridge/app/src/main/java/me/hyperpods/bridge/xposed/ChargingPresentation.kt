package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.ChargingSignalFreshness

/** A poll observes a reading; only a stamped service publication is a keepalive. */
internal class ChargingPresentation {
    private var owner: DeviceSupportRegistry.Lease? = null
    private var sequence = -1L
    private var readingAt = 0L
    private var publicationAt = 0L
    private var withdrawnAt = -1L
    var at: Long = 0L
        private set
    var left = false
        private set
    var right = false
        private set
    var case = false
        private set

    fun accept(support: DeviceSupportRegistry.Lease, sequence: Long, readingAt: Long,
        fresh: Boolean, left: Boolean, right: Boolean, case: Boolean, now: Long,
        publishedAt: Long? = null): Boolean {
        if (sequence < 0L || readingAt <= 0L || readingAt > now) return false
        if (publishedAt != null && (!ChargingSignalFreshness.isFresh(publishedAt, now) ||
                publishedAt < readingAt)) return false
        if (owner != support) { reset(); owner = support }
        if (sequence < this.sequence || readingAt < this.readingAt) return false
        val newReading = sequence > this.sequence || readingAt > this.readingAt
        if (publishedAt == null) {
            // Re-reading a cached snapshot is not a new observation, even after withdrawal.
            // A higher sequence can prove a real observation in the same clock millisecond.
            if (!newReading || readingAt < withdrawnAt ||
                readingAt == withdrawnAt && sequence <= this.sequence) return false
        } else if (publishedAt < publicationAt || publishedAt == publicationAt && !newReading ||
            publishedAt < withdrawnAt || publishedAt == withdrawnAt && !newReading) return false
        this.sequence = sequence
        this.readingAt = readingAt
        if (publishedAt != null) publicationAt = publishedAt
        val valid = fresh && BatteryFreshness.isFresh(readingAt, now)
        at = if (valid) publishedAt ?: readingAt else 0L
        this.left = valid && left
        this.right = valid && right
        this.case = valid && case
        return true
    }

    /** Both clocks apply: a keepalive never extends the lifetime of the original battery report. */
    fun remainingMs(now: Long): Long {
        if (!ChargingSignalFreshness.isFresh(at, now) || readingAt > now ||
            !BatteryFreshness.isFresh(readingAt, now)) return 0L
        return minOf(ChargingSignalFreshness.MAX_AGE_MS - (now - at),
            BatteryFreshness.STALE_AFTER_MS - (now - readingAt)) + 1L
    }

    fun withdraw(now: Long) {
        withdrawnAt = maxOf(withdrawnAt, now)
        at = 0L
        left = false; right = false; case = false
    }

    fun reset() {
        owner = null; sequence = -1L; readingAt = 0L; publicationAt = 0L; withdrawnAt = -1L
        at = 0L; left = false; right = false; case = false
    }
}
