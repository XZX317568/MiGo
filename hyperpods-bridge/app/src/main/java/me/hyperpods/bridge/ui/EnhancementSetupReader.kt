package me.hyperpods.bridge.ui

import android.content.Context
import android.content.pm.PackageManager

/** Queries only declared, known hosts. A visibility/read failure stays unknown. */
internal object EnhancementSetupReader {
    data class Host(val installed: Boolean?, val version: String?)

    private const val CACHE_TTL_MS = 15_000L
    private data class CacheEntry(
        val pmIdentity: Int,
        val capturedAtMs: Long,
        val hosts: Map<String, Host>,
    )
    @Volatile private var cache: CacheEntry? = null

    @Suppress("DEPRECATION")
    fun hosts(context: Context): Map<String, Host> {
        val pm = context.packageManager
        val pmId = System.identityHashCode(pm)
        val now = android.os.SystemClock.elapsedRealtime()
        cache?.takeIf { it.pmIdentity == pmId && now - it.capturedAtMs in 0L until CACHE_TTL_MS }?.let {
            return it.hosts
        }
        val resolved = EnhancementSetupChecklist.Surface.entries.mapNotNull { it.hostPackage }.distinct().associateWith { name ->
            try {
                val info = pm.getPackageInfo(name, 0)
                Host(true, "${info.versionName.orEmpty()} (${info.longVersionCode})")
            } catch (_: PackageManager.NameNotFoundException) {
                Host(false, null)
            } catch (_: Exception) {
                Host(null, null)
            }
        }
        // Real devices always have com.android.settings installed; avoid caching an unpopulated test PM.
        if (now > 0L && resolved["com.android.settings"]?.installed == true) {
            cache = CacheEntry(pmId, now, resolved)
        }
        return resolved
    }
}
