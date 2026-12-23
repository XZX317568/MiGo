package me.hyperpods.bridge.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/** One report endpoint for the real official-widget host. Grants no control-service access. */
class HostEvidenceProvider : ContentProvider() {
    override fun onCreate() = true
    @Suppress("DEPRECATION")
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method != "report_widget" || extras == null) return null
        val hostUid = me.hyperpods.bridge.SystemHostIdentity.uid(ctx, "com.miui.securitycenter")
        if (hostUid < 0 || Binder.getCallingUid() != hostUid) throw SecurityException("Host report refused")
        val wired = extras.get("wired") as? Boolean ?: return null
        val observed = extras.get("observed") as? Long ?: return null
        val module = extras.get(HostEvidenceReport.MODULE_VERSION) as? String ?: return null
        if (module != HostEvidenceReport.MODULE_IDENTITY) return null
        return Bundle().apply { putBoolean("stored", HostCapabilityEvidence.record(ctx,
            HostCapabilityEvidence.WIDGET, wired, observed)) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
