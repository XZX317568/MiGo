package me.hyperpods.bridge.service

internal object HostEvidencePolicy {
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    fun accepts(observed: Long, now: Long, changed: Long, paused: Boolean): Boolean =
        !paused && observed > 0 && observed >= changed && observed <= now && now - observed <= 60_000
    fun state(at: Long, now: Long, wired: Boolean, versionsMatch: Boolean, paused: Boolean): Int = when {
        paused -> 2
        !versionsMatch || at <= 0 || now < at || now - at > MAX_AGE_MS -> 0
        wired -> 1
        else -> 2
    }
}
