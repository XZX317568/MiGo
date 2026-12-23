package me.hyperpods.bridge.ui

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.service.ForegroundServiceHealth
import me.hyperpods.bridge.service.HostWiringHealth

internal enum class ReadinessItem {
    BACKGROUND_RESTRICTED, BATTERY_OPTIMIZATION, NOTIFICATIONS, BLUETOOTH,
    FOREGROUND_SERVICE, HOST_WIRING
}

/** null is missing evidence, never an invented success or failure. */
internal data class ReadinessFacts(
    val backgroundRestricted: Boolean?,
    val batteryUnrestricted: Boolean?,
    val notificationsEnabled: Boolean?,
    val bluetoothGranted: Boolean?,
    val foregroundServiceOk: Boolean? = null,
    val hostWiringDegraded: Boolean? = null,
    val hostOptional: Boolean = false
)

internal data class ReadinessSummary(
    val issues: List<ReadinessItem>,
    val unknowns: List<ReadinessItem> = emptyList(),
    val optional: List<ReadinessItem> = emptyList()
) {
    val ready: Boolean get() = issues.isEmpty() && unknowns.isEmpty()
}

/** Homepage and diagnostics use the same confirmed / issue / unknown / optional meaning. */
internal object DailyReadiness {
    fun evaluate(facts: ReadinessFacts): ReadinessSummary {
        val values = linkedMapOf(
            ReadinessItem.BACKGROUND_RESTRICTED to facts.backgroundRestricted?.not(),
            ReadinessItem.BATTERY_OPTIMIZATION to facts.batteryUnrestricted,
            ReadinessItem.NOTIFICATIONS to facts.notificationsEnabled,
            ReadinessItem.BLUETOOTH to facts.bluetoothGranted,
            ReadinessItem.FOREGROUND_SERVICE to facts.foregroundServiceOk
        )
        if (!facts.hostOptional) values[ReadinessItem.HOST_WIRING] = facts.hostWiringDegraded?.not()
        return ReadinessSummary(
            values.filterValues { it == false }.keys.toList(),
            values.filterValues { it == null }.keys.toList(),
            if (facts.hostOptional) listOf(ReadinessItem.HOST_WIRING) else emptyList()
        )
    }

    // Repainting a row must not multiply system-server reads. Invalidate on foreground return.
    private const val MEMO_MS = 2_000L
    private var memo: ReadinessFacts? = null
    private var memoAt = 0L

    fun shouldRecompute(lastComputedAtMs: Long, nowMs: Long): Boolean =
        lastComputedAtMs == 0L || nowMs < lastComputedAtMs || nowMs - lastComputedAtMs >= MEMO_MS

    fun facts(context: Context): ReadinessFacts {
        val now = SystemClock.elapsedRealtime()
        memo?.let { if (!shouldRecompute(memoAt, now)) return it }
        val host = runCatching { HostWiringStatus.state(context) }.getOrNull()
        return ReadinessFacts(
            backgroundRestricted = backgroundRestricted(context),
            batteryUnrestricted = batteryUnrestricted(context),
            notificationsEnabled = notificationsEnabled(context),
            bluetoothGranted = bluetoothGranted(context),
            foregroundServiceOk = foregroundServiceOk(context),
            hostWiringDegraded = when (host) {
                HostWiringHealth.State.DEGRADED -> true
                HostWiringHealth.State.OK -> false
                else -> null
            },
            hostOptional = host in setOf(HostWiringHealth.State.GATED, HostWiringHealth.State.PAUSED)
        ).also { memo = it; memoAt = now }
    }

    fun invalidate() { memo = null; memoAt = 0L }

    fun describe(context: Context): CharSequence {
        val summary = evaluate(facts(context))
        if (summary.ready) return context.getString(R.string.daily_ready)
        if (summary.issues.isEmpty()) return context.getString(R.string.daily_unverified, summary.unknowns.size)
        val names = summary.issues.joinToString(context.getString(R.string.daily_issue_separator)) {
            context.getString(itemName(it))
        }
        return context.getString(R.string.daily_issues, summary.issues.size, names)
    }

    private fun itemName(item: ReadinessItem): Int = when (item) {
        ReadinessItem.BACKGROUND_RESTRICTED -> R.string.daily_item_background
        ReadinessItem.BATTERY_OPTIMIZATION -> R.string.daily_item_battery
        ReadinessItem.NOTIFICATIONS -> R.string.daily_item_notifications
        ReadinessItem.BLUETOOTH -> R.string.daily_item_bluetooth
        ReadinessItem.FOREGROUND_SERVICE -> R.string.daily_item_foreground_service
        ReadinessItem.HOST_WIRING -> R.string.daily_item_host_wiring
    }

    private fun backgroundRestricted(context: Context): Boolean? = runCatching {
        context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
    }.getOrNull()

    private fun batteryUnrestricted(context: Context): Boolean? = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrNull()

    private fun notificationsEnabled(context: Context): Boolean? = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return@runCatching null
        if (!nm.areNotificationsEnabled()) return@runCatching false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@runCatching true
        val channels = listOf(AirPodsControlService.FOREGROUND_CHANNEL_ID, AirPodsControlService.LOW_BATTERY_CHANNEL_ID)
            .map { nm.getNotificationChannel(it) }
        when {
            channels.any { it?.importance == NotificationManager.IMPORTANCE_NONE } -> false
            channels.any { it == null } -> null
            else -> true
        }
    }.getOrNull()

    private fun foregroundServiceOk(context: Context): Boolean? = runCatching {
        val prefs = context.getSharedPreferences(ForegroundServiceHealth.PREFS_NAME, Context.MODE_PRIVATE)
        val success = prefs.getLong(ForegroundServiceHealth.KEY_OK_AT, 0L)
        val healthy = ForegroundServiceHealth.isHealthy(
            lastFailureAtMs = prefs.getLong(ForegroundServiceHealth.KEY_FAILED_AT, 0L),
            lastSuccessAtMs = success, nowMs = System.currentTimeMillis()
        )
        when {
            !healthy -> false
            success > 0 && HpControlBus.read<Boolean?>(null) { it.isBridgeStarted } == true -> true
            else -> null
        }
    }.getOrNull()

    private fun bluetoothGranted(context: Context): Boolean? = runCatching {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(
            android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN
        ) else listOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }.getOrNull()
}
