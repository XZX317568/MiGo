package me.hyperpods.bridge.backend

import me.hyperpods.bridge.protocol.data.Battery
import me.hyperpods.bridge.protocol.data.BatteryComponent
import me.hyperpods.bridge.protocol.data.BatteryStatus

/** One normalized received report, shared by the App, legacy AIDL and system battery feeds. */
data class AppBatterySnapshot(
    val sessionId: Long = 0,
    val sequence: Long = 0,
    val left: Slot = Slot(),
    val right: Slot = Slot(),
    val case: Slot = Slot()
) {
    data class Slot(val level: Int = -1, val charging: Boolean = false)

    fun forSession(currentSession: Long): AppBatterySnapshot =
        if (sessionId == currentSession) this else AppBatterySnapshot(currentSession)

    companion object {
        fun fromReport(sessionId: Long, sequence: Long, batteries: List<Battery>): AppBatterySnapshot {
            fun slot(component: Int, fallbackIndex: Int): Slot {
                val battery = batteries.firstOrNull { it.component == component }
                    ?: batteries.getOrNull(fallbackIndex)?.takeIf {
                        batteries.none { b -> b.component in listOf(
                            BatteryComponent.LEFT, BatteryComponent.RIGHT, BatteryComponent.CASE) }
                    }
                    ?: return Slot()
                if (battery.status == BatteryStatus.DISCONNECTED || battery.level !in 0..100) return Slot()
                return Slot(battery.level, battery.status == BatteryStatus.CHARGING ||
                    battery.status == BatteryStatus.OPTIMIZED_CHARGING)
            }
            return AppBatterySnapshot(sessionId, sequence,
                slot(BatteryComponent.LEFT, 0), slot(BatteryComponent.RIGHT, 1), slot(BatteryComponent.CASE, 2))
        }
    }
}
