package me.hyperpods.bridge.protocol.data

/** AACP battery report: six-byte header, count, then count five-byte components. */
object BatteryPacketLayout {
    private val header = byteArrayOf(4, 0, 4, 0, 4, 0)

    fun offsets(packet: ByteArray): List<Int>? {
        if (packet.size < 7 || !packet.copyOfRange(0, 6).contentEquals(header)) return null
        val count = packet[6].toInt() and 0xff
        if (count == 0 || packet.size != 7 + count * 5) return null
        return List(count) { 7 + it * 5 }
    }
}
