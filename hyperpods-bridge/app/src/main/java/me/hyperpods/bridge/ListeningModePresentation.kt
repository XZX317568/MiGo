package me.hyperpods.bridge

/** Shared UI policy. A provisional selection never becomes a device report. */
internal object ListeningModePresentation {
    const val GRACE_MS = 6000L
    const val UNCONFIRMED_STATUS = "Mode change not confirmed; showing headset state"
    const val SEND_FAILED_STATUS = "Could not send mode change; showing headset state"

    fun requestFailed(status: String?): Boolean =
        status == UNCONFIRMED_STATUS || status == SEND_FAILED_STATUS

    fun display(
        connected: Boolean,
        reported: Int?,
        pending: Int?,
        requestedAt: Long,
        now: Long,
        graceMs: Long = GRACE_MS
    ): Int? {
        if (!connected) return null
        val age = now - requestedAt
        if (pending != null && pending in NoiseMode.OFF..NoiseMode.ADAPTIVE &&
            age >= 0 && age < graceMs) return pending
        return reported?.takeIf { it in NoiseMode.OFF..NoiseMode.ADAPTIVE }
    }
}
