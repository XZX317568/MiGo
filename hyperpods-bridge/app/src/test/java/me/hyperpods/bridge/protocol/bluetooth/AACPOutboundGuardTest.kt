package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source guards for the outbound/readback split (2026-10-12).
 *
 * The bug being pinned: every outbound send recorded the *attempted* value into
 * controlCommandStatusList and notified controlCommandListeners, so a send that never reached
 * the headset still looked like a genuine device report — later readbacks returned the poisoned
 * value, and listeners fired for a request the device never confirmed.
 *
 * Text-level guards because the behaviour lives behind Android-only socket/Bluetooth types;
 * they sit beside the behavioural PacketWriterTest as defence-in-depth.
 */
class AACPOutboundGuardTest {

    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/protocol/bluetooth/AACPManager.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("AACPManager.kt not found (user.dir=" + System.getProperty("user.dir") + ")")
    }

    private fun body(text: String, startMarker: String): String {
        val start = text.indexOf(startMarker)
        assertTrue("missing $startMarker", start >= 0)
        val end = text.indexOf("\n    }\n", start + startMarker.length)
        assertTrue("unterminated $startMarker", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `all four sendControlCommand overloads never write device status`() {
        val text = source()
        val markers = listOf(
            "fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {",
            "fun sendControlCommand(identifier: Byte, value: Byte): Boolean {",
            "fun sendControlCommand(identifier: Byte, value: Boolean): Boolean {",
            "fun sendControlCommand(identifier: Byte, value: Int): Boolean {"
        )
        for (marker in markers) {
            val b = body(text, marker)
            assertFalse("$marker must not cache outbound as device status", b.contains("setControlCommandStatusValue"))
        }
    }

    @Test
    fun `sendPacket keeps opcode checks and delegates the write without touching status`() {
        val b = body(source(), "internal fun sendPacket(packet: ByteArray, socket: android.bluetooth.BluetoothSocket,")
        assertFalse("sendPacket must not cache outbound as device status", b.contains("setControlCommandStatusValue"))
        assertTrue("sendPacket keeps the outbound opcode/identifier check", b.contains("ControlCommandIdentifiers.fromByte"))
        assertTrue("sendPacket keeps the production socket-connected check", b.contains("socket.isConnected"))
        assertTrue("sendPacket delegates the actual write to the pure helper", b.contains("PacketWriter.writeBounded(packet, socket.outputStream"))
        assertFalse("null-unsafe optimistic write must be gone", b.contains("outputStream?.write"))
    }

    @Test
    fun `device reports notify listeners exactly once`() {
        val text = source()
        val calls = Regex("listener\\.onControlCommandReceived").findAll(text).count()
        assertEquals("control-command listeners must be notified from a single path", 1, calls)
        // `(?m)^\s*` skips the explanatory comment that only names the helper in prose.
        assertEquals(
            "setControlCommandStatusValue must be defined once and called only by receivePacket",
            1,
            Regex("(?m)^\\s*setControlCommandStatusValue\\(").findAll(text).count()
        )
        assertFalse(
            "receivePacket must not invoke listeners itself (already done by setControlCommandStatusValue)",
            body(text, "fun receivePacket(packet: ByteArray)").contains("listener.onControlCommandReceived")
        )
    }

    @Test
    fun `device state is cached before listeners are notified`() {
        // A listener that reads getControlCommandStatus()/owns during the callback must see the
        // value just reported — not the previous one. So the cache add + ownership mirror must come
        // BEFORE the single notification loop.
        val b = body(source(), "private fun setControlCommandStatusValue(")
        val cacheAdd = b.indexOf("controlCommandStatusList.add(")
        val ownMirror = b.indexOf("owns = value.isNotEmpty()")
        val notify = b.indexOf("controlCommandListeners[identifier]?.forEach")
        assertTrue("cache add must exist", cacheAdd >= 0)
        assertTrue("ownership mirror must exist", ownMirror >= 0)
        assertTrue("notification loop must exist", notify >= 0)
        assertTrue("cache must be written before notify", cacheAdd < notify)
        assertTrue("ownership must be mirrored before notify", ownMirror < notify)
        assertEquals("notification happens once", 1, Regex("forEach \\{ listener").findAll(b).count())
    }
}
