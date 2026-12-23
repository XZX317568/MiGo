package me.hyperpods.bridge.protocol

/** A headset observation, separate from the locally submitted strength. */
data class AdaptiveStrengthReadback(
    val sessionId: Long = 0,
    val sequence: Long = 0,
    val observedAtMs: Long = 0,
    val rawValue: Int = -1,
    val strength: Int = -1
)

internal class AdaptiveStrengthReadbackTracker {
    private var latest = AdaptiveStrengthReadback()

    @Synchronized fun record(sessionId: Long, rawValue: Int, now: Long): AdaptiveStrengthReadback {
        require(rawValue in 0..100)
        // 与写入同一口径：raw 与界面值同向（见 AdaptiveStrengthWriter 的注释）。
        latest = AdaptiveStrengthReadback(sessionId, latest.sequence + 1, now, rawValue, rawValue)
        return latest
    }

    @Synchronized fun snapshot(sessionId: Long): AdaptiveStrengthReadback =
        if (latest.sessionId == sessionId) latest
        else AdaptiveStrengthReadback(sessionId = sessionId, sequence = latest.sequence)
}
