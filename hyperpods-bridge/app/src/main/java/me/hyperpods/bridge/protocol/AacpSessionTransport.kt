/* Transport extracted from LibrePods-derived ProtocolSession (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 */
package me.hyperpods.bridge.protocol

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager
import me.hyperpods.bridge.protocol.bluetooth.createBluetoothSocket
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

/** The session owner alone decides admission, generations, readiness and recovery. */
internal interface SessionTransportHost<S : Any> {
    fun isCurrent(socket: S, sessionId: Long): Boolean
    fun claimOwnership(): Boolean
    fun isAdmitted(socket: S, sessionId: Long): Boolean
    fun onReady(socket: S, sessionId: Long)
    fun onPacket(socket: S, sessionId: Long, packet: ByteArray)
    fun onFailure(socket: S, sessionId: Long, reason: LinkDropReason, message: String)
}

/** Physical I/O only. The generic handle allows ordinary recording fakes without Unsafe. */
internal interface SessionSocketIo<S : Any> {
    fun create(adapter: BluetoothAdapter, device: BluetoothDevice): S
    fun connect(socket: S)
    fun input(socket: S): InputStream
    /** The read buffer must hold a whole L2CAP SDU; its maximum length is unsigned 16-bit. */
    fun maxReceivePacketSize(socket: S): Int = 0xffff
    fun close(socket: S)
    fun publish(socket: S?)
}

internal class BluetoothSessionSocketIo : SessionSocketIo<BluetoothSocket> {
    @android.annotation.SuppressLint("MissingPermission")
    override fun create(adapter: BluetoothAdapter, device: BluetoothDevice): BluetoothSocket {
        return createBluetoothSocket(adapter, device, ParcelUuid.fromString(ProtocolSession.AACP_UUID),
            ProtocolSession.AACP_PSM)
    }
    @android.annotation.SuppressLint("MissingPermission")
    override fun connect(socket: BluetoothSocket) = socket.connect()
    override fun input(socket: BluetoothSocket): InputStream = socket.inputStream
    override fun maxReceivePacketSize(socket: BluetoothSocket): Int = socket.maxReceivePacketSize
    override fun close(socket: BluetoothSocket) = socket.close()
    override fun publish(socket: BluetoothSocket?) { BluetoothConnectionManager.aacpSocket = socket }
}

internal interface SessionHandshakeWire {
    /** Recording fakes need no binding; production writes are tied to this physical owner. */
    fun bind(socket: Any, isCurrent: () -> Boolean): SessionHandshakeWire = this
    fun handshake(): Boolean
    fun featureFlags(): Boolean
    fun notifications(): Boolean
    fun proximity(bothKeys: Boolean): Boolean
    fun unknownPacket()
    fun claim(): Boolean
    fun disconnected()
}

internal class AacpHandshakeWire(private val aacp: AACPManager,
    private val capturedSocket: BluetoothSocket? = null,
    private val isCurrent: () -> Boolean = { true }) : SessionHandshakeWire {
    override fun bind(socket: Any, isCurrent: () -> Boolean): SessionHandshakeWire =
        AacpHandshakeWire(aacp, socket as BluetoothSocket, isCurrent)
    private fun send(packet: ByteArray): Boolean = capturedSocket?.let {
        aacp.sendPacket(packet, it, isCurrent)
    } ?: aacp.sendPacket(packet)
    private fun sendData(packet: ByteArray) = send(aacp.createDataPacket(packet))
    override fun handshake() = send(aacp.createHandshakePacket())
    override fun featureFlags() = sendData(aacp.createSetFeatureFlagsPacket())
    override fun notifications() = sendData(aacp.createRequestNotificationPacket())
    override fun proximity(bothKeys: Boolean) = sendData(aacp.createRequestProximityKeysPacket(
        if (bothKeys) (AACPManager.Companion.ProximityKeyType.IRK.value +
            AACPManager.Companion.ProximityKeyType.ENC_KEY.value).toByte()
        else AACPManager.Companion.ProximityKeyType.IRK.value))
    override fun unknownPacket() {
        if (!sendData(byteArrayOf(0x29, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())))
            throw IOException("admitted unknown packet failed")
    }
    override fun claim() = sendData(aacp.createControlCommandPacket(
        AACPManager.Companion.ControlCommandIdentifiers.OWNS_CONNECTION.value, byteArrayOf(0x01)))
    override fun disconnected() = aacp.disconnected()
}

