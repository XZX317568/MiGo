package me.hyperpods.bridge.service

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import me.hyperpods.bridge.backend.ControlUiSnapshot

/** Separate, version-bound wiring observations. They never grant a device control lease. */
internal object HostCapabilityEvidence {
    const val SETTINGS = "native_settings"
    const val WIDGET = "official_widget"
    const val SETTINGS_PREFIX = "native_settings:"
    private const val PREFS = "hyperpods_host_capability_evidence"
    private val hosts = mapOf(SETTINGS to "com.android.settings", WIDGET to "com.miui.securitycenter")
    private val pausedIds = listOf("vendor_id", "precise_route", "multi_device", "local_address",
        "native_settings", "native_hub", "official_widget")

    fun settingsReport(observed: Long, detail: String): String =
        HostEvidenceReport.encode(SETTINGS_PREFIX, observed, detail)
    fun settingsObserved(detail: String?): Long? = HostEvidenceReport.observed(SETTINGS_PREFIX, detail)
    fun settingsDetail(detail: String?): String = detail.orEmpty().let {
        if (it.startsWith(SETTINGS_PREFIX)) it.removePrefix(SETTINGS_PREFIX).substringAfter(':', "") else it
    }

    fun record(context: Context, id: String, wired: Boolean, observed: Long): Boolean =
        record(context, id, wired, observed, null)

    fun recordSettings(context: Context, wired: Boolean, observed: Long, detail: String): Boolean =
        record(context, SETTINGS, wired, observed, detail)

    private fun record(context: Context, id: String, wired: Boolean, observed: Long, legacyDetail: String?): Boolean {
        val epoch = HostEvidenceWrites.begin()
        val generation = SystemEnhancementPreferences.generation(context)
        val changed = SystemEnhancementPreferences.changedAt(context)
        val paused = SystemEnhancementPreferences.paused(context)
        if (id !in hosts || !HostEvidencePolicy.accepts(observed, SystemClock.elapsedRealtime(),
                changed, paused)) return false
        val editor = context.getSharedPreferences(PREFS, 0).edit().putBoolean("${id}_wired", wired)
            .putLong("${id}_enhancement_generation", generation)
            .putLong("${id}_at", System.currentTimeMillis())
            .putString("${id}_fingerprint", Build.FINGERPRINT)
            .putString("${id}_module", HostEvidenceReport.MODULE_IDENTITY)
            .putLong("${id}_host", hostVersion(context, id))
        HostEvidenceTime.stamp(context, editor, "${id}_", observed)
        val legacy = legacyDetail?.let { legacyEditor(context, wired, it, generation, observed) }
        return HostEvidenceWrites.commit(epoch) {
            if (!HostEvidencePolicy.accepts(observed, SystemClock.elapsedRealtime(), changed, paused)) false
            else editor.commit() && (legacy?.commit() ?: true)
        }
    }

    /** Preserve old clients before the first pause; their untimestamped reports cannot restore it. */
    fun recordLegacy(context: Context, wired: Boolean, detail: String): Boolean {
        val epoch = HostEvidenceWrites.begin()
        val generation = SystemEnhancementPreferences.generation(context)
        if (SystemEnhancementPreferences.paused(context) ||
            SystemEnhancementPreferences.changedAt(context) > 0) return false
        val editor = legacyEditor(context, wired, detail, generation, SystemClock.elapsedRealtime())
        return HostEvidenceWrites.commit(epoch) { editor.commit() }
    }

    private fun legacyEditor(context: Context, wired: Boolean, detail: String, generation: Long, observed: Long) =
        context.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0).edit()
            .putBoolean(HostWiringHealth.KEY_WIRED, wired)
            .putLong(HostWiringHealth.KEY_ENHANCEMENT_GENERATION, generation)
            .putLong(HostWiringHealth.KEY_AT, System.currentTimeMillis())
            .putString(HostWiringHealth.KEY_DETAIL, HostWiringHealth.truncateDetail(detail))
            .putString(HostWiringHealth.KEY_FINGERPRINT, Build.FINGERPRINT.orEmpty())
            .putString(HostWiringHealth.KEY_MODULE, HostEvidenceReport.MODULE_IDENTITY)
            .putLong(HostWiringHealth.KEY_HOST_VERSION, hostVersion(context, SETTINGS))
            .also { HostEvidenceTime.stamp(context, it, "", observed) }

    /** Legacy health uses the same version boundary without granting runtime capability. */
    fun legacyVersionsMatch(context: Context, prefs: SharedPreferences): Boolean = versionsMatch(
        context, SETTINGS, prefs.getString(HostWiringHealth.KEY_MODULE, null),
        prefs.getLong(HostWiringHealth.KEY_HOST_VERSION, -1))

    private fun versionsMatch(context: Context, id: String, module: String?, host: Long): Boolean =
        module == HostEvidenceReport.MODULE_IDENTITY && host >= 0 && host == hostVersion(context, id)

    fun invalidate(context: Context) = HostEvidenceWrites.invalidate {
        context.getSharedPreferences(PREFS, 0).edit().clear().apply()
        // Legacy presentation must also stop displaying a previously green Settings report.
        context.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0).edit().clear().apply()
        NativeHubAvailability.clearStored(context)
    }

    fun state(context: Context, id: String): Int {
        if (id !in hosts) return 0
        val prefs = context.getSharedPreferences(PREFS, 0)
        val paused = SystemEnhancementPreferences.paused(context)
        val time = HostEvidenceTime.read(context, prefs, "${id}_") ?: return if (paused) 2 else 0
        return HostEvidencePolicy.state(time.observed, time.now,
            prefs.getBoolean("${id}_wired", false),
            prefs.getLong("${id}_enhancement_generation", 0L) == SystemEnhancementPreferences.generation(context) &&
                prefs.getString("${id}_fingerprint", "") == Build.FINGERPRINT &&
                versionsMatch(context, id, prefs.getString("${id}_module", null),
                    prefs.getLong("${id}_host", -1)) &&
                me.hyperpods.bridge.SystemHostIdentity.uid(context, hosts.getValue(id)) >= 0,
            paused)
    }

    fun append(context: Context, snapshot: ControlUiSnapshot): ControlUiSnapshot {
        val paused = SystemEnhancementPreferences.paused(context)
        val ints = linkedMapOf<String, Int>()
        val texts = linkedMapOf<String, String>()
        hosts.keys.forEach { id ->
            val value = state(context, id)
            ints["runtime_${id}_state"] = value
            texts["runtime_${id}_reason"] = when {
                paused -> "system_enhancements_paused"
                value == 1 -> "host_wiring_observed"
                value == 2 -> "host_wiring_unavailable"
                else -> "host_unconfirmed"
            }
        }
        if (paused) pausedIds.forEach { id ->
            ints["runtime_${id}_state"] = 2
            texts["runtime_${id}_reason"] = "system_enhancements_paused"
        }
        return snapshot.withValues(intValues = ints, textValues = texts,
            booleanValues = mapOf("system_enhancements_paused" to paused))
    }

    @Suppress("DEPRECATION") private fun hostVersion(context: Context, id: String): Long = runCatching {
        val info = context.packageManager.getPackageInfo(hosts.getValue(id), 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }.getOrDefault(-1)
}
