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
            val setting = SharedSettingUi.from(snapshot, "long_press_modes").takeIf { it.settled } ?: return null
            val mask = setting.confirmedInt()?.takeIf { it in 1..15 } ?: return null
            return SharedListeningMaskSnapshot(snapshot.deviceAddress, snapshot.sessionId, mask)
        }
    }
}
