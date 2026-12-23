package me.hyperpods.bridge.service

import me.hyperpods.bridge.BuildConfig

/** The report identifies the code actually loaded in the host, which may predate the App. */
internal object HostEvidenceReport {
    const val MODULE_VERSION = "module_version"
    // Release upgrades may keep versionName while versionCode advances.
    const val MODULE_IDENTITY = "${BuildConfig.VERSION_NAME}#${BuildConfig.VERSION_CODE}"

    fun encode(prefix: String, observed: Long, detail: String): String =
        "$prefix$observed@$MODULE_IDENTITY:$detail"

    fun observed(prefix: String, report: String?): Long? {
        val header = report?.takeIf { it.startsWith(prefix) }
            ?.removePrefix(prefix)?.substringBefore(':') ?: return null
        if (header.substringAfter('@', "") != MODULE_IDENTITY) return null
        return header.substringBefore('@').toLongOrNull()
    }
}
