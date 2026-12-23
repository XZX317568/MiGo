package me.hyperpods.bridge.backend

import me.hyperpods.bridge.protocol.data.BatteryComponent
import java.util.Locale

/** A received CASE slot, never a display fallback or a restored battery cache. */
data class CaseBatteryObservation(
    val deviceAddress: String,
    val sessionId: Long,
    val sequence: Long,
    val receivedAtElapsedMs: Long,
    val level: Int,
    val status: Int
) {
    companion object {
        /** Read the wire CASE directly, retaining raw status even when its percentage is unknown. */
        fun fromPacket(
            deviceAddress: String,
            sessionId: Long,
            sequence: Long,
            receivedAtElapsedMs: Long,
            packet: ByteArray
        ): CaseBatteryObservation? {
            val address = deviceAddress.trim().uppercase(Locale.ROOT)
            if (address.isEmpty()) return null
            val offsets = me.hyperpods.bridge.protocol.data.BatteryPacketLayout.offsets(packet) ?: return null
            val slot = offsets.singleOrNull {
                (packet[it].toInt() and 0xff) == BatteryComponent.CASE
            } ?: return null
            return CaseBatteryObservation(address, sessionId, sequence, receivedAtElapsedMs,
                packet[slot + 2].toInt() and 0xff, packet[slot + 3].toInt() and 0xff)
        }
    }
}

/** Capture on the protocol callback thread, before the short-lived probe can close. */
internal data class CaseBatteryState(
    val observation: CaseBatteryObservation?,
    val deviceAddress: String,
    val systemLinkUp: Boolean
) {
    companion object {
        fun capture(backend: AirPodsBackend) = CaseBatteryState(
            backend.caseBatteryObservation(), backend.connectedDeviceAddress(), backend.systemLinkUp())
    }
}
