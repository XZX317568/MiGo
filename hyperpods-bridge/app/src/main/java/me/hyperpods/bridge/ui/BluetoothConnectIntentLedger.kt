package me.hyperpods.bridge.ui

import android.content.SharedPreferences
import java.util.UUID

/**
 * Durable authority for one deferred, user-requested connection after Bluetooth permission.
 * A newer click replaces the older pending slot, matching MainActivity's replace-last-click rule.
 * Consumption clears the slot and stores its nonce in one synchronous commit before service/Binder effects.
 * App-private SharedPreferences survives Activity and app-process recreation; concurrent multi-process
 * writers are outside this ledger's contract.
 */
internal class BluetoothConnectIntentLedger(private val preferences: SharedPreferences) {
    fun issue(nonce: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(preferences) {
        if (!isUuid(nonce) || preferences.getString(KEY_LAST_SETTLED, null) == nonce) return@synchronized false
        preferences.edit()
            .putString(KEY_PENDING_NONCE, nonce)
            .putLong(KEY_PENDING_ISSUED_AT, nowMs)
            .commit()
    }

    /** Commit the consumed marker before the caller can start/bind the service or call Binder. */
    fun consume(nonce: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(preferences) {
        if (!isUuid(nonce) || preferences.getString(KEY_LAST_SETTLED, null) == nonce ||
            preferences.getString(KEY_PENDING_NONCE, null) != nonce) return@synchronized false
        val issuedAt = preferences.getLong(KEY_PENDING_ISSUED_AT, -1L)
        val fresh = issuedAt >= 0 && nowMs >= issuedAt && nowMs - issuedAt < MAX_AGE_MS
        val committed = preferences.edit()
            .remove(KEY_PENDING_NONCE)
            .remove(KEY_PENDING_ISSUED_AT)
            .putString(KEY_LAST_SETTLED, nonce)
            .commit()
        fresh && committed
    }

    /** Retire only this Activity's pending action; a stale Activity cannot erase a newer click. */
    fun retire(nonce: String): Boolean = synchronized(preferences) {
        if (!isUuid(nonce) || preferences.getString(KEY_PENDING_NONCE, null) != nonce) return@synchronized true
        preferences.edit()
            .remove(KEY_PENDING_NONCE)
            .remove(KEY_PENDING_ISSUED_AT)
            .putString(KEY_LAST_SETTLED, nonce)
            .commit()
    }

    private fun isUuid(value: String) = runCatching {
        UUID.fromString(value).toString().equals(value, ignoreCase = true)
    }.getOrDefault(false)

    companion object {
        const val KEY_PENDING_NONCE = "permission_connect_intent_pending_nonce"
        const val KEY_PENDING_ISSUED_AT = "permission_connect_intent_pending_at"
        const val KEY_LAST_SETTLED = "permission_connect_intent_last_settled_nonce"
        const val MAX_AGE_MS = 24L * 60 * 60 * 1_000
    }
}
