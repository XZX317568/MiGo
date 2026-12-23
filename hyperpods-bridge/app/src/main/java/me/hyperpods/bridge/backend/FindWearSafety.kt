package me.hyperpods.bridge.backend

/** Only a recent physical report from this control session can block a particular ear. */
object FindWearSafety {
    const val FRESH_MS = 10_000L

    // A peer CALL is independent of Android's local AudioManager mode. Media is not a call.
    fun callActive(snapshot: ControlUiSnapshot?): Boolean = snapshot != null &&
        (snapshot.textValues["peer_occupancy"] == "remote_call" ||
            snapshot.booleanValues["peer_local_call"] == true || snapshot.booleanValues["source_call"] == true)

    fun mayUnmute(snapshot: ControlUiSnapshot?, address: String, sessionId: Long?, left: Boolean,
        nowElapsedMs: Long): Boolean {
        if (sessionId != null && (snapshot == null || !snapshot.connected ||
                snapshot.sessionId != sessionId || !snapshot.deviceAddress.equals(address, true))) return false
        return !callActive(snapshot) && !isWorn(snapshot, address, sessionId, left, nowElapsedMs)
    }

    fun isWorn(snapshot: ControlUiSnapshot?, address: String, sessionId: Long?,
               left: Boolean, nowElapsedMs: Long): Boolean {
        if (snapshot == null || !snapshot.connected || address.isBlank() ||
            !snapshot.deviceAddress.equals(address, ignoreCase = true) ||
            (sessionId != null && snapshot.sessionId != sessionId)) return false
        val observed = snapshot.textValues["wear_observed_at"]?.toLongOrNull() ?: return false
        if (observed <= 0L || nowElapsedMs < observed || nowElapsedMs - observed > FRESH_MS) return false
        return snapshot.booleanValues[if (left) "wear_left" else "wear_right"] == true
    }
}
