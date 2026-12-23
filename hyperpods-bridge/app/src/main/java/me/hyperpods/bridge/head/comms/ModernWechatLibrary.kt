package me.hyperpods.bridge.head.comms

import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Load only the module APK captured by LSPosed for this process, including its
 * same-archive helper. An installed package lookup can select a newer APK than
 * the Java classes already loaded by LSPosed, so it is not a fallback here. */
internal class ModernWechatLibrary(
    private val loadLibrary: (String) -> Unit = { System.load(it) }
) {
    private var attempted = false
    private var loaded = false
    private var capturedApks: List<String>? = null

    /** Both LSPosed entrypoints provide their own module metadata. The first
     * capture belongs to this process even if the installed package later changes. */
    @Synchronized fun capture(moduleApks: List<String>) {
        if (capturedApks == null && !attempted) capturedApks = moduleApks.toList()
    }

    @Synchronized fun loadCaptured(): Boolean = load(capturedApks.orEmpty())

    @Synchronized fun load(moduleApks: List<String>): Boolean {
        if (attempted) return loaded
        attempted = true
        val apk = moduleApks.distinct().firstOrNull { path ->
            runCatching {
                ZipFile(path).use { archive ->
                    listOf(MAIN, HELPER).all { name ->
                        archive.getEntry("lib/arm64-v8a/$name")?.let {
                            !it.isDirectory && it.size > 0 && it.method == ZipEntry.STORED
                        } == true
                    }
                }
            }.getOrDefault(false)
        } ?: return false
        // JNI_OnLoad may have partially registered methods even if loading throws.
        // Do not attempt another archive, preload the helper, or retry in this process.
        loaded = runCatching { loadLibrary("$apk!/lib/arm64-v8a/$MAIN") }.isSuccess
        return loaded
    }

    companion object {
        val process = ModernWechatLibrary()
        const val MAIN = "libhyperpods_wechat_owned.so"
        const val HELPER = "libhpwc_shadowhook_nothing.so"
    }
}
