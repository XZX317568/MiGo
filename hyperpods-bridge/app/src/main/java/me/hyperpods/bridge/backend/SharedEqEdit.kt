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
    enum class Source { REPORTED, PREVIOUS, DRAFT }
    fun edit(target: SharedEqValue) = SharedEqEdit(address, sessionId, value, target)

    companion object {
        fun from(snapshot: ControlUiSnapshot?): SharedEqSnapshot? {
            snapshot ?: return null
            if (!snapshot.connected || snapshot.sessionId <= 0 || snapshot.deviceAddress.isBlank()) return null
            val ids = listOf("eq_enabled", "eq_low", "eq_mid", "eq_high")
            if (ids.any { !snapshot.textValues.containsKey("setting_${it}_state") }) return null
            fun resolvedBool(id: String): Boolean? {
                val s = SharedSettingUi.from(snapshot, id)
                return when (s.phase) {
                    SharedSettingUi.Phase.CONFIRMED, SharedSettingUi.Phase.FAILED -> s.confirmedBoolean()
                    SharedSettingUi.Phase.REQUESTED, SharedSettingUi.Phase.RECALLED,
                    SharedSettingUi.Phase.LOCAL -> s.booleanValue()
                    SharedSettingUi.Phase.UNKNOWN -> null
                }
            }
            fun resolvedInt(id: String): Int? {
                val s = SharedSettingUi.from(snapshot, id)
                return when (s.phase) {
                    SharedSettingUi.Phase.CONFIRMED, SharedSettingUi.Phase.FAILED -> s.confirmedInt()
                    SharedSettingUi.Phase.REQUESTED, SharedSettingUi.Phase.RECALLED,
                    SharedSettingUi.Phase.LOCAL -> s.intValue()
                    SharedSettingUi.Phase.UNKNOWN -> null
                }
            }
            val enabled = resolvedBool("eq_enabled")
            val low = resolvedInt("eq_low")
            val mid = resolvedInt("eq_mid")
            val high = resolvedInt("eq_high")
            val value = if (enabled != null && low != null && mid != null && high != null) {
                SharedEqValue(enabled, low, mid, high)
            } else if (ids.all { id ->
                    val phase = snapshot.textValues["setting_${id}_state"]
                    (phase == "unknown" || phase == "failed") && "setting_${id}_confirmed" !in snapshot.textValues
                }) {
                return SharedEqSnapshot(snapshot.deviceAddress, snapshot.sessionId, SharedEqValue.RECOMMENDED, Source.DRAFT)
            } else {
                return null
            }
            if (!value.valid) return null
            val reported = ids.all { SharedSettingUi.from(snapshot, it).phase == SharedSettingUi.Phase.CONFIRMED }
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
