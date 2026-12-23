package me.hyperpods.bridge.ui

import android.content.Context
import android.os.Build
import android.os.SystemClock
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AirPodsModels

/** Passive snapshot consumer. No root discovery, transport start, scan or repair belongs here. */
internal object DiagnosticSupportReader {
    fun read(context: Context, items: List<DiagnosticItem>,
        observation: DiagnosticReader.Observation = DiagnosticReader.observe()): DiagnosticExportSnapshot {
        val started = observation.started
        val snapshot = observation.snapshot
        val now = observation.atElapsedMs
        val fresh = isFresh(snapshot, now)
        val off = items.any { it.kind == DiagnosticKind.BLUETOOTH && it.detail == R.string.diag_bluetooth_off }
        val connection = when {
            started == false -> SupportConnection.NOT_STARTED
            off -> SupportConnection.OFFLINE
            !fresh -> SupportConnection.UNKNOWN
            snapshot?.connected == true -> SupportConnection.CONTROL_READY
            snapshot?.linkState == 1 -> SupportConnection.SYSTEM_ONLY
            snapshot?.linkState == 2 -> SupportConnection.OFFLINE
            else -> SupportConnection.UNKNOWN
        }
        DiagnosticEventHistory.observe(connection, now)
        val model = DiagnosticExport.safeModel(snapshot?.textValues?.get(ControlUiSnapshot.MODEL_NUMBER).orEmpty())
        val capabilities = capabilities(snapshot, now).map { state ->
            if (off && (state.capability == SupportCapability.CONTROL || state.capability == SupportCapability.READBACK))
                SupportCapabilityState(state.capability, SupportAvailability.UNVERIFIED, SupportReason.CONTROL_DISCONNECTED)
            else state
        }
        return DiagnosticExportSnapshot(
            appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty(),
            phoneManufacturer = Build.MANUFACTURER, phoneModel = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE, androidApi = Build.VERSION.SDK_INT,
            systemBuild = Build.DISPLAY, securityPatch = Build.VERSION.SECURITY_PATCH,
            headphoneModel = model, modelAdapted = AirPodsModels.isKnown(model), connection = connection,
            capabilities = capabilities, checks = items.map(::safeCheck),
            events = DiagnosticEventHistory.snapshot(), capturedAtElapsedMs = now
        )
    }

    internal fun isFresh(snapshot: ControlUiSnapshot?, now: Long): Boolean =
        snapshot?.let { now >= it.capturedAtElapsedMs && now - it.capturedAtElapsedMs <= 15_000L } == true

    internal fun capabilities(snapshot: ControlUiSnapshot?, now: Long): List<SupportCapabilityState> {
        val fresh = isFresh(snapshot, now)
        return SupportCapability.entries.map { capability ->
            val key = "runtime_${capability.wireId}"
            SupportCapabilityState(capability,
                if (!fresh) SupportAvailability.UNVERIFIED else when (snapshot?.intValues?.get("${key}_state")) {
                    1 -> SupportAvailability.AVAILABLE
                    2 -> SupportAvailability.UNAVAILABLE
                    else -> SupportAvailability.UNVERIFIED
                },
                if (snapshot != null && !fresh) SupportReason.SNAPSHOT_EXPIRED
                else SupportReason.fromWire(snapshot?.textValues?.get("${key}_reason")))
        }
    }

    /** Neither item.extra nor report.notice is part of the export schema. */
    fun safeCheck(item: DiagnosticItem) = SupportCheck(item.kind, item.level, when (item.detail) {
        R.string.diag_bluetooth_permission -> SupportIssue.PERMISSION_REQUIRED
        R.string.diag_bluetooth_off -> SupportIssue.BLUETOOTH_OFF
        R.string.diag_disconnected -> SupportIssue.DISCONNECTED
        R.string.diag_background_issue -> SupportIssue.BACKGROUND_RESTRICTED
        R.string.diag_notifications_issue -> SupportIssue.NOTIFICATIONS_DISABLED
        R.string.diag_service_issue -> SupportIssue.SERVICE_START_FAILED
        R.string.diag_widget_issue -> SupportIssue.WIDGET_REPAIR_AVAILABLE
        else -> when {
            item.kind == DiagnosticKind.HOST && item.level == DiagnosticLevel.ISSUE -> SupportIssue.HOST_UNAVAILABLE
            item.level == DiagnosticLevel.UNKNOWN -> SupportIssue.NOT_READ
            else -> SupportIssue.NONE
        }
    })

    fun observeConnection(item: DiagnosticItem) {
        val connection = when (item.detail) {
            R.string.diag_connected -> SupportConnection.CONTROL_READY
            R.string.diag_standby -> SupportConnection.SYSTEM_ONLY
            R.string.diag_disconnected -> SupportConnection.OFFLINE
            else -> SupportConnection.UNKNOWN
        }
        DiagnosticEventHistory.observe(connection, SystemClock.elapsedRealtime())
    }
}
