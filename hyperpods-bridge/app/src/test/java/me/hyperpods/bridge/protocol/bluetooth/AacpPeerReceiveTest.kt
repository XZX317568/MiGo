package me.hyperpods.bridge.protocol.bluetooth

import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class AacpPeerReceiveTest {
    @Test fun badAudioAndTruncatedDeviceReportsDoNotReplayOrEraseLiveEvidence() {
        val manager = AACPManager()
        val callbacks = mutableListOf<String>()
        manager.setPacketCallback(Proxy.newProxyInstance(AACPManager.PacketCallback::class.java.classLoader,
            arrayOf(AACPManager.PacketCallback::class.java)) { _, method, _ ->
            callbacks += method.name; null
        } as AACPManager.PacketCallback)
        val source = byteArrayOf(4, 0, 4, 0, 0x0e, 0, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11, 2)
        manager.receivePacket(source)
        assertEquals("11:22:33:44:55:66", manager.audioSource?.mac)
        for (length in 6 until source.size) manager.receivePacket(source.copyOf(length))
        manager.receivePacket(source.copyOf().also { it[12] = 0x7f })
        assertEquals(1, callbacks.count { it == "onAudioSourceReceived" })
        assertEquals(AACPManager.Companion.AudioSourceType.MEDIA, manager.audioSource?.type)
        val devices = byteArrayOf(4, 0, 4, 0, 0x2e, 0, 0, 0, 1, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0, 1)
        manager.receivePacket(devices)
        val prior = manager.connectedDevices
        manager.receivePacket(devices.copyOf(devices.size - 1))
        assertSame(prior, manager.connectedDevices)
        assertEquals(1, callbacks.count { it == "onConnectedDevicesReceived" })
    }
}
