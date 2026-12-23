/*
 * Vendored into HyperPods Bridge from LibrePods (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 * Package renamed for the HyperPods standalone module.
 *
 * Requires libbluetooth_socket.so loaded first (hidden API exemptions).
 */

package me.hyperpods.bridge.protocol.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import me.hyperpods.bridge.BridgeApp
import java.lang.reflect.Constructor

object BluetoothConnectionManager {
    /**
     * 写侧（ProtocolSession 的握手/会话线程）与读侧（主线程的媒体回调 → AACP 写包）不是同一线程，
     * 而写入并不总在 pendingControls 锁内完成。普通字段在 JMM 下没有可见性保证：
     * 主线程可能读到旧 socket（媒体流状态静默发不出去）。
     */
    @Volatile var aacpSocket: BluetoothSocket? = null
    /** 与 [aacpSocket] 同理：写侧在读/写两个线程上可见。 */
    @Volatile var attSocket: BluetoothSocket? = null
}

/**
 * Create an L2CAP BluetoothSocket for the given PSM (LibrePods uses 4097 for AACP).
 * Tries several constructor signatures used across Android versions.
 */
fun createBluetoothSocket(
    adapter: BluetoothAdapter,
    device: BluetoothDevice,
    uuid: ParcelUuid,
    psm: Int
): BluetoothSocket {
    BridgeApp.loadNativeHooks()

    val type = 3 // TYPE_L2CAP
    val auth = true
    val encrypt = true

    // (paramTypes to args) — order matters; primitives must be exact
    val attempts: List<Pair<Array<Class<*>>, Array<Any?>>> = listOf(
        // Android 16 QPR3-ish: (adapter, device, type, auth, encrypt, psm, uuid)
        arrayOf(
            BluetoothAdapter::class.java,
            BluetoothDevice::class.java,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            ParcelUuid::class.java
        ) to arrayOf(adapter, device, type, auth, encrypt, psm, uuid),

        // (device, type, auth, encrypt, psm, uuid)
        arrayOf(
            BluetoothDevice::class.java,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            ParcelUuid::class.java
        ) to arrayOf(device, type, auth, encrypt, psm, uuid),

        // (type, auth, encrypt, device, psm, uuid)
        arrayOf(
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            BluetoothDevice::class.java,
            Int::class.javaPrimitiveType!!,
            ParcelUuid::class.java
        ) to arrayOf(type, auth, encrypt, device, psm, uuid),

        // Android 10's outgoing Classic socket constructor includes an fd argument.
        // -1 means no existing descriptor. Never supply a process descriptor such as stdout (1).
        // Keep this after the newer signatures so their existing path remains preferred.
        // (type, fd, auth, encrypt, device, psm, uuid)
        arrayOf(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            BluetoothDevice::class.java,
            Int::class.javaPrimitiveType!!,
            ParcelUuid::class.java
        ) to arrayOf(type, -1, auth, encrypt, device, psm, uuid),
    )

    logAvailableConstructors()

    var last: Throwable? = null
    for ((index, pair) in attempts.withIndex()) {
        val (types, args) = pair
        try {
            Log.d(TAG, "Trying constructor #${index + 1}: ${types.joinToString { it.simpleName }}")
            val ctor: Constructor<BluetoothSocket> =
                BluetoothSocket::class.java.getDeclaredConstructor(*types)
            ctor.isAccessible = true
            val socket = ctor.newInstance(*args)
            Log.i(TAG, "BluetoothSocket created via constructor #${index + 1}")
            return socket
        } catch (t: Throwable) {
            Log.w(TAG, "Constructor #${index + 1} failed: ${t.javaClass.simpleName}: ${t.message}")
            last = t
        }
    }

    // AACP (PSM 4097) and ATT here are Classic L2CAP. createL2capChannel is
    // LE CoC, a different transport; it can never be a fallback for these channels.
    throw IllegalStateException("Classic L2CAP socket construction unavailable", last)
}

private fun logAvailableConstructors() {
    try {
        val ctors = BluetoothSocket::class.java.declaredConstructors
        Log.d(TAG, "BluetoothSocket has ${ctors.size} constructors:")
        ctors.forEachIndexed { i, c ->
            val params = c.parameterTypes.joinToString { it.simpleName }
            Log.d(TAG, "  ctor[$i]: ($params)")
        }
    } catch (t: Throwable) {
        Log.w(TAG, "list constructors failed: ${t.message}")
    }
}

private const val TAG = "createSocket<psm>"
