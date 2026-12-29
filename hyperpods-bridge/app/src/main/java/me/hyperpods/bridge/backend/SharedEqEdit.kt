package me.hyperpods.bridge.backend

/** All four fields share one AACP packet. A partial edit must retain a settled readback. */
data class SharedEqValue(val enabled: Boolean, val low: Int, val mid: Int, val high: Int) {
    val valid: Boolean get() = low in 0..100 && mid in 0..100 && high in 0..100

    companion object {
        val RECOMMENDED = SharedEqValue(false, 50, 50, 50)
    }
}

data class SharedEqSnapshot(
    val address: String, val sessionId: Long, val value: SharedEqValue,
    val source: Source = Source.REPORTED,
) {
    enum class Source { REPORTED, PREVIOUS }
    fun edit(target: SharedEqValue) = SharedEqEdit(address, sessionId, value, target)

    companion object {
        fun from(snapshot: ControlUiSnapshot?): SharedEqSnapshot? {
            snapshot ?: return null
            if (!snapshot.connected || snapshot.sessionId <= 0 || snapshot.deviceAddress.isBlank()) return null
            // A failed edit may retain its last actual report. For write-only firmware (e.g. A3049),
            // same-device recalled/saved values keep the curve and mode editable across restarts
            // instead of reverting to "Unread". Unrelated devices or disconnected snapshots stay null.
            fun usable(id: String): SharedSettingUi? {
                val setting = SharedSettingUi.from(snapshot, id)
                if (setting.writeFailed || snapshot.textValues["setting_${id}_write_failed"] == "true") return null
                return when (setting.phase) {
                    SharedSettingUi.Phase.CONFIRMED,
                    SharedSettingUi.Phase.FAILED,
                    SharedSettingUi.Phase.RECALLED,
                    SharedSettingUi.Phase.LOCAL -> setting
                    else -> null
                }
            }
            val enabled = usable("eq_enabled") ?: return null
            val low = usable("eq_low") ?: return null
            val mid = usable("eq_mid") ?: return null
            val high = usable("eq_high") ?: return null
            val value = SharedEqValue(enabled.booleanValue() ?: return null,
                low.intValue() ?: return null, mid.intValue() ?: return null,
                high.intValue() ?: return null)
            if (!value.valid) return null
            val reported = listOf(enabled, low, mid, high).all { it.phase == SharedSettingUi.Phase.CONFIRMED }
            return SharedEqSnapshot(snapshot.deviceAddress, snapshot.sessionId, value,
                if (reported) Source.REPORTED else Source.PREVIOUS)
        }
    }
}

/** Expected values prevent a delayed dialog/gesture from replacing an Apple-side change. */
data class SharedEqEdit(
    val address: String,
    val sessionId: Long,
    val expected: SharedEqValue,
    val target: SharedEqValue,
)
