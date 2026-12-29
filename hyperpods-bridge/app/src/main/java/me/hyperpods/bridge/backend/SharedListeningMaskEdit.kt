package me.hyperpods.bridge.backend

/** One mask is written for all modes; retain the snapshot from which the edit was made. */
data class SharedListeningMaskEdit(
    val address: String,
    val sessionId: Long,
    val expected: Int,
    val target: Int,
)

data class SharedListeningMaskSnapshot(val address: String, val sessionId: Long, val mask: Int) {
    fun edit(target: Int) = SharedListeningMaskEdit(address, sessionId, mask, target)

    companion object {
        fun from(snapshot: ControlUiSnapshot?): SharedListeningMaskSnapshot? {
            snapshot ?: return null
            if (!snapshot.connected || snapshot.sessionId <= 0 || snapshot.deviceAddress.isBlank()) return null
            val setting = SharedSettingUi.from(snapshot, "long_press_modes")
            if (setting.writeFailed) return null
            // Prefer current-session readback, then same-device sent/recalled/saved history so
            // write-only firmware (e.g. A3049 0x1A) keeps checkmarks visible across edits and restarts.
            val mask = when {
                setting.settled -> setting.confirmedInt()
                setting.phase == SharedSettingUi.Phase.RECALLED -> setting.confirmedInt()
                setting.phase == SharedSettingUi.Phase.LOCAL -> setting.intValue()
                else -> null
            }?.takeIf { it in 1..15 } ?: return null
            return SharedListeningMaskSnapshot(snapshot.deviceAddress, snapshot.sessionId, mask)
        }
    }
}
