package me.hyperpods.bridge.protocol

/** A playback intent may bridge connection establishment, never a later recovery session. */
internal data class AudioTakeoverRequest(
    val userInitiated: Boolean,
    val target: String,
    val session: Long,
    val deadlineMs: Long,
    /** Automatic requests retain the exact playback intent while control connects. */
    val playbackEpoch: Long? = null,
) {
    fun isValid(nowMs: Long, targetNow: String, sessionNow: Long): Boolean =
        nowMs < deadlineMs && target.equals(targetNow, ignoreCase = true) &&
            sessionNow in session..(session + 1)
}
