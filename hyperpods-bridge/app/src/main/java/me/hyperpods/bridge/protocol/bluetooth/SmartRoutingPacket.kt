package me.hyperpods.bridge.protocol.bluetooth

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

internal data class SmartRoutingPacket(val sender: String, val fields: Map<String, Any?>) {
    val yieldRequested get() = fields["audioRoutingSetOwnershipToFalse"] == true
    val nearbyRequested get() = fields["SmartRoutingKeyShowNearbyUI"] == true
    val reverseTapped get() = fields["reason"] == "ReverseBannerTapped"
}

/** Flat OPACK fields used by identity and routing. Values never become command names. */
internal object SmartRoutingPacketParser {
    fun parse(packet: ByteArray, allowReferences: Boolean = false): SmartRoutingPacket? = try {
        require(packet.size >= 16)
        require(packet[0] == 4.toByte() && packet[1] == 0.toByte() &&
            packet[2] == 4.toByte() && packet[3] == 0.toByte() &&
            packet[4] == 0x11.toByte() && packet[5] == 0.toByte())
        val declared = u(packet[12]) or (u(packet[13]) shl 8)
        require(declared == packet.size - 14 && packet[14] == 1.toByte())
        val sender = (11 downTo 6).joinToString(":") {
            String.format(Locale.ROOT, "%02X", u(packet[it]))
        }
        require(sender != "00:00:00:00:00:00" && sender != "FF:FF:FF:FF:FF:FF")
        val reader = Reader(packet, 15, allowReferences)
        val tag = reader.byte()
        require(tag in 0xE0..0xEF)
        val indefinite = tag == 0xEF
        val count = if (indefinite) 64 else tag - 0xE0
        val fields = linkedMapOf<String, Any?>()
        var terminated = !indefinite
        repeat(count) {
            if (!terminated || !indefinite) {
                if (indefinite && reader.peek() == 0x03) {
                    reader.byte()
                    terminated = true
                } else {
                    val key = reader.value() as? String ?: error("non-string key")
                    require(key.length <= 128 && !fields.containsKey(key))
                    fields[key] = reader.value()
                }
            }
        }
        if (indefinite && !terminated && reader.peek() == 0x03) {
            reader.byte(); terminated = true
        }
        require(terminated && reader.atEnd())
        SmartRoutingPacket(sender, fields)
    } catch (_: IllegalArgumentException) { null }
      catch (_: IllegalStateException) { null }
      catch (_: CharacterCodingException) { null }

    private fun u(value: Byte) = value.toInt() and 0xFF

    private class Reader(private val data: ByteArray, private var offset: Int,
        private val allowReferences: Boolean) {
        private val objects = mutableListOf<Any?>()
        fun atEnd() = offset == data.size
        fun peek(): Int { require(offset < data.size); return u(data[offset]) }
        fun byte(): Int = peek().also { offset++ }
        private fun number(length: Int): Long {
            require(length <= data.size - offset)
            var value = 0L
            repeat(length) { index -> value = value or (byte().toLong() shl (index * 8)) }
            return value
        }
        private fun text(length: Int): String {
            require(length >= 0 && length <= data.size - offset)
            val result = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data, offset, length)).toString()
            offset += length
            return result
        }
        private fun reference(index: Long): Any? {
            require(allowReferences && index >= 0 && index < objects.size)
            return objects[index.toInt()]
        }
        fun value(): Any? {
            val start = offset
            val tag = byte()
            val value: Any? = when (tag) {
                0x01 -> true
                0x02 -> false
                0x04 -> null
                in 0x08..0x2F -> (tag - 8).toLong()
                in 0x30..0x33 -> number(1 shl (tag - 0x30))
                0x35 -> Float.fromBits(number(4).toInt())
                0x36 -> Double.fromBits(number(8))
                in 0x40..0x60 -> text(tag - 0x40)
                0x61 -> text(byte())
                0x62 -> text(byte() or (byte() shl 8))
                in 0xA0..0xC0 -> reference((tag - 0xA0).toLong())
                else -> error("unsupported OPACK value")
            }
            // Existing routing score frames use short references to earlier values (0xA2/0xA5).
            // A reference itself does not add another object-table entry.
            if (allowReferences && tag !in 0xA0..0xC0 && offset - start > 1 && value !in objects)
                objects += value
            return value
        }
    }
}
