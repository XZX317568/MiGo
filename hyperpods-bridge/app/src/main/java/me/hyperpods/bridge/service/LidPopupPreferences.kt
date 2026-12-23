package me.hyperpods.bridge.service

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import me.hyperpods.bridge.ModuleContract

/** Phone-local choice, shared by the App, Settings Binder and Bluetooth's read-only provider. */
object LidPopupPreferences {
    const val FEATURE_ID = "lid_popup_enabled"
    /** Read-only compatibility alias; all new writes use FEATURE_ID. */
    const val LEGACY_FEATURE_ID = "custom_lid_popup"
    private const val FILE_NAME = "hyperpods_session"
    val uri: Uri get() = Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/$FEATURE_ID")

    internal fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean {
        val prefs = preferences(context)
        // An explicit new choice (including false) always wins over an old installation's key.
        // Legacy-only installations retain their choice until the first canonical write.
        return if (prefs.contains(FEATURE_ID)) prefs.getBoolean(FEATURE_ID, false)
            else prefs.getBoolean(LEGACY_FEATURE_ID, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(FEATURE_ID, enabled).remove(LEGACY_FEATURE_ID).apply()
        notifyChanged(context)
    }

    /** Both old and current Bluetooth processes must invalidate the same logical choice. */
    internal fun notifyChanged(context: Context) {
        context.contentResolver.notifyChange(uri, null)
        context.contentResolver.notifyChange(
            Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/$LEGACY_FEATURE_ID"), null)
    }
}
