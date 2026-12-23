package me.hyperpods.bridge.backend

/** Shared presentation selection; a passive observation never grants control authority. */
data class BatteryDisplaySnapshot(
    val left: Slot = Slot(), val right: Slot = Slot(), val case: Slot = Slot(),
    val approximate: Boolean = false, val observedAtElapsedMs: Long = 0L,
    val caseObservedAtElapsedMs: Long = 0L, val caseHistorical: Boolean = false
) {
    data class Slot(val level: Int = -1, val charging: Boolean = false)
    companion object {
        fun from(snapshot: ControlUiSnapshot?): BatteryDisplaySnapshot {
            if (snapshot == null) return BatteryDisplaySnapshot()
            val aacp = snapshot.connected && snapshot.booleanValues["notification_battery_fresh"] == true
            val ble = !aacp && snapshot.booleanValues["passive_battery_available"] == true &&
                CaseBatteryProvenance.passiveTargetMatches(snapshot)
            if (!aacp && !ble) return BatteryDisplaySnapshot()
            val prefix = if (ble) "passive_battery_" else "battery_"
            fun slot(side: String): Slot {
                val level = snapshot.intValues[prefix + side]?.takeIf { it in 0..100 } ?: -1
                return Slot(level, level >= 0 && snapshot.booleanValues[prefix + side + "_charging"] == true)
            }
            val case = slot("case")
            return BatteryDisplaySnapshot(slot("left"), slot("right"), case, ble,
                snapshot.textValues[if (ble) "passive_battery_observed_at" else "battery_reading_at"]
                    ?.toLongOrNull() ?: 0L,
                caseObservedAtElapsedMs = if (case.level >= 0) CaseBatteryProvenance.observedAt(snapshot, aacp) else 0L,
                caseHistorical = ble && case.level >= 0)
        }
    }
}
