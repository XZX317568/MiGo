package me.hyperpods.bridge.xposed

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.ParcelUuid

/** The ROM provider exposes one anonymous headset column. Never assign a competing source to AirPods. */
internal object NativeHeadsetSlotOwner {
    private fun uuid(short: String) = ParcelUuid.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    private val headset = uuid("1108")
    private val headsetGateway = uuid("1112")
    private val handsfree = uuid("111e")
    private val handsfreeGateway = uuid("111f")

    private val methodCache = java.util.concurrent.ConcurrentHashMap<Pair<Class<*>, String>, java.lang.reflect.Method>()

    private fun methodOf(target: Any, name: String): java.lang.reflect.Method =
        methodCache.computeIfAbsent(target.javaClass to name) { (clazz, m) -> clazz.getMethod(m) }

    /**
     * Reads existing bonded metadata only: no scan, connectGatt, route change or battery write.
     * Permission rejection is caught by runCatching and preserves the native headset column.
     */
    @SuppressLint("MissingPermission")
    fun competing(context: Context, airPodsAddress: String): Boolean = runCatching {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return@runCatching false
        val others = adapter.bondedDevices.filterNot { it.address.equals(airPodsAddress, true) }
        if (others.isEmpty()) return@runCatching false
        @Suppress("UNCHECKED_CAST")
        val local = (methodOf(adapter, "getUuids").invoke(adapter) as? Array<ParcelUuid>).orEmpty()
        others.any { device ->
            if (methodOf(device, "isConnected").invoke(device) != true) return@any false
            val remote = device.uuids.orEmpty()
            // Same HSP/HFP combinations used by this ROM's WidgetProvider.q().
            val nativeHeadset = (headsetGateway in local && headset in remote) ||
                (handsfreeGateway in local && handsfree in remote) ||
                (handsfree in local && handsfreeGateway in remote)
            nativeHeadset && methodOf(device, "getBatteryLevel").invoke(device) != -1
        }
    }.getOrDefault(true) // A changed ROM/permission cannot establish ownership of the anonymous column.
}
