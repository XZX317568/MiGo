package me.hyperpods.bridge.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.CaseBatteryState
import me.hyperpods.bridge.ui.MainActivity

/** Owns only notification 45. All events arrive on the existing service main-thread queue. */
internal class CaseBatteryReminder(private val context: Context, private val handler: Handler) {
    private var closed = false
    private var systemAddress: String? = null
    private val preferences = CaseBatteryAlertPreferences.preferences(context)
    private val alert = CaseBatteryAlert(
        wasNotified = { CaseBatteryAlertPreferences.wasNotified(context, it) },
        setNotified = { address, notified -> CaseBatteryAlertPreferences.setNotified(context, address, notified) },
        notify = { postNotification() },
        cancel = { runCatching { manager()?.cancel(NOTIFICATION_ID) } }
    )
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == CaseBatteryAlertPreferences.KEY_ENABLED) {
            val enabled = CaseBatteryAlertPreferences.enabled(context)
            handler.post {
                if (!closed && !enabled) alert.onDisabled()
            }
        }
    }

    init {
        // Clear an orphan from an ungraceful previous service death, without rearming its cycle.
        alert.onDisabled()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    fun onBackendState(state: CaseBatteryState) {
        if (closed) return
        val observation = state.observation
        if (state.systemLinkUp) {
            // Standby deliberately has no live control address. Keep the last physical target.
            systemAddress = state.deviceAddress.ifBlank { observation?.deviceAddress ?: systemAddress.orEmpty() }.ifBlank { null }
        } else {
            // false is also the backend's initial/unknown default. Only a known up -> down
            // transition is evidence of loss; the protected ACL receiver handles direct loss.
            systemAddress?.let { onDisconnected(it) }
            systemAddress = null
        }
        alert.onObservation(observation, CaseBatteryAlertPreferences.enabled(context), SystemClock.elapsedRealtime())
    }

    fun onDisconnected(address: String) {
        if (!closed) alert.onDisconnected(address, SystemClock.elapsedRealtime())
    }

    /** A control target/session change withdraws presentation without rearming the saved cycle. */
    fun withdraw() {
        if (!closed) alert.onDisabled()
        systemAddress = null
    }

    fun close() {
        closed = true
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        alert.onDisabled()
    }

    private fun manager(): NotificationManager? = context.getSystemService(NotificationManager::class.java)

    private fun postNotification(): Boolean {
        return try {
            val nm = manager() ?: return false
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID,
                context.getString(R.string.notification_channel_battery), NotificationManager.IMPORTANCE_LOW))
            if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(context.getString(R.string.notification_case_low_battery_title))
                .setContentText(context.getString(R.string.notification_case_low_battery_text))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_ID, Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
            true
        } catch (error: RuntimeException) {
            Log.w("HyperPods/CaseBattery", "Unable to post low battery reminder", error)
            false
        }
    }

    companion object {
        internal const val NOTIFICATION_ID = 45
        internal const val CHANNEL_ID = "hyperpods_battery"
    }
}