/** Owns the physical socket and every transport worker handle, never connection truth.
 * No thread or Bluetooth operation starts during construction. Callbacks re-enter the original
 * monitor and owner generation check; no second lock, queue, connected flag or session counter.
 */
internal class AacpSessionTransport<S : Any>(
    private val monitor: Any,
    private val io: SessionSocketIo<S>,
    private val wire: SessionHandshakeWire,
    private val host: SessionTransportHost<S>,
    private val launch: (String, () -> Unit) -> Thread = { name, action ->
        thread(name = name, isDaemon = true, block = action)
    },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    @Volatile var socket: S? = null
        private set
    var readerThread: Thread? = null
        private set
    var handshakeThread: Thread? = null
        private set
    var connectThread: Thread? = null
        private set
    var watchdogThread: Thread? = null
        private set
    private var identityDeadlineThread: Thread? = null
    private var identityRefreshThread: Thread? = null
    private var refreshThread: Thread? = null
    private var identityDeadlineGeneration = 0L

    fun createSocket(adapter: BluetoothAdapter, device: BluetoothDevice): S = io.create(adapter, device)

    /** Own failure cleanup until connect succeeds; the caller then admits or discards the handle. */
    fun connect(sock: S, remainingBudgetMs: () -> Long?): Boolean = try {
        BoundedConnect.run(timeoutMs = BoundedConnect.DEFAULT_TIMEOUT_MS,
            remainingBudgetMs = remainingBudgetMs,
            abort = { discard(sock) }) { io.connect(sock) } != null
    } catch (failure: Throwable) {
        // Timeout/cancel returns false after abort; only an exceptional exit needs cleanup here.
        discard(sock)
        throw failure
    }

    /** Admission is called by the owner after its budget check. */
    fun admit(sock: S) { socket = sock; io.publish(sock) }
    fun discard(sock: S) { runCatching { io.close(sock) } }
    fun interruptHandshake() { handshakeThread?.interrupt() }

    /** The owner revokes readiness/generation before this, so EOF cannot retire a replacement. */
    fun close() {
        cancelIdentityDeadline()
        refreshThread?.interrupt()
        socket?.let { discard(it) }
        socket = null
        io.publish(null)
        wire.disconnected()
    }

    fun cancelIdentityDeadline() {
        identityDeadlineGeneration++
        identityDeadlineThread?.interrupt()
        identityDeadlineThread = null
        identityRefreshThread?.interrupt()
        identityRefreshThread = null
    }

    fun startIdentityDeadline(sock: S, sessionId: Long, expired: () -> Unit) {
        cancelIdentityDeadline()
        val deadlineGeneration = identityDeadlineGeneration
        identityDeadlineThread = launch("HyperPods-model-deadline") {
            try {
                // Real supported devices can send INFORMATION more than 15 seconds after connect.
                pause(sock, sessionId, 20_000L)
                withCurrent(sock, sessionId) {
                    if (identityDeadlineGeneration == deadlineGeneration) expired()
                }
            } catch (_: InterruptedException) { }
        }
    }

    /** Only the owner may call this, after both identity and handshake have passed. */
    fun completeAdmission(sock: S, sessionId: Long, readEarlyState: () -> Unit = {}) {
        val wire = wire.bind(sock) { host.isCurrent(sock, sessionId) }
        // Read early source evidence under the owner monitor, then release it before any
        // physical write.  A blocked Bluetooth output must never prevent EOF/deadline/close.
        synchronized(monitor) { ensureCurrent(sock, sessionId); readEarlyState(); ensureCurrent(sock, sessionId) }
        withCurrentIo(sock, sessionId) {
            wire.unknownPacket()
            if (!wire.proximity(bothKeys = true)) throw IOException("admitted proximity failed")
        }
        val claim = synchronized(monitor) { ensureCurrent(sock, sessionId); host.claimOwnership() }
        if (claim) withCurrentIo(sock, sessionId) {
            if (!wire.claim()) throw IOException("admitted OWNS=1 failed")
        }
        withCurrentIo(sock, sessionId) {
            if (!wire.notifications()) throw IOException("admitted notifications failed")
        }
        refreshThread = launch("HyperPods-admitted-refresh") {
            try {
                pause(sock, sessionId, 5_000L)
                val admitted = synchronized(monitor) { host.isAdmitted(sock, sessionId) }
                if (admitted) withCurrentIo(sock, sessionId) {
                    if (!wire.handshake() || !wire.featureFlags() || !wire.notifications() ||
                        !wire.proximity(bothKeys = false)) throw IOException("admitted refresh write failed")
                }
            } catch (_: InterruptedException) {
                // Cancelled or superseded during the delay or a write.
            } catch (failure: Exception) {
                synchronized(monitor) {
                    if (Thread.currentThread().isInterrupted || !host.isAdmitted(sock, sessionId)) return@launch
                    Log.e(TAG, "admitted refresh failed", failure)
                    host.onFailure(sock, sessionId, LinkDropReason.CONNECT_FAILED, "控制握手失败，请重新连接")
                }
            }
        }
    }

    fun startConnectLoop(action: () -> Unit) { connectThread = launch("HyperPods-connect", action) }

    /** The supplied owner check includes the existing physical generation and desiredRunning. */
    fun scheduleWatchdog(delayMs: Long, stillAuthorized: () -> Boolean, restart: () -> Unit) {
        watchdogThread = launch("HyperPods-watchdog") {
            try { sleep(delayMs) } catch (_: InterruptedException) { return@launch }
            if (stillAuthorized()) restart()
        }
    }

    private fun ensureCurrent(sock: S, sessionId: Long) {
        if (!host.isCurrent(sock, sessionId) || Thread.currentThread().isInterrupted) {
            throw InterruptedException("superseded control session")
        }
    }

    private fun <T> withCurrent(sock: S, sessionId: Long, action: () -> T): T = synchronized(monitor) {
        ensureCurrent(sock, sessionId)
        action()
    }

    /** Validate under the transport monitor, perform physical I/O without holding it, then
     * validate the same generation again. */
    private fun <T> withCurrentIo(sock: S, sessionId: Long, action: () -> T): T {
        synchronized(monitor) { ensureCurrent(sock, sessionId) }
        val result = action()
        synchronized(monitor) { ensureCurrent(sock, sessionId) }
        return result
    }

    private fun pause(sock: S, sessionId: Long, ms: Long) {
        ensureCurrent(sock, sessionId)
        sleep(ms)
        ensureCurrent(sock, sessionId)
    }

    fun startHandshake(sock: S, sessionId: Long) {
        val wire = wire.bind(sock) { host.isCurrent(sock, sessionId) }
        interruptHandshake()
        handshakeThread = launch("HyperPods-handshake") {
            try {
                // Identification only: no ownership, routing, settings or proximity keys yet.
                if (!withCurrentIo(sock, sessionId) {
                        wire.handshake() && wire.featureFlags() && wire.notifications()
                    }) throw IOException("mandatory handshake write failed")
                pause(sock, sessionId, 200)
                // Each mandatory second-round write must succeed before owner readiness.
                // AACP returns false on a disappeared channel rather than always throwing.
                withCurrentIo(sock, sessionId) {
                    if (!wire.handshake()) throw IOException("handshake round 2 write failed")
                }
                pause(sock, sessionId, 200)
                withCurrentIo(sock, sessionId) {
                    if (!wire.featureFlags()) throw IOException("handshake round 2 feature flags failed")
                }
                pause(sock, sessionId, 200)
                withCurrentIo(sock, sessionId) {
                    if (!wire.notifications()) throw IOException("handshake round 2 notification request failed")
                }
                synchronized(monitor) { ensureCurrent(sock, sessionId) }
                Log.i(TAG, "Identity handshake complete")
                // Admission performs bounded physical writes outside the monitor so reader EOF,
                // identity deadlines and closeSocket can abort a backpressured stream.
                host.onReady(sock, sessionId)
                val admitted = synchronized(monitor) {
                    host.isCurrent(sock, sessionId) && host.isAdmitted(sock, sessionId)
                }
                if (!admitted) scheduleIdentityRefresh(sock, sessionId)
            } catch (_: InterruptedException) {
                Log.i(TAG, "handshake cancelled for closed/replaced control session")
            } catch (t: Throwable) {
                Log.e(TAG, "handshake failed", t)
                host.onFailure(sock, sessionId, LinkDropReason.CONNECT_FAILED, "控制握手失败，请重新连接")
            }
        }
    }

    /** Bound identity-only retries while a newly connected headset finishes starting up. */
    private fun scheduleIdentityRefresh(sock: S, sessionId: Long) {
        val wire = wire.bind(sock) { host.isCurrent(sock, sessionId) }
        val deadlineGeneration = identityDeadlineGeneration
        identityRefreshThread = launch("HyperPods-identity-refresh") {
            try {
                // The captured cold connection answered status requests immediately but supplied
                // INFORMATION only after the 5.6s retry. Do not leave a four-second gap after
                // the first refresh; retain the final fallback and the separate identity deadline.
                for (delay in longArrayOf(1_000L, 1_000L, 1_000L, 2_000L)) {
                    // Admission can cancel this worker before it starts or between retries.
                    val needed = synchronized(monitor) {
                        identityDeadlineGeneration == deadlineGeneration && !host.isAdmitted(sock, sessionId)
                    }
                    if (!needed) return@launch
                    pause(sock, sessionId, delay)
                    val neededNow = synchronized(monitor) {
                        identityDeadlineGeneration == deadlineGeneration && !host.isAdmitted(sock, sessionId)
                    }
                    if (!neededNow) return@launch
                    val refreshed = withCurrentIo(sock, sessionId) {
                        wire.handshake() && wire.featureFlags() && wire.notifications()
                    }
                    if (!refreshed) throw IOException("identity refresh write failed")
                }
            } catch (_: InterruptedException) {
                // Identity arrived, or this physical session was closed/replaced.
            } catch (t: Throwable) {
                Log.e(TAG, "identity refresh failed", t)
                host.onFailure(sock, sessionId, LinkDropReason.CONNECT_FAILED, "控制握手失败，请重新连接")
            }
        }
    }

    fun startReader(sock: S, sessionId: Long) {
        readerThread?.interrupt()
        readerThread = launch("HyperPods-aacp-read") {
            val input = try { io.input(sock) } catch (e: Exception) {
                Log.e(TAG, "no input stream", e)
                host.onFailure(sock, sessionId, LinkDropReason.CONTROL_EOF, "AACP disconnected")
                return@launch
            }
            // BluetoothSocket.read returns only bytes from its current L2CAP record. A small
            // buffer splits that record across reads; the negotiated RX MTU avoids that split.
            val buf = ByteArray(io.maxReceivePacketSize(sock))
            val decoder = AacpFrameDecoder()
            while (host.isCurrent(sock, sessionId)) {
                try {
                    val n = input.read(buf)
                    if (n <= 0) { Log.w(TAG, "AACP read EOF"); break }
                    val packets = decoder.feed(buf, n, endOfRecord = true)
                    synchronized(monitor) {
                        if (!host.isCurrent(sock, sessionId)) return@launch
                        if (!host.isAdmitted(sock, sessionId)) {
                            // Diagnose absent identity without logging names, serials or key payloads.
                            val opcodes = packets.map { it.getOrNull(4)?.toInt()?.and(0xff) }
                            Log.i(TAG, "identity input session=$sessionId bytes=$n opcodes=$opcodes")
                        }
                    }
                    for (packet in packets) {
                        synchronized(monitor) {
                            if (!host.isCurrent(sock, sessionId)) return@launch
                        }
                        // The owner rechecks and mutates under its monitor, then may perform
                        // bounded admission I/O. Holding our outer monitor would defeat that split.
                        host.onPacket(sock, sessionId, packet)
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "AACP read error", e)
                    break
                }
            }
            host.onFailure(sock, sessionId, LinkDropReason.CONTROL_EOF, "AACP disconnected")
        }
    }

    companion object { private const val TAG = "HyperPods/Protocol" }
}
