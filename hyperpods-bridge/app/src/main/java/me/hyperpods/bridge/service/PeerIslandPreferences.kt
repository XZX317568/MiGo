package me.hyperpods.bridge.service

import android.content.Context
import android.net.Uri
import me.hyperpods.bridge.ModuleContract

/** Controls only the peer-occupancy/switch-back island, never routing or the battery island. */
object PeerIslandPreferences {
    const val FEATURE_ID = "peer_island_enabled"
    val uri: Uri get() = Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/$FEATURE_ID")

    fun enabled(context: Context): Boolean =
        LidPopupPreferences.preferences(context).getBoolean(FEATURE_ID, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        LidPopupPreferences.preferences(context).edit().putBoolean(FEATURE_ID, enabled).apply()
        context.contentResolver.notifyChange(uri, null)
    }
}
