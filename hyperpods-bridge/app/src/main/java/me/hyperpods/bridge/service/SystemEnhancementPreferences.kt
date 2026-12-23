package me.hyperpods.bridge.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import me.hyperpods.bridge.ModuleContract

/** Desired state only. Availability still requires actual host/session evidence. */
internal object SystemEnhancementPreferences {
    private const val PREFS = "hyperpods_session"
    private const val CHANGED_AT = "system_enhancements_changed_elapsed"
    private const val BOOT = "system_enhancements_changed_boot"
    private const val GENERATION = "system_enhancements_generation"
    fun paused(context: Context): Boolean = context.getSharedPreferences(PREFS, 0)
        .getBoolean(ModuleContract.ENHANCEMENTS_PAUSED_KEY, false)

    /** Persist with the preference, so old evidence stays invalid after interrupted cleanup. */
    fun generation(context: Context): Long = context.getSharedPreferences(PREFS, 0).getLong(GENERATION, 0L)

    fun changedAt(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS, 0)
        return if (prefs.getInt(BOOT, -1) == boot(context)) prefs.getLong(CHANGED_AT, 0L) else 0L
    }

    /** No shell, host reload, Bluetooth toggle or feature-preference writes. */
    fun setPaused(context: Context, paused: Boolean): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, 0)
        synchronized(prefs) {
            val previousPaused = this.paused(app)
            if (previousPaused == paused) return true
            return HostEvidenceWrites.changingPreferences {
                val keys = setOf(ModuleContract.ENHANCEMENTS_PAUSED_KEY, GENERATION, CHANGED_AT, BOOT)
                val previous = prefs.all.filterKeys { it in keys }
                if (!prefs.edit()
                    .putBoolean(ModuleContract.ENHANCEMENTS_PAUSED_KEY, paused)
                    .putLong(GENERATION, generation(app) + 1L)
                    .putLong(CHANGED_AT, SystemClock.elapsedRealtime()).putInt(BOOT, boot(app)).commit()) {
                    // commit() changes memory before disk. Restore only this operation's keys,
                    // including evidence generation, so a failed click can be retried normally.
                    prefs.edit().apply {
                        keys.forEach { key ->
                            when (val value = previous[key]) {
                                is Boolean -> putBoolean(key, value)
                                is Long -> putLong(key, value)
                                is Int -> putInt(key, value)
                                else -> remove(key)
                            }
                        }
                    }.commit()
                    publish(app, previousPaused)
                    false
                } else {
                    HostCapabilityEvidence.invalidate(app)
                    publish(app, paused)
                    true
                }
            }
        }
    }

    private fun publish(app: Context, paused: Boolean) {
        // Sender is the module. Hosts require its signature permission on their receivers.
        ModuleContract.INJECTION_HOSTS.forEach { host ->
            runCatching { app.sendBroadcast(Intent(ModuleContract.ENHANCEMENTS_ACTION).setPackage(host)
                .putExtra(ModuleContract.EXTRA_PAUSED, paused)) }
        }
        runCatching { app.contentResolver.notifyChange(Uri.parse(
            "content://${ModuleContract.VENDOR_AUTHORITY}/${ModuleContract.ENHANCEMENTS_PAUSED_KEY}"), null) }
    }

    private fun boot(context: Context): Int = android.provider.Settings.Global.getInt(
        context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
}
