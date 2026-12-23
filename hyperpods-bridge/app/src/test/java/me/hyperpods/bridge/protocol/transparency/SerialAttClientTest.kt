package me.hyperpods.bridge.protocol.transparency

import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class TestAuthority : TransparencyAuthority {
    @Volatile var key: TransparencySessionKey? = TransparencySessionKey("00:11:22:33:44:55", 1)
    var rejectExecution = false
    override fun current() = key
    @Synchronized override fun executeIfCurrent(key: TransparencySessionKey, action: () -> Unit): Boolean {
        if (this.key != key || rejectExecution) return false
        action()
        return true
    }
}

internal class TestChannel : AttPacketChannel {
    val packets = Collections.synchronizedList(mutableListOf<ByteArray>())
    val incoming = LinkedBlockingQueue<ByteArray>()
    @Volatile var connected = false
    @Volatile var closed = false
    var onSend: (ByteArray) -> Unit = {}
    override fun connect() { connected = true }
    override fun send(packet: ByteArray) { if (closed) throw EOFException(); packets.add(packet.copyOf()); onSend(packet) }
    override fun receive(): ByteArray {
        val value = incoming.take()
        if (value.isEmpty() || closed) throw EOFException()
        return value
    }
    override fun close() { closed = true; incoming.offer(byteArrayOf()) }
}

class SerialAttClientTest {
    @Test fun notificationsCannotCompleteReads() {
        val auth = TestAuthority()
        val socket = TestChannel().apply {
            onSend = {
                incoming.offer(byteArrayOf(0x1B, 0x18, 0) + TransparencySettingsTest.fixture())
                incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
            }
        }
        SerialAttClient(socket, auth, auth.key!!).use {
            it.connect()
            assertEquals(.4f, it.readTransparency().tone(TransparencyEar.RIGHT), 0f)
        }
    }

    @Test fun errorResponseMustMatchRequestAndHandle() {
        for ((packet, reason) in listOf(
            byteArrayOf(1, 0x0A, 0x18, 0, 3) to TransparencyFailure.REJECTED,
            byteArrayOf(1, 0x12, 0x18, 0, 3) to TransparencyFailure.PROTOCOL,
            byteArrayOf(1, 0x0A, 0x19, 0, 3) to TransparencyFailure.PROTOCOL,
            byteArrayOf(1, 0x0A, 0x18, 0) to TransparencyFailure.PROTOCOL,
            byteArrayOf(0x13) to TransparencyFailure.PROTOCOL)) {
            val auth = TestAuthority()
            val socket = TestChannel().apply { onSend = { incoming.offer(packet) } }
            SerialAttClient(socket, auth, auth.key!!).use {
                it.connect()
                assertFailure(reason) { it.readTransparency() }
                assertTrue(socket.closed)
            }
        }
    }

    @Test fun timeoutRetiresStreamAndLateResponseCannotSatisfyNewRequest() {
        val auth = TestAuthority()
        val socket = TestChannel()
        SerialAttClient(socket, auth, auth.key!!, timeoutMs = 40).use {
            it.connect()
            assertFailure(TransparencyFailure.TIMEOUT) { it.readTransparency() }
            assertTrue(socket.closed)
            socket.incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
            assertFailure(TransparencyFailure.TIMEOUT) { it.readTransparency() }
            assertEquals(1, socket.packets.size)
        }
    }

    @Test fun twoConcurrentCallersHaveOnlyOneOutstandingRequest() {
        val auth = TestAuthority()
        val firstSent = CountDownLatch(1)
        val secondSent = CountDownLatch(1)
        val socket = TestChannel().apply { onSend = { if (packets.size == 1) firstSent.countDown() else secondSent.countDown() } }
        val pool = Executors.newFixedThreadPool(2)
        SerialAttClient(socket, auth, auth.key!!).use { client ->
            try {
                client.connect()
                val first = pool.submit<TransparencySettings> { client.readTransparency() }
                assertTrue(firstSent.await(1, TimeUnit.SECONDS))
                val second = pool.submit<TransparencySettings> { client.readTransparency() }
                assertFalse(secondSent.await(50, TimeUnit.MILLISECONDS))
                socket.incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
                first.get(1, TimeUnit.SECONDS)
                assertTrue(secondSent.await(1, TimeUnit.SECONDS))
                socket.incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
                second.get(1, TimeUnit.SECONDS)
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun revocationBetweenPrecheckAndWriteSendsNothing() {
        val auth = TestAuthority()
        val socket = TestChannel()
        SerialAttClient(socket, auth, auth.key!!).use {
            it.connect()
            auth.rejectExecution = true
            assertFailure(TransparencyFailure.SESSION_CHANGED) { it.readTransparency() }
            assertEquals(0, socket.packets.size)
        }
    }

    @Test fun fullReadIsRequiredAndTruncatedReadRetiresChannel() {
        val auth = TestAuthority()
        val socket = TestChannel().apply { onSend = { incoming.offer(byteArrayOf(0x0B) + ByteArray(50)) } }
        SerialAttClient(socket, auth, auth.key!!).use {
            it.connect()
            assertFailure(TransparencyFailure.INVALID_VALUE) { it.readTransparency() }
            assertTrue(socket.closed)
        }
    }

    private fun assertFailure(reason: TransparencyFailure, action: () -> Unit) {
        try { action(); fail("Expected $reason") } catch (error: TransparencyException) { assertEquals(reason, error.reason) }
    }
}
