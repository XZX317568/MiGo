package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.data.CustomEq
import org.junit.Assert.*
import org.junit.Test

class SessionPacketDispatcherTest {
    private class Fixture {
        val events = mutableListOf<Pair<String, Any>>()
        var fail = ""
        fun record(name: String, value: Any) {
            events += name to value
            if (fail == name) throw IllegalStateException(name)
        }
        val router = SessionPacketDispatcher(
            { record("battery", it) }, { record("ear", it) }, { record("conversation", it) },
            { record("control", it) }, { record("information", it) }, { record("proximity", it) },
            { record("stem", it) }, { record("audio", it) }, { record("owns", it) },
            { record("devices", it) }, { sender, reverse -> record("yield", sender to reverse) },
            { record("nearby", it) }, { record("eq", it) })
    }

    @Test fun routesEveryDecodedEventOnceWithTheOriginalPayload() {
        val f = Fixture(); val r = f.router; val bytes = byteArrayOf(1, 2, 3)
        r.onBatteryInfoReceived(bytes); r.onEarDetectionReceived(bytes)
        r.onConversationAwarenessReceived(bytes); r.onControlCommandReceived(bytes)
        val info = AACPManager.Companion.AirPodsInformation("name", "A3049", "Apple", "serial",
            "v1", "v2", "rev", "updater", "left", "right", "v3")
        r.onDeviceInformationReceived(info); r.onProximityKeysReceived(bytes)
        r.onStemPressReceived(bytes); r.onAudioSourceReceived(bytes); r.onOwnershipChangeReceived(false)
        val devices = listOf(AACPManager.Companion.ConnectedDevice("AA:BB:CC:DD:EE:FF", 1, 2, "phone"))
        r.onConnectedDevicesReceived(devices); r.onOwnershipToFalseRequest("peer", true)
        r.onShowNearbyUI("nearby")
        val eq = CustomEq(2, 10, 20, 30); r.onCustomEqReceived(eq)
        assertEquals(listOf("battery", "ear", "conversation", "control", "information", "proximity",
            "stem", "audio", "owns", "devices", "yield", "nearby", "eq"), f.events.map { it.first })
        for (i in listOf(0, 1, 2, 3, 5, 6, 7)) assertSame(bytes, f.events[i].second)
        assertSame(info, f.events[4].second); assertEquals(false, f.events[8].second)
        assertSame(devices, f.events[9].second); assertEquals("peer" to true, f.events[10].second)
        assertEquals("nearby", f.events[11].second); assertSame(eq, f.events[12].second)
        r.onHeadTrackingReceived(bytes); r.onUnknownPacketReceived(bytes)
        r.onHeadphoneAccommodationReceived(floatArrayOf(1f)); r.onCapabilitiesReceived(emptyList())
        assertEquals(13, f.events.size)
    }

    @Test fun callbackErrorBoundariesStillIsolateOnlyThePreviouslyGuardedReports() {
        val bytes = byteArrayOf(1)
        for (name in listOf("ear", "conversation", "stem", "eq")) {
            val f = Fixture(); f.fail = name
            when (name) {
                "ear" -> f.router.onEarDetectionReceived(bytes)
                "conversation" -> f.router.onConversationAwarenessReceived(bytes)
                "stem" -> f.router.onStemPressReceived(bytes)
                "eq" -> f.router.onCustomEqReceived(CustomEq(1, 50, 50, 50))
            }
            f.router.onOwnershipChangeReceived(true)
            assertEquals(listOf(name, "owns"), f.events.map { it.first })
        }
        val f = Fixture(); f.fail = "control"
        try { f.router.onControlCommandReceived(bytes); fail("control owner retains its error boundary") }
        catch (expected: IllegalStateException) { assertEquals("control", expected.message) }
    }
}
