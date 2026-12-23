package me.hyperpods.bridge.protocol

import android.app.Application
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.bluetooth.PeerDisplayIdentityParser
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class BoundaryPrivacyReplayTest {
    @Test fun smartRoutingIdentityMustNotPutPeerNameIntoOrdinaryLogs() {
        val name = "AUDIT-SYNTHETIC-PERSON-TABLET"
        val address = "12:34:56:78:9A:BC"
        fun text(value: String): ByteArray {
            val bytes = value.toByteArray(Charsets.UTF_8)
            return (if (bytes.size <= 32) byteArrayOf((0x40 + bytes.size).toByte())
                else byteArrayOf(0x61, bytes.size.toByte())) + bytes
        }
        val body = byteArrayOf(1, 0xE2.toByte()) + text("btAddress") + text(address) +
            text("btName") + text(name)
        val packet = byteArrayOf(4, 0, 4, 0, 0x11, 0, 0xBC.toByte(), 0x9A.toByte(),
            0x78, 0x56, 0x34, 0x12, body.size.toByte(), (body.size ushr 8).toByte()) + body
        assertEquals(name, PeerDisplayIdentityParser.parse(packet)?.name)
        ShadowLog.clear()
        AACPManager().receivePacket(packet)
        val logs = ShadowLog.getLogs().joinToString("\n") { it.msg }
        println("AUDIT synthetic peer-name present in normal logs=${logs.contains(name)}")
        assertFalse("Accepted identity payload leaked peer name: $logs", logs.contains(name))
    }
}
