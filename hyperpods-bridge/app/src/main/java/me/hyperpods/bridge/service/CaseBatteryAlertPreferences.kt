package me.hyperpods.bridge.service

import android.content.Context
import android.content.SharedPreferences

/** Phone-local setting and per-device cycles. The control service exposes only this switch to Settings. */
object CaseBatteryAlertPreferences {
    const val FEATURE_ID = "case_low_battery_alert"
    internal const val FILE_NAME = "hyperpods_case_battery_alert"
    internal const val KEY_ENABLED = "enabled"
    private const val CYCLE_PREFIX = "notified:"

    internal fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = preferences(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    internal fun wasNotified(context: Context, address: String): Boolean =
        preferences(context).getBoolean(CYCLE_PREFIX + address, false)

    internal fun setNotified(context: Context, address: String, notified: Boolean): Boolean {
        val editor = preferences(context).edit()
        if (notified) editor.putBoolean(CYCLE_PREFIX + address, true) else editor.remove(CYCLE_PREFIX + address)
        // At most once per low/recovered cycle; survives a service/process restart.
        return editor.commit()
    }
}
