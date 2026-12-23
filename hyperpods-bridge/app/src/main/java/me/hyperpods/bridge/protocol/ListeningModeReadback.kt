package me.hyperpods.bridge.protocol

/** A physical 0x0D observation, independent of pending choices and saved preferences. */
data class ListeningModeReadback(
    val sessionId: Long = 0,
    val sequence: Long = 0,
    val observedAtMs: Long = 0,
    val rawValue: Int = -1,
    val mode: Int = -1
) {
    fun isNewerThan(previous: ListeningModeReadback): Boolean =
        sessionId == previous.sessionId && sequence > previous.sequence
}

internal class ListeningModeReadbackTracker {
    private var latest = ListeningModeReadback()

    @Synchronized fun record(sessionId: Long, rawValue: Int, now: Long): ListeningModeReadback {
        require(rawValue in 1..4)
        latest = ListeningModeReadback(sessionId, latest.sequence + 1, now, rawValue, rawValue - 1)
        return latest
    }

    @Synchronized fun snapshot(sessionId: Long): ListeningModeReadback =
        if (latest.sessionId == sessionId) latest
        else ListeningModeReadback(sessionId = sessionId, sequence = latest.sequence)
}
