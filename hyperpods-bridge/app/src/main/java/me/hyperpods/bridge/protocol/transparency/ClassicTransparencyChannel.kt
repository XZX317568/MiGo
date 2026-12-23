package me.hyperpods.bridge.protocol.transparency

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.ParcelUuid
import me.hyperpods.bridge.protocol.bluetooth.createBluetoothSocket
import java.io.EOFException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Independently owned Classic PSM 31. Never touches BluetoothConnectionManager's AACP/legacy ATT globals. */
class ClassicTransparencyChannel(context: Context, private val key: TransparencySessionKey) : AttPacketChannel {
    private val context = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val ownedSocket = AtomicReference<BluetoothSocket?>(null)

    @SuppressLint("MissingPermission")
    override fun connect() {
        if (closed.get()) throw IOException("ATT closed")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw TransparencyException(TransparencyFailure.UNAVAILABLE)
        val device = adapter.getRemoteDevice(key.address)
        val socket = try {
            createBluetoothSocket(adapter, device, ParcelUuid(UUID(0L, 0L)), 31)
        } catch (_: Exception) {
            throw TransparencyException(TransparencyFailure.UNAVAILABLE)
        }
        if (!ownedSocket.compareAndSet(null, socket)) {
            socket.close()
            throw IOException("ATT already connected")
        }
        if (closed.get()) {
            ownedSocket.getAndSet(null)?.close()
            throw IOException("ATT closed")
        }
        socket.connect()
        if (closed.get()) throw IOException("ATT closed")
    }

    override fun send(packet: ByteArray) {
        val socket = ownedSocket.get() ?: throw EOFException()
        if (closed.get()) throw EOFException()
        val max = socket.maxTransmitPacketSize
        if (max > 0 && packet.size > max) throw TransparencyException(TransparencyFailure.INVALID_VALUE)
        socket.outputStream.write(packet)
        socket.outputStream.flush()
    }

    override fun receive(): ByteArray {
        val socket = ownedSocket.get() ?: throw EOFException()
        if (closed.get()) throw EOFException()
        // BluetoothSocket exposes one L2CAP SDU at a time. Allocate for the whole SDU, not a 100-byte prefix.
        val buffer = ByteArray(socket.maxReceivePacketSize.coerceIn(1_024, 65_535))
        val count = socket.inputStream.read(buffer)
        if (count <= 0) throw EOFException()
        return buffer.copyOf(count)
    }

    override fun close() {
        closed.set(true)
        runCatching { ownedSocket.getAndSet(null)?.close() }
    }
}
