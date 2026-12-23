package me.hyperpods.bridge.protocol.bluetooth

import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

/** Actual AACP receiver: user metadata is not a routing command. */
class SmartRoutingActionBoundaryTest {
    private val sender = "12:34:56:78:9A:BC"

    @Test fun aValidPeerNameCannotBecomeAHandoffOrNearbyAction() {
        val (manager, actions) = receiver()
        val name = "iPad SetOwnershipToFalse ShowNearbyUI ReverseBannerTapped"
        manager.receivePacket(response("btAddress" to text(sender), "btName" to text(name)))
        assertEquals(name, manager.connectedDevices.single().reliableDisplayName)
        assertTrue("a display name became actions: $actions", actions.isEmpty())
    }

    @Test fun aPlaybackAppOrReasonValueCannotBecomeACommand() {
        val (manager, actions) = receiver()
        manager.receivePacket(response("playingApp" to text("SetOwnershipToFalse ShowNearbyUI"),
            "reason" to text("ReverseBannerTapped")))
        assertTrue("metadata became actions: $actions", actions.isEmpty())
    }

    @Test fun controlKeysRequireAnExplicitTrueValue() {
        for (value in listOf(byteArrayOf(2), text("true"), byteArrayOf(4))) {
            val (manager, actions) = receiver()
            manager.receivePacket(response("audioRoutingSetOwnershipToFalse" to value,
                "SmartRoutingKeyShowNearbyUI" to value))
            assertTrue("non-true command value became actions: $actions", actions.isEmpty())
        }
    }

    @Test fun onlyTheExactControlKeysAndReasonAreRecognized() {
        val (manager, actions) = receiver()
        manager.receivePacket(response("mySetOwnershipToFalse" to byteArrayOf(1),
            "ShowNearbyUI" to byteArrayOf(1)))
        assertTrue(actions.isEmpty())
        manager.receivePacket(response("audioRoutingSetOwnershipToFalse" to byteArrayOf(1),
            "btName" to text("ReverseBannerTapped")))
        assertEquals(listOf("yield:$sender:false"), actions)
    }

    @Test fun validReverseAndHijackFramesKeepTheirExistingActions() {
        val (manager, actions) = receiver()
        for (outgoing in listOf(manager.createHijackReversedPacket(sender), manager.createHijackRequestPacket(sender))) {
            val received = byteArrayOf(4, 0, 4, 0) + outgoing
            received[4] = AACPManager.Companion.Opcodes.SMART_ROUTING_RESP
            manager.receivePacket(received)
        }
        assertEquals(listOf("yield:$sender:true", "yield:$sender:false"), actions)
    }

    @Test fun showNearbyBuilderWritesACompleteScoreBeforeItsReferences() {
        val (manager, actions) = receiver()
        val received = byteArrayOf(4, 0, 4, 0) + manager.createSmartRoutingShowUIPacket(sender)
        received[4] = AACPManager.Companion.Opcodes.SMART_ROUTING_RESP
        val expected = response("SmartRoutingKeyShowNearbyUI" to byteArrayOf(1),
            "localscore" to byteArrayOf(0x31, 0x2D, 1),
            "reason" to text("hijackv2"), "audioRoutingScore" to byteArrayOf(0xA2.toByte()),
            "audioRoutingSetOwnershipToFalse" to byteArrayOf(1),
            "remotescore" to byteArrayOf(0xA2.toByte()))
        assertArrayEquals("score 301 must be encoded before both object references", expected, received)
        manager.receivePacket(received)
        assertEquals(listOf("yield:$sender:false", "nearby:$sender"), actions)
    }

    @Test fun peerNamesAreDiscardedWhenTheListedDeviceOrSessionChanges() {
        val (manager, _) = receiver()
        manager.receivePacket(response("btAddress" to text(sender), "btName" to text("iPad")))
        assertEquals("iPad", manager.connectedDevices.single().reliableDisplayName)
        manager.receivePacket(connected("22:34:56:78:9A:BC"))
        manager.receivePacket(response("btAddress" to text(sender), "btName" to text("old iPad")))
        assertEquals("22:34:56:78:9A:BC", manager.connectedDevices.single().mac)
        assertNull(manager.connectedDevices.single().reliableDisplayName)
        manager.disconnected()
        assertTrue(manager.connectedDevices.isEmpty())
        manager.receivePacket(connected(sender))
        assertNull(manager.connectedDevices.single().reliableDisplayName)
        manager.receivePacket(response("btAddress" to text(sender), "btName" to text("renamed iPad")))
        assertEquals("renamed iPad", manager.connectedDevices.single().reliableDisplayName)
    }

