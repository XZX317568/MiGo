package me.hyperpods.bridge.ui

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.service.ForegroundServiceHealth
import me.hyperpods.bridge.service.HostWiringHealth
import me.hyperpods.bridge.service.OfficialWidgetPatcher
import java.util.concurrent.Executors

internal enum class DiagnosticLevel { OK, ISSUE, UNKNOWN, OPTIONAL }
internal enum class DiagnosticAction { NONE, BLUETOOTH, RECONNECT, BACKGROUND, AUTOSTART, NOTIFICATIONS, SYSTEM_SETTINGS, ENHANCEMENTS, CHECK_WIDGET }
internal enum class DiagnosticKind { BLUETOOTH, CONNECTION, BACKGROUND, AUTOSTART, NOTIFICATIONS, SERVICE, HOST, WIDGET }
internal data class DiagnosticItem(
    val kind: DiagnosticKind, val title: Int, val level: DiagnosticLevel, val detail: Int,
    val action: DiagnosticAction = DiagnosticAction.NONE, val extra: String? = null
)
internal data class DiagnosticReport(
    val items: List<DiagnosticItem> = emptyList(), val busy: Boolean = false,
    val repairing: Boolean = false, val notice: String? = null
) {
    val scanned get() = items.isNotEmpty()
    val issueCount get() = items.count { it.level == DiagnosticLevel.ISSUE }
    val unknownCount get() = items.count { it.level == DiagnosticLevel.UNKNOWN }
    val reconnectNeeded get() = items.any {
        it.level == DiagnosticLevel.ISSUE && it.action == DiagnosticAction.RECONNECT
    }
    val widgetRepairNeeded get() = items.any { it.kind == DiagnosticKind.WIDGET && it.level == DiagnosticLevel.ISSUE }
    val canRepair get() = !busy && (reconnectNeeded || widgetRepairNeeded)
    /** Items that need user action or repair and explain any point deduction. */
    val missingItems: List<DiagnosticItem> get() = items
        .filter { penaltyFor(it) > 0 }
        .sortedWith(compareBy<DiagnosticItem> { if (it.level == DiagnosticLevel.ISSUE) 0 else 1 }
            .thenByDescending { penaltyFor(it) })
    /** 0..100 health score after a scan; null before the first scan. */
    val score: Int? get() = if (!scanned) null else (100 - items.sumOf(::penaltyFor)).coerceIn(0, 100)

    companion object {
        internal fun penaltyFor(item: DiagnosticItem): Int = when (item.kind) {
            DiagnosticKind.BLUETOOTH -> when (item.level) {
                DiagnosticLevel.ISSUE -> 30
                DiagnosticLevel.UNKNOWN -> 10
                else -> 0
            }
            DiagnosticKind.CONNECTION -> when (item.level) {
                DiagnosticLevel.ISSUE -> 25
                DiagnosticLevel.UNKNOWN -> 15
                else -> 0
            }
            DiagnosticKind.BACKGROUND -> if (item.level == DiagnosticLevel.ISSUE) 15 else 0
            DiagnosticKind.NOTIFICATIONS -> if (item.level == DiagnosticLevel.ISSUE) 15 else 0
            DiagnosticKind.SERVICE -> if (item.level == DiagnosticLevel.ISSUE) 15 else 0
            DiagnosticKind.HOST -> if (item.level == DiagnosticLevel.ISSUE) 10 else 0
            DiagnosticKind.WIDGET -> if (item.level == DiagnosticLevel.ISSUE) 10 else 0
            DiagnosticKind.AUTOSTART -> 0
        }
    }
}

/** A read is evidence, an unavailable read is unknown. No scans change settings or request root. */
internal object DiagnosticReader {
    data class Observation(
        val started: Boolean? = null,
        val snapshot: ControlUiSnapshot? = null,
        val connected: Boolean? = null,
        val linkState: Int? = null,
        val atElapsedMs: Long = SystemClock.elapsedRealtime(),
        val source: IAirPodsControl? = null
    ) {
        // Reject an owner retired while this sample waited for the main thread. A snapshot
        // already expired at capture was unknown to begin with and needs no retry loop.
        fun needsNewConnection(now: Long): Boolean = source !== HpControlBus.api ||
            now < atElapsedMs || now - atElapsedMs > 15_000L ||
            (DiagnosticSupportReader.isFresh(snapshot, atElapsedMs) && !DiagnosticSupportReader.isFresh(snapshot, now))
    }

