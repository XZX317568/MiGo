package me.hyperpods.bridge.service

import android.content.Context
import android.os.Build
import android.os.SystemClock
import me.hyperpods.bridge.backend.ControlUiSnapshot

/** Evidence for the native card is separate from the Bluetooth and Settings hosts. */
internal object NativeHubAvailability {
    const val REPORT_PREFIX = "native_hub:"
    const val HOST = "com.milink.service"
    private const val PREFS = "hyperpods_native_hub_evidence"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    fun report(observed: Long, detail: String): String =
        HostEvidenceReport.encode(REPORT_PREFIX, observed, detail)
    fun reportObserved(detail: String?): Long? = HostEvidenceReport.observed(REPORT_PREFIX, detail)

    fun record(context: Context, wired: Boolean, observed: Long = 0L): Boolean {
        val epoch = HostEvidenceWrites.begin()
        val generation = SystemEnhancementPreferences.generation(context)
        val changed = SystemEnhancementPreferences.changedAt(context)
        val paused = SystemEnhancementPreferences.paused(context)
        if (!HostEvidencePolicy.accepts(observed, SystemClock.elapsedRealtime(), changed, paused)) return false
        val editor = context.getSharedPreferences(PREFS, 0).edit()
            .putBoolean("wired", wired).putLong("at", System.currentTimeMillis())
            .putLong("enhancement_generation", generation)
            .putString("fingerprint", Build.FINGERPRINT)
            .putString("module", HostEvidenceReport.MODULE_IDENTITY)
            .putLong("host_version", hostVersion(context))
        HostEvidenceTime.stamp(context, editor, "", observed)
        return HostEvidenceWrites.commit(epoch) {
            HostEvidencePolicy.accepts(observed, SystemClock.elapsedRealtime(), changed, paused) && editor.commit()
        }
    }

    fun invalidate(context: Context) = HostEvidenceWrites.invalidate { clearStored(context) }
    internal fun clearStored(context: Context) { context.getSharedPreferences(PREFS, 0).edit().clear().apply() }

    fun state(context: Context): Int {
        if (SystemEnhancementPreferences.paused(context)) return 2
        if (me.hyperpods.bridge.SystemHostIdentity.uid(context, HOST) < 0) return 0
        val prefs = context.getSharedPreferences(PREFS, 0)
        val time = HostEvidenceTime.read(context, prefs, "") ?: return 0
        val storedHostVersion = prefs.getLong("host_version", -1)
        return state(time.observed, time.now,
            prefs.getBoolean("wired", false),
            prefs.getLong("enhancement_generation", 0L) == SystemEnhancementPreferences.generation(context) &&
                prefs.getString("fingerprint", "") == Build.FINGERPRINT &&
                prefs.getString("module", "") == HostEvidenceReport.MODULE_IDENTITY &&
                storedHostVersion >= 0 && storedHostVersion == hostVersion(context))
    }

    internal fun state(at: Long, now: Long, wired: Boolean, versionsMatch: Boolean): Int = when {
        !versionsMatch || at <= 0 || now < at || now - at > MAX_AGE_MS -> 0
        wired -> 1
        else -> 2
    }

    fun append(context: Context, snapshot: ControlUiSnapshot): ControlUiSnapshot {
        val state = state(context)
        return snapshot.withValues(intValues = mapOf("runtime_native_hub_state" to state),
            textValues = mapOf("runtime_native_hub_reason" to if (SystemEnhancementPreferences.paused(context)) "system_enhancements_paused" else when (state) {
                1 -> "native_card_wiring_observed"
                2 -> "native_card_wiring_unavailable"
                else -> "host_unconfirmed"
            }))
    }

    @Suppress("DEPRECATION")
    private fun hostVersion(context: Context): Long = runCatching {
        val info = context.packageManager.getPackageInfo(HOST, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }.getOrDefault(-1)
}
