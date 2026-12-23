package me.hyperpods.bridge.protocol

import android.content.Intent
import me.hyperpods.bridge.protocol.data.AirPodsNotifications
import me.hyperpods.bridge.protocol.data.Battery
import me.hyperpods.bridge.protocol.data.BatteryComponent
import me.hyperpods.bridge.protocol.data.BatteryPacketLayout
import me.hyperpods.bridge.protocol.data.BatteryStatus

/** Display only. The receiver must still authenticate the publisher and match the reservation. */
internal object OpeningEarReport {
    const val ACTION = "me.hyperpods.bridge.action.OPENING_EAR_REPORT"
    const val HOST = "com.xiaomi.bluetooth"
    private val mac = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

    data class Reading(
        val address: String, val publisher: Long, val attempt: Long, val at: Long,
        val left: Int, val right: Int
    )

    private fun Reading.valid() = mac.matches(address) && address != "00:00:00:00:00:00" &&
        publisher > 0 && attempt > 0 && at > 0 && left in 0..100 && right in 0..100

    private fun Battery.connected() = status == BatteryStatus.CHARGING ||
        status == BatteryStatus.NOT_CHARGING || status == BatteryStatus.OPTIMIZED_CHARGING

    fun fromPacket(
        packet: ByteArray, token: DeviceSupportChannel.ConnectionReservationToken, at: Long
    ): Reading? {
        val offsets = BatteryPacketLayout.offsets(packet) ?: return null
        if (offsets.size !in 2..3) return null
        val ids = offsets.map { packet[it].toInt() }.toSet()
        if (ids.size != offsets.size || BatteryComponent.LEFT !in ids || BatteryComponent.RIGHT !in ids ||
            (ids.size == 3 && BatteryComponent.CASE !in ids)) return null

        // Never borrow a missing ear from the session parser or a previous packet.
        val parser = AirPodsNotifications.BatteryNotification()
        if (!parser.setBattery(packet)) return null
        val (left, right) = parser.getBattery()
        if (!left.connected() || !right.connected()) return null
        return Reading(token.address, token.publisher, token.attempt, at, left.level, right.level)
            .takeIf { it.valid() }
    }

    fun intent(reading: Reading): Intent = Intent(ACTION).setPackage(HOST)
        .putExtra("address", reading.address).putExtra("publisher", reading.publisher)
        .putExtra("attempt", reading.attempt).putExtra("at", reading.at)
        .putExtra("left", reading.left).putExtra("right", reading.right)

    fun read(intent: Intent): Reading? = runCatching {
        if (intent.action != ACTION) return null
        Reading(
            intent.getStringExtra("address") ?: return null,
            intent.getLongExtra("publisher", 0L), intent.getLongExtra("attempt", 0L),
            intent.getLongExtra("at", 0L), intent.getIntExtra("left", -1), intent.getIntExtra("right", -1)
        ).takeIf { it.valid() }
    }.getOrNull()
}
