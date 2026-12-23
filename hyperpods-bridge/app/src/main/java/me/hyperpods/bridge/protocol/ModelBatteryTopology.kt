package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.data.Battery
import me.hyperpods.bridge.protocol.data.BatteryComponent
import me.hyperpods.bridge.protocol.data.BatteryStatus

/** Normalize at the reporting boundary, so every consumer sees the same physical components. */
internal object ModelBatteryTopology {
    fun normalize(model: AirPodsModel, report: List<Battery>): List<Battery> {
        val present = if (model.hasCaseBattery) report else report.filterNot { it.component == BatteryComponent.CASE }
        if (!model.singleBattery) return present
        val unit = present.firstOrNull { it.component == BatteryComponent.LEFT &&
            it.status != BatteryStatus.DISCONNECTED && it.level in 0..100 }
            ?: present.firstOrNull { it.component != BatteryComponent.CASE &&
                it.status != BatteryStatus.DISCONNECTED && it.level in 0..100 }
            ?: present.firstOrNull { it.component == BatteryComponent.LEFT }
        return if (unit == null) emptyList() else listOf(unit.copy(component = BatteryComponent.LEFT))
    }
}
