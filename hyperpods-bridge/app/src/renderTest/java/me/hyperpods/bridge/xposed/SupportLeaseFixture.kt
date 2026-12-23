package me.hyperpods.bridge.xposed

import android.os.SystemClock
import android.content.Context
import me.hyperpods.bridge.protocol.DeviceSupportChannel

/** Inject the signed-channel result without changing production target-resolution logic. */
internal object SupportLeaseFixture {
    /** Robolectric can reuse Kotlin objects across application sandboxes; start an independent sender. */
    fun resetPublisher(context: Context) {
        for (name in listOf("states", "invalidatedSessions")) {
            val values = DeviceSupportChannel::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(DeviceSupportChannel) as MutableMap<*, *>
            values.clear()
        }
        context.getSharedPreferences(DeviceSupportChannel.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Reset only authorization data; each consumer fixture owns its receiver/view cleanup. */
    fun resetHost() {
        val registry = DeviceSupport::class.java.getDeclaredField("registry")
            .apply { isAccessible = true }.get(DeviceSupport) as DeviceSupportRegistry
        registry.clearFeeds()
        for (name in listOf("identities", "sessions")) {
            (DeviceSupportRegistry::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(registry) as MutableMap<*, *>).clear()
        }
        (DeviceSupportRegistry::class.java.getDeclaredField("invalidatedSessions").apply { isAccessible = true }
            .get(registry) as MutableSet<*>).clear()
        for (name in listOf("publisher", "sequence", "leaseAt")) {
            DeviceSupportRegistry::class.java.getDeclaredField(name).apply { isAccessible = true }.setLong(registry, -1L)
        }
        DeviceSupportRegistry::class.java.getDeclaredField("activeAddress").apply { isAccessible = true }.set(registry, null)
    }

    fun grant(address: String, session: Long = 7, model: String = "A3049",
        publisher: Long? = null): DeviceSupportRegistry.Lease {
        val registry = DeviceSupport::class.java.getDeclaredField("registry")
            .apply { isAccessible = true }.get(DeviceSupport) as DeviceSupportRegistry
        fun serial(name: String) = DeviceSupportRegistry::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.getLong(registry)
        val source = publisher ?: (serial("publisher") + 1)
        val sequence = if (source == serial("publisher")) serial("sequence") + 1 else 1L
        val now = SystemClock.elapsedRealtime()
        check(registry.receive(address, model, session, true, false, source, sequence, now, now))
        return requireNotNull(registry.lease(now))
    }
}
