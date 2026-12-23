package me.hyperpods.bridge.protocol.data

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import kotlin.random.Random

class PacketBytesTest {
    @Test fun diagnosticTextMatchesEveryByteIncludingSignedValues() {
        assertEquals("", byteArrayOf().toDiagnosticHex())
        for (value in 0..255) {
            val bytes = byteArrayOf(value.toByte())
            assertEquals(String.format(Locale.ROOT, "%02X", bytes[0]), bytes.toDiagnosticHex())
        }
        val bytes = ByteArray(256) { it.toByte() }
        assertEquals(bytes.joinToString(" ") { "%02X".format(it) }, bytes.toDiagnosticHex())
    }

    @Test fun notificationClassificationPreservesSizePrefixAndUnrestrictedPayload() {
        val cases = listOf(
            Triple(byteArrayOf(4, 0, 4, 0, 6), 8, AirPodsNotifications.EarDetection()::isEarDetectionData),
            Triple(byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d), 11, AirPodsNotifications.ANC()::isANCData),
            Triple(byteArrayOf(4, 0, 4, 0, 0x4b, 0, 2, 0), 10,
                AirPodsNotifications.ConversationalAwarenessNotification()::isConversationalAwarenessData)
        )
        for ((prefix, size, accepts) in cases) {
            val packet = prefix.copyOf(size)
            assertTrue(accepts(packet))
            for (length in 0..size + 2) if (length != size) assertFalse(accepts(packet.copyOf(length)))
            for (index in packet.indices) for (value in 0..255) {
                val changed = packet.copyOf().also { it[index] = value.toByte() }
                assertEquals("size=$size index=$index value=$value",
                    index >= prefix.size || value.toByte() == prefix[index], accepts(changed))
            }
        }
    }

    @Test fun directPrefixComparisonMatchesOldHeaderCheckForArbitraryInput() {
        val random = Random(404)
        val prefix = byteArrayOf(4, 0, 4, 0)
        val prefixHex = "04000400"
        repeat(1000) {
            val bytes = random.nextBytes(random.nextInt(0, 150))
            if (it % 2 == 0 && bytes.size >= prefix.size) prefix.copyInto(bytes)
            assertEquals(bytes.joinToString("") { "%02x".format(it) }.startsWith(prefixHex),
                bytes.hasPrefix(prefix))
        }
        assertTrue(byteArrayOf().hasPrefix(byteArrayOf()))
    }
}
