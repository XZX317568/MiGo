package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.*
import org.junit.Test

/** Inspect the actual builder used by both route claims and live streaming callbacks. */
class MediaInformationPacketTest {
    private val self = "12:34:56:78:9A:BC"
    private val peer = "22:34:56:78:9A:BC"

    @Test fun playingStateUsesTheCompleteYesValueAndARealSourcePlaceholder() {
        assertInformation(AACPManager().createMediaInformationPacket(self, peer, true), "YES", 301L)
    }

    @Test fun stoppedStateUsesTheCompleteNoValueWithoutTrailingPadding() {
        assertInformation(AACPManager().createMediaInformationPacket(self, peer, false), "NO", 301L)
    }

    @Test fun builderDefaultKeepsTheExistingPlayingMeaning() {
        assertInformation(AACPManager().createMediaInformationPacket(self, peer), "YES", 301L)
    }

    @Test fun newDeviceInformationKeepsItsExistingInactiveMeaning() {
        assertInformation(AACPManager().createMediaInformationNewDevicePacket(self, peer), "NO", 100L)
    }

    private fun assertInformation(outgoing: ByteArray, streaming: String, category: Long) {
        assertEquals(AACPManager.Companion.Opcodes.SMART_ROUTING, outgoing[0])
        assertEquals(outgoing.size - 10,
            (outgoing[8].toInt() and 255) or ((outgoing[9].toInt() and 255) shl 8))
        val incoming = byteArrayOf(4, 0, 4, 0) + outgoing
        incoming[4] = AACPManager.Companion.Opcodes.SMART_ROUTING_RESP
        val decoded = SmartRoutingPacketParser.parse(incoming)
        assertNotNull("the complete media information frame must decode without padding", decoded)
        requireNotNull(decoded)
        assertEquals(peer, decoded.sender)
        assertEquals(setOf("playingApp", "hostStreamingState", "btAddress", "btName",
            "otherDeviceAudioCategory"), decoded.fields.keys)
        assertEquals(streaming, decoded.fields["hostStreamingState"])
        assertEquals("NA", decoded.fields["playingApp"])
        assertEquals(self, decoded.fields["btAddress"])
        assertEquals("Android", decoded.fields["btName"])
        assertEquals(category, decoded.fields["otherDeviceAudioCategory"])
        assertFalse(decoded.yieldRequested)
        assertFalse(decoded.nearbyRequested)
    }
}
