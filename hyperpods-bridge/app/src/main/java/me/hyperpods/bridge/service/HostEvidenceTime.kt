package me.hyperpods.bridge.service

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings

/** A persisted observation is current only on the boot whose elapsed clock measured it. */
internal object HostEvidenceTime {
    data class Reading(val observed: Long, val now: Long) {
        val age: Long get() = now - observed
    }

    fun stamp(context: Context, editor: SharedPreferences.Editor, prefix: String, observed: Long) {
        editor.putLong("${prefix}observation_elapsed", observed)
            .putInt("${prefix}observation_boot", boot(context))
    }

    fun read(context: Context, prefs: SharedPreferences, prefix: String): Reading? {
        val currentBoot = boot(context)
        if (currentBoot < 0 || prefs.getInt("${prefix}observation_boot", -1) != currentBoot) return null
        val observed = prefs.getLong("${prefix}observation_elapsed", 0L)
        val now = SystemClock.elapsedRealtime()
        if (observed <= 0L || now < observed) return null
        return Reading(observed, now)
    }

    private fun boot(context: Context): Int = Settings.Global.getInt(
        context.contentResolver, Settings.Global.BOOT_COUNT, -1)
}
