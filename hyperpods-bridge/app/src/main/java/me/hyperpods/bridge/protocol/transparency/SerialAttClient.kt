package me.hyperpods.bridge.protocol.transparency

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class TransparencyFailure { SESSION_CHANGED, UNAVAILABLE, CONNECT, TIMEOUT, DISCONNECTED, PROTOCOL, REJECTED, INVALID_VALUE }
class TransparencyException(val reason: TransparencyFailure, val attError: Int? = null) : IOException(reason.name)

/** One complete Classic L2CAP SDU per receive. close() must interrupt connect/read/write. */
interface AttPacketChannel : Closeable {
    fun connect()
    fun send(packet: ByteArray)
    fun receive(): ByteArray
}

data class TransparencySessionKey(val address: String, val generation: Long)

/** Implement using the same monitor as physical ProtocolSession changes, never a cached UI snapshot. */
interface TransparencyAuthority {
    /** Only a currently confirmed A3049 and observed ATT environment may return a key. */
    fun current(): TransparencySessionKey?
    /** Check and execute under that monitor. Action is bounded socket output, not a response wait. */
    fun executeIfCurrent(key: TransparencySessionKey, action: () -> Unit): Boolean
}

/**
 * A single request may be outstanding. No opcode queues survive failure or carry into another stream.
 * A timeout retires the socket even if a late response subsequently arrives. AACP is never referenced.
 */
class SerialAttClient(
    private val channel: AttPacketChannel,
    private val authority: TransparencyAuthority,
    val key: TransparencySessionKey,
    private val timeoutMs: Long = 2_500,
    private val connectTimeoutMs: Long = 5_000,
    private val deadlines: ScheduledExecutorService = sharedDeadlines
) : Closeable {
    private val serial = Any()
    private val failure = AtomicReference<TransparencyFailure?>(null)
    private var connected = false

    fun connect() = synchronized(serial) {
        ensureCurrent()
        bounded(connectTimeoutMs) {
            channel.connect()
            ensureCurrent()
            connected = true
        }
    }

    fun readTransparency(): TransparencySettings = synchronized(serial) {
        val response = exchange(0x0A, 0x18, byteArrayOf(), 0x0B)
        try {
            TransparencySettings.decode(response.copyOfRange(1, response.size))
        } catch (_: IllegalArgumentException) {
            retire(TransparencyFailure.INVALID_VALUE)
            throw TransparencyException(TransparencyFailure.INVALID_VALUE)
        }
    }

    /** 0x13 acknowledges the write; callers still need a separate fresh read to confirm the value. */
    fun writeTransparency(settings: TransparencySettings) = synchronized(serial) {
        exchange(0x12, 0x18, settings.bytes(), 0x13)
        Unit
    }

    private fun exchange(opcode: Int, handle: Int, value: ByteArray, expected: Int): ByteArray {
        ensureCurrent()
        if (!connected) throw TransparencyException(TransparencyFailure.CONNECT)
        return bounded(timeoutMs) {
            val request = byteArrayOf(opcode.toByte(), handle.toByte(), (handle shr 8).toByte()) + value
            if (!authority.executeIfCurrent(key) { channel.send(request) }) {
                retire(TransparencyFailure.SESSION_CHANGED)
                throw TransparencyException(TransparencyFailure.SESSION_CHANGED)
            }
            while (true) {
                val packet = channel.receive()
                ensureCurrent()
                if (packet.isEmpty() || packet.size > TransparencySettings.MAX_BYTES + 3) protocolError()
                val received = packet[0].toInt() and 0xFF
                // Notifications are not responses. We do not subscribe or cache them: every edit reads afresh.
                if (received == 0x1B) {
                    if (packet.size < 3) protocolError()
                    continue
                }
                if (received == 0x01) {
                    if (packet.size != 5 || (packet[1].toInt() and 0xFF) != opcode ||
                        (packet[2].toInt() and 0xFF) != (handle and 0xFF) ||
                        (packet[3].toInt() and 0xFF) != (handle shr 8)) protocolError()
                    val error = packet[4].toInt() and 0xFF
                    retire(TransparencyFailure.REJECTED)
                    throw TransparencyException(TransparencyFailure.REJECTED, error)
                }
                if (received != expected || (expected == 0x13 && packet.size != 1)) protocolError()
                return@bounded packet
            }
            @Suppress("UNREACHABLE_CODE") error("Unreachable")
        }
    }

    private fun ensureCurrent() {
        failure.get()?.let { throw TransparencyException(it) }
        if (authority.current() != key) {
            retire(TransparencyFailure.SESSION_CHANGED)
            throw TransparencyException(TransparencyFailure.SESSION_CHANGED)
        }
    }

    private fun protocolError(): Nothing {
        retire(TransparencyFailure.PROTOCOL)
        throw TransparencyException(TransparencyFailure.PROTOCOL)
    }

    private fun <T> bounded(duration: Long, action: () -> T): T {
        val timer = deadlines.schedule({ retire(TransparencyFailure.TIMEOUT) }, duration, TimeUnit.MILLISECONDS)
        try {
            val result = action()
            failure.get()?.let { throw TransparencyException(it) }
            return result
        } catch (error: Exception) {
            val reason = failure.get() ?: (error as? TransparencyException)?.reason ?: TransparencyFailure.DISCONNECTED
            retire(reason)
            throw if (error is TransparencyException && error.reason == reason) error else TransparencyException(reason)
        } finally {
            timer.cancel(false)
        }
    }

    private fun retire(reason: TransparencyFailure) {
        if (failure.compareAndSet(null, reason)) runCatching { channel.close() }
    }

    override fun close() = retire(TransparencyFailure.DISCONNECTED)

    companion object {
        private val sharedDeadlines = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "HyperPods-ATT-deadlines").apply { isDaemon = true }
        }
    }
}
