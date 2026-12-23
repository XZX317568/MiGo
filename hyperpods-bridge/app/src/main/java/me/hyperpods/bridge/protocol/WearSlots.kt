package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.data.BatteryComponent
import me.hyperpods.bridge.protocol.data.BatteryPacketLayout
import me.hyperpods.bridge.protocol.data.BatteryStatus

/** A3049 reports primary/secondary in 0x06. Only the component IDs in 0x04 identify sides. */
internal data class WearSlots(val first: Byte, val second: Byte) {
    fun physical(rightFirst: Boolean) = if (rightFirst) WearSlots(second, first) else this

    val singleOut: Boolean get() = (first.toInt() == 0 && second.toInt() == 1) ||
        (first.toInt() == 1 && second.toInt() == 0)

    // Find cannot infer a physical side from a primary/secondary report. Media handoff
    // deliberately keeps its narrower 00/01 transition rule above.
    val ambiguousForFind: Boolean get() = (first.toInt() == 0 && second.toInt() in 1..2) ||
        (second.toInt() == 0 && first.toInt() in 1..2)

    fun reversesSingle(left: EarWearPolicy.Bud, right: EarWearPolicy.Bud): Boolean =
        singleOut && first == right.raw && second == left.raw

    companion object {
        const val HANDOFF_MS = 3_000L

        /** Read before sorting for display. Partial, duplicated or malformed pairs give no evidence. */
        fun rightFirst(packet: ByteArray): Boolean? {
            val offsets = BatteryPacketLayout.offsets(packet) ?: return null
            if (offsets.size !in 2..3) return null
            val buds = offsets.filter { packet[it].toInt() != BatteryComponent.CASE }
            if (buds.size != 2) return null
            val first = packet[buds[0]].toInt()
            val second = packet[buds[1]].toInt()
            if (first == second || buds.any {
                val id = packet[it].toInt()
                val status = packet[it + 3].toInt()
                (id != BatteryComponent.LEFT && id != BatteryComponent.RIGHT) ||
                    packet[it + 1].toInt() != 1 || packet[it + 4].toInt() != 1 ||
                    (status != BatteryStatus.NOT_CHARGING && status != BatteryStatus.CHARGING &&
                        status != BatteryStatus.OPTIMIZED_CHARGING && status != BatteryStatus.DISCONNECTED)
            }) return null
            if (packet[buds[0] + 3].toInt() == BatteryStatus.DISCONNECTED) return null
            return first == BatteryComponent.RIGHT
        }
    }
}
