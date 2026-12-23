package me.hyperpods.bridge.protocol

import org.junit.Assert.assertSame
import org.junit.Test

class HeadTrackingDispatcherTest {
    @Test fun theAdmittedSensorPacketReachesTheSessionOwnerUnmodified() {
        var received: ByteArray? = null
        val router = SessionPacketDispatcher(
            battery = {}, ear = {}, conversation = {}, control = {}, information = {}, proximity = {},
            stem = {}, audioSource = {}, ownership = {}, connectedDevices = {}, yieldRequest = { _, _ -> },
            nearby = {}, equalizer = {}, headTracking = { received = it })
        val packet = byteArrayOf(4, 0, 4, 0, 0x17)
        router.onHeadTrackingReceived(packet)
        assertSame(packet, received)
    }
}