    @Test fun capturedIPadIdentityAndReverseHandoffFramesKeepTheirMeanings() {
        // 2026-11-06 peerreturnfix1 capture; only the peer address is anonymized.
        val (manager, actions) = receiver()
        manager.receivePacket(hex(
            "04 00 04 00 11 00 BC 9A 78 56 34 12 70 00 01 E5 4A 70 6C 61 79 69 6E 67 " +
            "41 70 70 47 55 6E 6B 6E 6F 77 6E 52 68 6F 73 74 53 74 72 65 61 6D 69 6E 67 " +
            "53 74 61 74 65 43 59 45 53 49 62 74 41 64 64 72 65 73 73 51 31 32 3A 33 34 3A " +
            "35 36 3A 37 38 3A 39 41 3A 42 43 46 62 74 4E 61 6D 65 44 69 50 61 64 58 6F 74 " +
            "68 65 72 44 65 76 69 63 65 41 75 64 69 6F 43 61 74 65 67 6F 72 79 31 21 03"))
        assertEquals("iPad", manager.connectedDevices.single().reliableDisplayName)
        assertTrue(actions.isEmpty())
        manager.receivePacket(hex(
            "04 00 04 00 11 00 BC 9A 78 56 34 12 59 00 01 E3 5F 61 75 64 69 6F 52 6F " +
            "75 74 69 6E 67 53 65 74 4F 77 6E 65 72 73 68 69 70 54 6F 46 61 6C 73 65 01 59 " +
            "61 75 64 69 6F 52 6F 75 74 69 6E 67 53 68 6F 77 52 65 76 65 72 73 65 55 49 01 " +
            "46 72 65 61 73 6F 6E 53 52 65 76 65 72 73 65 42 61 6E 6E 65 72 54 61 70 70 65 64"))
        assertEquals(listOf("yield:$sender:true"), actions)
    }

    @Test fun malformedFrameCannotBecomeAnActionFromItsRemainingText() {
        val valid = response("audioRoutingSetOwnershipToFalse" to byteArrayOf(1),
            "SmartRoutingKeyShowNearbyUI" to byteArrayOf(1))
        for (packet in listOf(valid.copyOf(valid.size - 1), valid + byteArrayOf(0),
            valid.copyOf().also { it[12] = 0 }, response("audioRoutingSetOwnershipToFalse" to byteArrayOf(1),
                "audioRoutingSetOwnershipToFalse" to byteArrayOf(2)))) {
            val (manager, actions) = receiver()
            manager.receivePacket(packet)
            assertTrue("malformed packet became actions: $actions", actions.isEmpty())
        }
    }

    @Test fun explicitNearbyAndYieldActionsCanCoexist() {
        val (manager, actions) = receiver()
        manager.receivePacket(response("audioRoutingSetOwnershipToFalse" to byteArrayOf(1),
            "SmartRoutingKeyShowNearbyUI" to byteArrayOf(1), "reason" to text("Hijackv2")))
        assertEquals(listOf("yield:$sender:false", "nearby:$sender"), actions)
    }

    private fun receiver(): Pair<AACPManager, MutableList<String>> {
        val manager = AACPManager()
        val actions = mutableListOf<String>()
        manager.setPacketCallback(Proxy.newProxyInstance(AACPManager.PacketCallback::class.java.classLoader,
            arrayOf(AACPManager.PacketCallback::class.java)) { _, method, args ->
            when (method.name) {
                "onOwnershipToFalseRequest" -> actions += "yield:${args!![0]}:${args[1]}"
                "onShowNearbyUI" -> actions += "nearby:${args!![0]}"
            }
            null
        } as AACPManager.PacketCallback)
        manager.receivePacket(connected(sender))
        return manager to actions
    }

    private fun connected(address: String) = byteArrayOf(4, 0, 4, 0, 0x2e, 0, 0, 0, 1) +
        address.split(":").map { it.toInt(16).toByte() }.toByteArray() + byteArrayOf(0, 1)

    private fun hex(value: String) = value.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun text(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return (if (bytes.size <= 32) byteArrayOf((0x40 + bytes.size).toByte())
            else byteArrayOf(0x61, bytes.size.toByte())) + bytes
    }
    private fun response(vararg pairs: Pair<String, ByteArray>): ByteArray {
        val body = byteArrayOf(1, (0xE0 + pairs.size).toByte()) +
            pairs.fold(byteArrayOf()) { out, (key, value) -> out + text(key) + value }
        return byteArrayOf(4, 0, 4, 0, 0x11, 0, 0xBC.toByte(), 0x9A.toByte(),
            0x78, 0x56, 0x34, 0x12, body.size.toByte(), (body.size ushr 8).toByte()) + body
    }
}