    /** A report owns one observation; passive painting may reuse its accepted frame. */
    fun observe(usePresentation: Boolean = false): Observation {
        val owner = HpControlBus.api ?: return Observation()
        // The ordinary scan must not lazily start the backend (or request root).
        val started = runCatching { owner.isBridgeStarted }.getOrNull()
        if (started != true) return Observation(started = started.takeIf { HpControlBus.api === owner }, source = owner)
        val frame = if (usePresentation) HpControlBus.presentationSnapshot(owner) else null
        val snapshot = frame ?: runCatching { owner.uiSnapshot?.let(ControlUiSnapshotCodec::decode) }.getOrNull()
        val now = SystemClock.elapsedRealtime()
        val fresh = snapshot?.takeIf { DiagnosticSupportReader.isFresh(it, now) }
        // Missing legacy snapshots retain the original getters. An expired snapshot stays unknown.
        val connected = if (snapshot != null) fresh?.connected else runCatching { owner.isConnected }.getOrNull()
        val linkState = if (snapshot != null) fresh?.linkState else runCatching { owner.linkState }.getOrNull()
        return if (HpControlBus.api === owner) Observation(started, snapshot, connected, linkState, now, owner)
            else Observation(atElapsedMs = now)
    }

    fun connection(observation: Observation = observe(), bluetoothOff: Boolean = false): DiagnosticItem {
        val snapshot = observation.snapshot?.takeIf { DiagnosticSupportReader.isFresh(it, observation.atElapsedMs) }
        val connected = observation.connected
        val standby = observation.started == true && observation.linkState == 1
        return when {
            !bluetoothOff && connected == true -> DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title,
                DiagnosticLevel.OK, R.string.diag_connected)
            snapshot?.intValues?.get("identity_result") == AirPodsResult.ERR_UNSUPPORTED ->
                DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title,
                    DiagnosticLevel.ISSUE, R.string.paired_airpods_unsupported, DiagnosticAction.RECONNECT)
            !bluetoothOff && standby -> DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title,
                DiagnosticLevel.OK, R.string.diag_standby)
            bluetoothOff || (connected == false && observation.linkState == 2) -> DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title,
                DiagnosticLevel.ISSUE, R.string.diag_disconnected, DiagnosticAction.RECONNECT)
            else -> DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title,
                DiagnosticLevel.UNKNOWN, R.string.diag_link_unknown, DiagnosticAction.RECONNECT)
        }
    }

    data class Bluetooth(val granted: Boolean?, val power: Int?, val scanGranted: Boolean? = null) {
        val off get() = power == BluetoothAdapter.STATE_OFF
        val on get() = power == BluetoothAdapter.STATE_ON
        val stable get() = granted == false || on || off
        val detail get() = when {
            granted == false -> R.string.diag_bluetooth_permission
            off -> R.string.diag_bluetooth_off
            on && scanGranted == false -> R.string.diag_bluetooth_scan_limited
            on -> R.string.diag_bluetooth_ok
            else -> R.string.diag_read_unknown
        }
    }

    fun bluetooth(context: Context): Bluetooth {
        val granted = runCatching { me.hyperpods.bridge.protocol.BluetoothConnectAccess.granted(context) }.getOrNull()
        val scan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrNull() else null
        val state = if (granted == true) runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.state
        }.getOrNull() else null
        return Bluetooth(granted, state, scan)
    }

    fun bluetoothItem(access: Bluetooth) = DiagnosticItem(DiagnosticKind.BLUETOOTH,
        R.string.diag_bluetooth_title, when {
            access.granted == false || access.off || (access.on && access.scanGranted == false) -> DiagnosticLevel.ISSUE
            access.on -> DiagnosticLevel.OK
            else -> DiagnosticLevel.UNKNOWN
        }, access.detail, if (access.on && access.scanGranted != false) DiagnosticAction.NONE else DiagnosticAction.BLUETOOTH)

    fun read(context: Context, observation: Observation = observe(),
        access: Bluetooth = bluetooth(context)): List<DiagnosticItem> = buildList {
        add(bluetoothItem(access))
        add(connection(observation, access.off))
        val restricted = runCatching { context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted }.getOrNull()
        val unrestricted = runCatching { context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
        val background = when {
            restricted == true || unrestricted == false -> DiagnosticLevel.ISSUE
            restricted == false && unrestricted == true -> DiagnosticLevel.OK
            else -> DiagnosticLevel.UNKNOWN
        }
        add(DiagnosticItem(DiagnosticKind.BACKGROUND, R.string.row_background_unrestricted, background,
            when (background) {
                DiagnosticLevel.OK -> R.string.diag_background_ok
                DiagnosticLevel.ISSUE -> R.string.diag_background_issue
                else -> R.string.diag_read_unknown
            }, if (background == DiagnosticLevel.OK) DiagnosticAction.NONE else DiagnosticAction.BACKGROUND))
        // HyperOS does not expose a dependable public read API for its autostart permission.
        add(DiagnosticItem(DiagnosticKind.AUTOSTART, R.string.row_autostart, DiagnosticLevel.UNKNOWN,
            R.string.diag_autostart_unknown, DiagnosticAction.AUTOSTART))
        val notifications = runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return@runCatching null
            if (!nm.areNotificationsEnabled()) return@runCatching false
            val channels = listOf(AirPodsControlService.FOREGROUND_CHANNEL_ID, AirPodsControlService.LOW_BATTERY_CHANNEL_ID)
                .map { nm.getNotificationChannel(it) }
            when {
                channels.any { it?.importance == NotificationManager.IMPORTANCE_NONE } -> false
                channels.any { it == null } -> null
                else -> true
            }
        }.getOrNull()
        add(DiagnosticItem(DiagnosticKind.NOTIFICATIONS, R.string.row_notifications,
            level(notifications), when (notifications) {
                true -> R.string.diag_notifications_ok
                false -> R.string.diag_notifications_issue
                null -> R.string.diag_notifications_unknown
            }, if (notifications == true) DiagnosticAction.NONE else DiagnosticAction.NOTIFICATIONS))
        add(service(context, observation))
        val host = runCatching { HostWiringStatus.state(context) }.getOrNull()
        val presentation = runCatching { HostWiringStatus.presentation(context) }.getOrNull()
        add(DiagnosticItem(DiagnosticKind.HOST, R.string.row_host_wiring, when {
            presentation?.tone == StatusTone.ATTENTION -> DiagnosticLevel.ISSUE
            host == HostWiringHealth.State.OK -> DiagnosticLevel.OK
            host in setOf(HostWiringHealth.State.GATED, HostWiringHealth.State.PAUSED) -> DiagnosticLevel.OPTIONAL
            else -> DiagnosticLevel.UNKNOWN
        }, R.string.diag_read_unknown, when (host) {
            HostWiringHealth.State.OK -> DiagnosticAction.NONE
            HostWiringHealth.State.GATED, HostWiringHealth.State.PAUSED -> DiagnosticAction.ENHANCEMENTS
            else -> DiagnosticAction.SYSTEM_SETTINGS
        }, presentation?.text?.toString()))
    }

    fun service(context: Context, observation: Observation? = null): DiagnosticItem {
        val service = runCatching {
            val prefs = context.getSharedPreferences(ForegroundServiceHealth.PREFS_NAME, Context.MODE_PRIVATE)
            val success = prefs.getLong(ForegroundServiceHealth.KEY_OK_AT, 0L)
            val failure = prefs.getLong(ForegroundServiceHealth.KEY_FAILED_AT, 0L)
            when {
                !ForegroundServiceHealth.isHealthy(failure, success, System.currentTimeMillis()) -> false
                success > 0 && (if (observation != null) observation.started
                    else HpControlBus.read<Boolean?>(null) { it.isBridgeStarted }) == true -> true
                else -> null
            }
        }.getOrNull()
        return DiagnosticItem(DiagnosticKind.SERVICE, R.string.diag_service_title, level(service),
            when (service) {
                true -> R.string.diag_service_ok
                false -> R.string.diag_service_issue
                null -> R.string.diag_read_unknown
            }, if (service == true) DiagnosticAction.NONE else DiagnosticAction.RECONNECT)
    }

    fun level(value: Boolean?): DiagnosticLevel = when (value) {
        true -> DiagnosticLevel.OK
        false -> DiagnosticLevel.ISSUE
        null -> DiagnosticLevel.UNKNOWN
    }

    fun widget(inspection: OfficialWidgetPatcher.Inspection?, english: Boolean = false): DiagnosticItem = DiagnosticItem(
        DiagnosticKind.WIDGET, R.string.diag_widget_title, when {
            inspection == null -> DiagnosticLevel.UNKNOWN
            inspection.repairable > 0 -> DiagnosticLevel.ISSUE
            inspection.unreadable > 0 -> DiagnosticLevel.UNKNOWN
            inspection.unsupported > 0 -> DiagnosticLevel.OPTIONAL
            inspection.current > 0 -> DiagnosticLevel.OK
            else -> DiagnosticLevel.OPTIONAL
        }, when {
            inspection == null -> R.string.diag_widget_unchecked
            inspection.unreadable > 0 -> R.string.diag_widget_unreadable
            inspection.repairable > 0 -> R.string.diag_widget_issue
            inspection.current > 0 -> R.string.diag_widget_ok
            inspection.unsupported > 0 -> R.string.diag_widget_unsupported
            else -> R.string.diag_widget_absent
        }, DiagnosticAction.CHECK_WIDGET, inspection?.summary(english)
    )
}

