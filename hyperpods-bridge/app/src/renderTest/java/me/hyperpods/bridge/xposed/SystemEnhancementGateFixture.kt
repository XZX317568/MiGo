package me.hyperpods.bridge.xposed

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import me.hyperpods.bridge.ModuleContract
import org.robolectric.shadows.ShadowContentResolver

/** Explicit authenticated-state fixture, independent of device leases and entitlement. */
internal object SystemEnhancementGateFixture {
    @Volatile private var paused: Boolean? = null

    fun enable(context: Context) {
        paused = false
        val provider = Provider().apply {
            attachInfo(context.applicationContext ?: context, ProviderInfo().apply {
                authority = ModuleContract.VENDOR_AUTHORITY
            })
        }
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        SystemEnhancementGate.install(context)
        setPaused(false)
    }

    /** Inject the authenticated result and invalidate reads begun before this fixture change. */
    fun setPaused(value: Boolean?) {
        paused = value
        val state = SystemEnhancementGate::class.java.getDeclaredField("state")
            .apply { isAccessible = true }.get(SystemEnhancementGate) as EnhancementGateState
        state.acceptUserState(value ?: true)
        if (value == null) state.acceptRead(state.beginRead(), null)
    }

    // Long replay clock jumps trigger the real gate's 60-second provider refresh.
    // Answer only this setting so unrelated entitlement fixtures keep their own state.
    private class Provider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            if (uri.authority != ModuleContract.VENDOR_AUTHORITY ||
                uri.pathSegments != listOf(ModuleContract.ENHANCEMENTS_PAUSED_KEY)) return null
            val value = paused ?: return null
            return MatrixCursor(arrayOf("value")).apply { addRow(arrayOf(value.toString())) }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
            selectionArgs: Array<out String>?) = 0
    }
}
