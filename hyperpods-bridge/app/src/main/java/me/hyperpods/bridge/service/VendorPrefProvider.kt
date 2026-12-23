package me.hyperpods.bridge.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import me.hyperpods.bridge.ModuleContract

/**
 * **只读**、**只暴露白名单布尔值**的跨进程通道（2026-10-17 daily9，OI-K26）。
 *
 * 背景：`BluetoothHooks.readVendorPref()` 决定 Apple VendorID 伪装（多设备连接）是否开启。
 * 蓝牙进程（uid 1002）读不到 App 私有 prefs（`-rw-rw----` + SELinux），`XSharedPreferences`
 * 在这台 ROM/LSPosed 上实测也读不到 → 用户关掉开关也不生效。
 *
 * 为什么不是签名级权限：合法读取方是**蓝牙进程**，它拿不到本 App 的签名权限；而这条通道
 * 只回答"一个布尔偏好是什么"，不涉及任何设备数据，暴露它的代价可控（README 安全模型里写明）。
 * 真正的护栏是[ExposedPrefs]白名单 + 只读（写入方法直接抛异常）。
 *
 * 2026-10-25 阶段 2C 起，白名单里还有授权布尔 `entitlement_system_enhancements`
 *（注入进程的兜底通道，主通道是 signature 权限广播）。它只回答"本机是否解锁
 * 系统增强"，不携带任何设备数据。
 */
class VendorPrefProvider : ContentProvider() {

    private var observedPrefs: android.content.SharedPreferences? = null
    // SharedPreferences keeps weak listeners; the provider owns this registration for its lifetime.
    private var preferenceListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == LidPopupPreferences.FEATURE_ID ||
                key == LidPopupPreferences.LEGACY_FEATURE_ID) {
                // Includes import/reset writers that do not call setEnabled directly.
                runCatching { LidPopupPreferences.notifyChanged(ctx) }
            }
            if (key == "vendor_id_spoof") runCatching {
                ctx.contentResolver.notifyChange(Uri.parse(
                    "content://${authorityFor(ctx.packageName)}/vendor_id_spoof"), null)
            }
        }
        observedPrefs = prefs
        preferenceListener = listener
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return true
    }

    override fun shutdown() {
        preferenceListener?.let { observedPrefs?.unregisterOnSharedPreferenceChangeListener(it) }
        preferenceListener = null
        observedPrefs = null
        super.shutdown()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val key = uri.lastPathSegment ?: return null
        if (!ExposedPrefs.isExposed(key)) {
            Log.w(TAG, "refused non-whitelisted key=$key")
            return null
        }
        val ctx = context ?: return null
        val value = ExposedPrefs.value(ctx, key) ?: return null
        return MatrixCursor(arrayOf("value")).apply { addRow(arrayOf(if (value) "true" else "false")) }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/boolean"

    // 只读通道：写入一律拒绝（不留"看着能写、其实没人用"的口子）。
    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("VendorPrefProvider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("VendorPrefProvider is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("VendorPrefProvider is read-only")

    companion object {
        private const val TAG = "HyperPods/VendorPref"
        private const val PREFS_NAME = "hyperpods_session"

        /** 与 manifest 里的 `${applicationId}.vendor` 对应（debug 变体自动是 `.debug.vendor`）。 */
        fun authorityFor(pkg: String): String = "$pkg.vendor"
    }
}