/** Keeps finite inspections alive across rotation, without keeping an Activity or a View. */
internal class DiagnosticsModel @JvmOverloads constructor(
    application: Application,
    private val inspectFiles: (Context) -> OfficialWidgetPatcher.Inspection = OfficialWidgetPatcher::inspect,
    private val repairFiles: (Context) -> OfficialWidgetPatcher.Result = OfficialWidgetPatcher::run
) : AndroidViewModel(application) {
    private val updates = MutableLiveData(DiagnosticReport())
    val state: LiveData<DiagnosticReport> = updates
    val report: DiagnosticReport get() = updates.value ?: DiagnosticReport()
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var widgetInspection: OfficialWidgetPatcher.Inspection? = null
    @Volatile private var cleared = false
    private var waitingForConnection = false
    private var connectionRefreshPending = false
    private var fullRefreshPending = false
    // A stopped, unfinished scan stays busy until a fresh read on resume. Its old callback
    // cannot clear that busy state, even if a new read has already been scheduled.
    @Volatile private var generation = 0L
    @Volatile private var active = true
    private var connectionDeadline = 0L
    private var stoppedConnectionFailure: String? = null
    // Keep a confirmed component result until a current readback is accepted once.
    private data class ActionResult(
        val notice: String? = null, val componentNotice: String? = null,
        val updateComponent: Boolean = false, val failed: Boolean = false
    )
    @Volatile private var pendingActionResult: ActionResult? = null
    // Independent component state survives passive reads and is shown on the widget row.
    private var componentFailure: String? = null
    private var widgetRepairAfterConnection = false
    private var connectionNotice: String? = null
    // The Activity may use a different locale from Application. Keep only its configuration,
    // never the Activity, across an asynchronous timeout or rotation.
    private var noticeLocales: android.os.LocaleList? = null
    fun useNoticeLocales(locales: android.os.LocaleList) { noticeLocales = locales }
    private fun noticeString(id: Int): String {
        val app = getApplication<Application>()
        val locales = noticeLocales ?: return app.getString(id)
        if (locales == app.resources.configuration.locales) return app.getString(id)
        return app.createConfigurationContext(android.content.res.Configuration().apply {
            setLocales(locales)
        }).getString(id)
    }
    private val connectionRepairTimeout = Runnable {
        if (active && waitingForConnection && !cleared) {
            val ready = DiagnosticReader.connection(bluetoothOff = DiagnosticReader.bluetooth(getApplication()).off)
                .level == DiagnosticLevel.OK
            if (!ready) DiagnosticEventHistory.record(SupportEventKind.CONNECTION_TIMEOUT, SystemClock.elapsedRealtime())
            finishConnectionRepair(if (ready) null else noticeString(R.string.diag_connection_timeout))
        }
    }

    fun scan() {
        if (cleared || !active || waitingForConnection) return
        if (report.busy) fullRefreshPending = true else work(false)
    }

    fun resumeRefresh() {
        if (cleared) return
        val returning = !active
        active = true
        if (waitingForConnection) {
            val failure = stoppedConnectionFailure
            stoppedConnectionFailure = null
            if (failure != null) finishConnectionRepair(failure)
            else if (returning) main.postDelayed(connectionRepairTimeout,
                (connectionDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            return
        }
        when {
            returning && report.busy -> enqueueRead()
            report.busy -> fullRefreshPending = true
            report.scanned -> refreshExisting()
        }
    }

    fun stopRefresh() {
        active = false
        generation++
        fullRefreshPending = false
        connectionRefreshPending = false
        main.removeCallbacks(connectionRepairTimeout)
    }

    /** Every in-flight sample is already checked against the actual adapter at commit. */
    fun adapterChanged(access: DiagnosticReader.Bluetooth) {
        if (cleared || !active || !access.stable || report.busy || !report.scanned) return
        if (report.items.any { it.kind == DiagnosticKind.BLUETOOTH && it.detail != access.detail }) refreshExisting()
    }

    private fun refreshExisting() {
        updates.value = report.copy(busy = true)
        enqueueRead()
    }

    /** Called only after the separate read-only root confirmation. */
    fun inspectWidget() = work(false, componentAction = true) {
        widgetInspection = inspectFiles(getApplication())
        ActionResult(updateComponent = true)
    }

    /** Called only after confirmation of the desktop restart, never by scan(). */
    fun repairWidget() = repairWidget(false)

    private fun repairWidget(keepConnectionNotice: Boolean) =
        work(true, keepConnectionNotice, componentAction = true) {
        val context = getApplication<Application>()
        val before = inspectFiles(context)
        widgetInspection = before
        if (before.repairable == 0) return@work ActionResult(updateComponent = true)
        val result = repairFiles(context)
        widgetInspection = inspectFiles(context)
        val text = result.text(english = context.resources.configuration.locales[0].language != "zh")
        ActionResult(componentNotice = text.takeIf { !result.ok },
            updateComponent = true, failed = !result.ok)
    }

    /** Tracks the existing connection request, without owning transport or retaining an Activity. */
    fun beginConnectionRepair(repairWidgetAfter: Boolean = false): Boolean {
        if (report.busy || cleared || !active) return false
        DiagnosticEventHistory.record(SupportEventKind.CONNECTION_REQUESTED, SystemClock.elapsedRealtime())
        waitingForConnection = true
        widgetRepairAfterConnection = repairWidgetAfter
        connectionNotice = null
        pendingActionResult = null
        connectionDeadline = SystemClock.elapsedRealtime() + ConnectionRecovery.TIMEOUT_MS
        main.postDelayed(connectionRepairTimeout, ConnectionRecovery.TIMEOUT_MS)
        updates.value = report.copy(busy = true, repairing = true,
            notice = getApplication<Application>().getString(R.string.connection_connecting_detail))
        return true
    }

    /** Recovery signals arrive on every App refresh, including after rotation or returning to the page. */
    fun updateConnectionRepair(state: ConnectionRecovery.State) {
        if (cleared || !active) return
        if ((state == ConnectionRecovery.State.HIDDEN || state == ConnectionRecovery.State.STANDBY) &&
            (waitingForConnection || connectionNotice != null) && DiagnosticReader.bluetooth(getApplication()).off) return
        if (!waitingForConnection) {
            if (state == ConnectionRecovery.State.HIDDEN || state == ConnectionRecovery.State.STANDBY) {
                val previous = connectionNotice ?: return
                connectionNotice = null
                // Only remove the resolved connection warning, not a separate widget failure.
                val remaining = report.notice?.let {
                    if (it == previous) null else it.removePrefix("$previous\n")
                }
                updates.value = report.copy(notice = remaining)
            }
            return
        }
        when (state) {
            ConnectionRecovery.State.HIDDEN, ConnectionRecovery.State.STANDBY -> finishConnectionRepair(null)
            ConnectionRecovery.State.RETRY -> {
                DiagnosticEventHistory.record(SupportEventKind.CONNECTION_TIMEOUT, SystemClock.elapsedRealtime())
                finishConnectionRepair(noticeString(R.string.diag_connection_timeout))
            }
            ConnectionRecovery.State.PERMISSION -> {
                DiagnosticEventHistory.record(SupportEventKind.PERMISSION_REQUIRED, SystemClock.elapsedRealtime())
                finishConnectionRepair(getApplication<Application>().getString(R.string.connection_permission_detail))
            }
            ConnectionRecovery.State.UNSUPPORTED ->
                finishConnectionRepair(getApplication<Application>().getString(R.string.paired_airpods_unsupported))
            else -> Unit
        }
    }

    fun failConnectionRepair(notice: String) {
        if (cleared || !waitingForConnection) return
        if (active) finishConnectionRepair(notice) else stoppedConnectionFailure = notice
    }

    private fun finishConnectionRepair(notice: String?) {
        if (!waitingForConnection || cleared) return
        waitingForConnection = false
        main.removeCallbacks(connectionRepairTimeout)
        val repairWidgetNext = widgetRepairAfterConnection
        widgetRepairAfterConnection = false
        connectionNotice = notice
        // Keep busy through readback. Only this explicit request may carry a confirmed repair.
        if (repairWidgetNext) repairWidget(true) else work(true, true)
    }

    fun refreshConnection() {
        if (cleared || !active) return
        val current = report
        if (current.busy) {
            connectionRefreshPending = true
            return
        }
        if (!current.scanned) return
        val access = DiagnosticReader.bluetooth(getApplication())
        adapterChanged(access)
        if (report.busy) return
        val off = access.off || current.items.any { it.kind == DiagnosticKind.BLUETOOTH &&
            it.detail == R.string.diag_bluetooth_off }
        val next = withCurrentConnection(current.items, off, usePresentation = true)
        val after = DiagnosticReader.bluetooth(getApplication())
        if (after.stable && after != access) {
            if (current.items.any { it.kind == DiagnosticKind.BLUETOOTH }) refreshExisting()
            return
        }
        next.firstOrNull { it.kind == DiagnosticKind.CONNECTION }?.let(DiagnosticSupportReader::observeConnection)
        if (next != current.items) updates.value = current.copy(items = next)
    }

    private fun withCurrentConnection(items: List<DiagnosticItem>, off: Boolean,
        usePresentation: Boolean = false): List<DiagnosticItem> {
        val observation = DiagnosticReader.observe(usePresentation)
        val connection = DiagnosticReader.connection(observation, off)
        val service = DiagnosticReader.service(getApplication(), observation)
        return items.map {
            when (it.kind) {
                DiagnosticKind.CONNECTION -> connection
                DiagnosticKind.SERVICE -> service
                else -> it
            }
        }
    }

    private fun work(repairing: Boolean, keepConnectionNotice: Boolean = false,
        componentAction: Boolean = false, action: (() -> ActionResult)? = null) {
        if (cleared || !active || waitingForConnection || (!keepConnectionNotice && report.busy)) return
        if (!keepConnectionNotice) connectionNotice = null
        connectionRefreshPending = false
        updates.value = report.copy(busy = true, repairing = repairing, notice = connectionNotice)
        enqueueRead(action, componentAction)
    }

    private data class Sample(val access: DiagnosticReader.Bluetooth,
        val observation: DiagnosticReader.Observation, val items: List<DiagnosticItem>)

    private fun enqueueRead(action: (() -> ActionResult)? = null, componentAction: Boolean = false) {
        if (cleared || !active) return
        val ticket = generation
        val context = getApplication<Application>()
        executor.execute {
            if (action != null) {
                val result = runCatching(action)
                pendingActionResult = result.getOrElse {
                    val failure = context.getString(R.string.diag_scan_failed)
                    ActionResult(notice = failure.takeUnless { componentAction },
                        componentNotice = failure.takeIf { componentAction },
                        updateComponent = componentAction, failed = true)
                }
            }
            if (cleared || !active || ticket != generation) return@execute
            val sample = runCatching {
                val access = DiagnosticReader.bluetooth(context)
                val observation = DiagnosticReader.observe()
                val items = DiagnosticReader.read(context, observation, access) + DiagnosticReader.widget(
                    widgetInspection, context.resources.configuration.locales[0].language != "zh")
                Sample(access, observation, items)
            }
            // Preserve this result through stale or stopped frames without rerunning the action.
            val operation = pendingActionResult
            main.post {
                if (cleared || !active || ticket != generation) return@post
                val frame = sample.getOrNull()
                if (fullRefreshPending) {
                    fullRefreshPending = false
                    connectionRefreshPending = false
                    enqueueRead()
                    return@post
                }
                val current = DiagnosticReader.bluetooth(context)
                if (frame != null && current.stable && frame.access.stable && current != frame.access) {
                    connectionRefreshPending = false
                    enqueueRead()
                    return@post
                }
                // A missing or transitional worker reading must not create a retry loop. A
                // conclusive main-thread reading can replace that row and its dependent link.
                val resolved = frame != null && !frame.access.stable && current.stable
                val merge = connectionRefreshPending || frame?.observation?.needsNewConnection(
                    SystemClock.elapsedRealtime()) == true
                connectionRefreshPending = false
                val items = when {
                    frame == null -> emptyList()
                    resolved -> withCurrentConnection(frame.items.map {
                        if (it.kind == DiagnosticKind.BLUETOOTH) DiagnosticReader.bluetoothItem(current) else it
                    }, current.off)
                    merge -> withCurrentConnection(frame.items, frame.access.off)
                    else -> frame.items
                }
                val latest = if (merge || resolved) DiagnosticReader.bluetooth(context) else current
                if (frame != null && latest.stable && latest != (if (resolved) current else frame.access)) {
                    enqueueRead()
                    return@post
                }
                val permissionNotice = connectionNotice == context.getString(R.string.connection_permission_detail) ||
                    connectionNotice == context.getString(R.string.connect_permission_required)
                if ((latest.on && connectionNotice == context.getString(R.string.connect_bluetooth_off)) ||
                    (latest.granted == true && permissionNotice)) connectionNotice = null
                if (operation?.updateComponent == true) componentFailure = operation.componentNotice
                if (operation?.failed == true || sample.isFailure) {
                    DiagnosticEventHistory.record(SupportEventKind.CHECK_FAILED, SystemClock.elapsedRealtime())
                }
                val failure = operation?.notice ?: if (sample.isFailure) context.getString(R.string.diag_scan_failed) else null
                val notice = listOfNotNull(connectionNotice, failure).distinct().joinToString("\n").takeIf { it.isNotBlank() }
                val committedItems = if (componentFailure == null) items else items.map { item ->
                    if (item.kind == DiagnosticKind.WIDGET) item.copy(extra =
                        listOfNotNull(item.extra, componentFailure).joinToString("\n")) else item
                }
                committedItems.firstOrNull { it.kind == DiagnosticKind.CONNECTION }
                    ?.let(DiagnosticSupportReader::observeConnection)
                updates.value = DiagnosticReport(committedItems, notice = notice)
                // Consume only after this accepted readback has been published.
                if (operation != null && pendingActionResult === operation) pendingActionResult = null
            }
        }
    }
    override fun onCleared() {
        cleared = true
        stopRefresh()
        waitingForConnection = false
        connectionNotice = null
        main.removeCallbacksAndMessages(null)
        executor.shutdown() // An already-confirmed file repair must finish its recovery path.
    }
}
