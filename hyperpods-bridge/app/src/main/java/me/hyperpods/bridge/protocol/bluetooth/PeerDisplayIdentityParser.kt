package me.hyperpods.bridge.protocol.bluetooth

internal data class PeerDisplayIdentity(val address: String, val name: String)

/** A strict, flat OPACK identity subset. No searching inside arbitrary field values. */
internal object PeerDisplayIdentityParser {
    private val mac = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

    fun parse(packet: ByteArray): PeerDisplayIdentity? {
        return try {
            val message = SmartRoutingPacketParser.parse(packet) ?: return null
            val address = message.fields["btAddress"] as? String ?: error("no address")
            require(mac.matches(address) && message.sender.equals(address, ignoreCase = true))
            val rawName = message.fields["btName"] as? String ?: error("no name")
            val name = rawName.trim()
            require(name.isNotEmpty() && name.codePointCount(0, name.length) <= 80)
            require(rawName.none { Character.isISOControl(it) || it in '\u202A'..'\u202E' ||
                it in '\u2066'..'\u2069' || it == '\uFFFD' })
            PeerDisplayIdentity(message.sender, name)
        } catch (_: IllegalArgumentException) { null }
          catch (_: IllegalStateException) { null }
    }
}
