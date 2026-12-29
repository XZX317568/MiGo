package me.hyperpods.bridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Binder
import android.os.IBinder
import android.os.RemoteCallbackList
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.BridgeApp
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.CaseBatteryState
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ProtocolAirPodsBackend
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.BatteryPushPolicy
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.protocol.CustomLidPopupContract
import me.hyperpods.bridge.protocol.CustomLidPopupPolicy
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.protocol.OpeningProbeRequest
import me.hyperpods.bridge.protocol.LinkState
import me.hyperpods.bridge.protocol.BluetoothConnectAccess
import me.hyperpods.bridge.protocol.RetainedBatteryFeed
import me.hyperpods.bridge.protocol.WidgetChargeContract
import me.hyperpods.bridge.protocol.WidgetPatchSpec
import me.hyperpods.bridge.ui.MainActivity
import me.hyperpods.bridge.widget.BatterySnapshotStore
import me.hyperpods.bridge.head.HeadInteractionCoordinator
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.protocol.HeadTrackingState

/**
 * Single process owner of AirPods control surface (via [AirPodsBackend]).
 * System Settings / Xiaomi Bluetooth UI hooks bind over AIDL.
 *
 * Backend: [ProtocolAirPodsBackend] — standalone AACP stack vendored from LibrePods (GPL).
 * Does **not** require the LibrePods app.
 */
class AirPodsControlService : Service() {

    private val uiSurfaceLock = Any()
    private val selectionCommitLock = Any()
    private val selectionRequestGeneration = java.util.concurrent.atomic.AtomicLong()
    /** Protected by selectionCommitLock; a rejected request never owns the target. */
    private var committedSelectionGeneration = 0L
    private val callbacks = object : RemoteCallbackList<IAirPodsCallback>() {
        override fun onCallbackDied(callback: IAirPodsCallback, cookie: Any?) {
            val removed = synchronized(uiSurfaceLock) { uiSurfaceOwners.remove(callback.asBinder()) }
            if (removed) publishExternalUiVisibility()
        }
    }
    private val noiseIntentRegistry = NoiseIntentRegistry()
    private val uiSurfaceOwners = UiSurfaceOwners()
    private var headObservation: HeadTrackingState? = null
    private fun withHeadObservation(state: HeadTrackingState, action: () -> Unit) {
        headObservation = state
        try { action() } finally { headObservation = null }
    }

    private var headCoordinator: HeadInteractionCoordinator? = null
    @Volatile private var headState = android.os.Bundle()
    private val headRefreshQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val headStateRefresh = Runnable {
        headRefreshQueued.set(false)
        if (!destroyed) ensureHeadCoordinator().onBackendState()
    }

    /** Main-thread only; called after the existing backend has authenticated its first client. */
    private fun ensureHeadCoordinator(): HeadInteractionCoordinator {
        headCoordinator?.let { return it }
        return HeadInteractionCoordinator(this,
            state = { headObservation ?: withBackendSnapshot(HeadTrackingState()) { it.headTrackingState() } },
            tracking = { scope, enabled ->
                withBackendSnapshot(false) {
                    if (enabled) it.startHeadTracking(scope.address, scope.connection)
                    else { it.stopHeadTracking(scope.address, scope.connection); true }
                }
            },
            publish = { headState = android.os.Bundle(it) }
        ).also { headCoordinator = it }
    }

    private fun publishExternalUiVisibility() {
        runOnServiceWorker {
            if (destroyed) return@runOnServiceWorker
            withExistingBackend { backend ->
                if (destroyed) return@withExistingBackend
                val visible = synchronized(uiSurfaceLock) { uiSurfaceOwners.isVisible() }
                backend.notifyUiSurface(visible)
            }
        }
    }
    // Creating/binding the exported component and passive metadata transactions must not
    // start protocol work. An authenticated method that requires a backend realizes this lazy.
    private val stateChangeQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val startupStatePending = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var latestCaseState: CaseBatteryState? = null
    private val backendHolder = BackendLifecycleGate(
        create = { chooseBackend() },
        start = { owner ->
            owner.setHeadTrackingListener { sample ->
                stateHandler.post { if (!destroyed) headCoordinator?.onSample(sample) }
            }
            owner.setOnStateChanged {
                latestCaseState = CaseBatteryState.capture(owner)
                val disconnected = !owner.isConnected()
                if (disconnected) {
                    connectionEpoch.incrementAndGet()
                    // A fresh session must republish even if the numbers match the last one.
                    FastConnectBattery.forget()
                }
                if (!stateChangeQueued.compareAndSet(false, true)) return@setOnStateChanged
                // ProtocolSession.start() notifies synchronously while BackendLifecycleGate is
                // still finishing its lazy initialization. readState() cannot schedule a capture
                // yet, so release the coalescing flag here; otherwise every later state change
                // would be dropped forever (only the direct widget battery feed would keep working).
                if (!backendReadyForStateRead()) {
                    startupStatePending.set(true)
                    stateChangeQueued.set(false)
                    // Close the race with the first completed acquisition on another thread.
                    publishStartupStateIfReady()
                    return@setOnStateChanged
                }
                readState { backend ->
                    stateChangeQueued.set(false)
                    val caseState = latestCaseState ?: CaseBatteryState.capture(backend)
                    val frame = stateCapture.capture(backend)
                    val caseSupport = supportFor(frame.device)
                    val head = backend.headTrackingState()
                    postFrame(frame) {
                        withHeadObservation(head) { headCoordinator?.onBackendState(includeDiagnostics = false) }
                        deliverCaseBatteryState(frame.device, caseState, caseSupport)
                        stateHandler.removeCallbacks(modeTick)
                        modeTick.run()
                        publishState(frame, null)
                        armChargingTick(connected = frame.device.connected)
                    }
                }
            }
            owner.onStart()
            stateHandler.post { if (!destroyed) ensureHeadCoordinator().onBackendState(includeDiagnostics = false) }
        },
        stop = { owner ->
            owner.setOnStateChanged {}
            owner.setHeadTrackingListener(null)
            owner.onStop()
            peerIsland.clear()
        }
    )

    // Acquire only when the dispatched method needs a backend, then retain that lease until
    // the whole transaction returns. Passive metadata methods keep the cold backend cold.
    // Local Stub calls bypass onTransact and still acquire a method-scoped lease.
    private class BackendTransaction {
        var lease: BackendLifecycleGate.Lease<AirPodsBackend>? = null
    }
    private val transactionBackend = ThreadLocal<BackendTransaction>()
    private val stateReader = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HpServiceState").apply { isDaemon = true }
    }
    private val trustedRunLock = Any()

    private fun runOnServiceWorker(action: () -> Unit) {
        if (destroyed) return
        try {
            stateReader.execute {
                if (!destroyed) runCatching(action).onFailure { Log.w(TAG, "service worker task failed", it) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            if (!destroyed) throw e
        }
    }
    private val publicationOrder = me.hyperpods.bridge.backend.ControlSnapshotOrder()
    /** Backend initialization is still in progress during owner.onStart(); do not queue yet. */
    private fun backendReadyForStateRead(): Boolean = !destroyed && backendHolder.isInitialized()

    private fun publishStartupStateIfReady() {
        if (backendReadyForStateRead() && startupStatePending.compareAndSet(true, false)) dispatchState()
    }

    private fun readState(action: (AirPodsBackend) -> Unit) {
        if (destroyed || !backendHolder.isInitialized()) return
        try {
            stateReader.execute {
                if (!destroyed) withExistingBackend { backend ->
                    runCatching { action(backend) }.onFailure { Log.w(TAG, "state capture failed", it) }
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            if (!destroyed) throw e
        }
    }

    private fun postFrame(frame: ServiceStateCapture.Frame, publish: () -> Unit) {
        stateHandler.post {
            if (!destroyed && publicationOrder.accept(frame.device.version)) publish()
        }
    }

    private val stateCapture by lazy { ServiceStateCapture { modeState } }
    // Only a successful control transaction (or a same-process Stub call) arms sticky
    // recovery. Passive reads, exported start/bind and optional probes never arm it.
    private val restartState by lazy { getSharedPreferences("control_lifecycle", MODE_PRIVATE) }
    @Volatile private var trustedRun = false

    private fun acquireTrustedBackend() = backendHolder.acquire().also {
        publishStartupStateIfReady()
        if (!trustedRun) synchronized(trustedRunLock) {
            if (!destroyed && !trustedRun) {
                restartState.edit().putBoolean("active", true).apply()
                trustedRun = true
            }
        }
    }

    private inline fun <R> withBackend(action: (AirPodsBackend) -> R): R =
        transactionBackend.get().let { transaction ->
            if (transaction != null) {
                val lease = transaction.lease ?: acquireTrustedBackend().also { transaction.lease = it }
                action(lease.backend)
            } else acquireTrustedBackend().use { action(it.backend) }
        }

    /** Keep the backend lease through the write and its successful state publication. */
    private inline fun writeBackend(action: (AirPodsBackend) -> Int): Int = withBackend { backend ->
        val code = action(backend)
        if (code == AirPodsResult.OK) dispatchState()
        code
    }

    private inline fun withExistingBackend(action: (AirPodsBackend) -> Unit) {
        val lease = backendHolder.acquireExisting() ?: return
        lease.use { action(it.backend) }
    }

    private inline fun <R> withBackendSnapshot(fallback: R, action: (AirPodsBackend) -> R): R {
        val lease = backendHolder.acquireExisting() ?: return fallback
        return lease.use { action(it.backend) }
    }

    private inline fun withOptionalBackend(action: (AirPodsBackend) -> Unit) {
        val lease = backendHolder.tryAcquire() ?: return
        lease.use {
            publishStartupStateIfReady()
            action(it.backend)
        }
    }
    private var stateRequestReceiver: android.content.BroadcastReceiver? = null

    /**
     * 只服务本 App 的状态请求接收器（2026-10-20 审查 OI-K73）。
     *
     * 为什么要两个：合法发送方有两个且权限不同 —— 设置进程持有 BLUETOOTH_PRIVILEGED、
     * 本 App 不持有。详见 `onCreate` 里那段注释。这个用 `RECEIVER_NOT_EXPORTED` 注册，
     * 只接受同 uid 的广播，因此不需要（也不能）要求任何权限。
     */
    private var selfRequestReceiver: android.content.BroadcastReceiver? = null
    private var notificationStrengthReceiver: android.content.BroadcastReceiver? = null
    private var notificationStrengthAccepted: NotificationStrengthCommand.Accepted? = null
    private var screenStateReceiver: android.content.BroadcastReceiver? = null
    private var a2dpProbeReceiver: android.content.BroadcastReceiver? = null
    private var lidPopupReceiver: android.content.BroadcastReceiver? = null
    private var widgetPatchReceiver: android.content.BroadcastReceiver? = null
    @Volatile private var lastProbeRequestMs = 0L
    @Volatile private var lastLidPopupShownMs = 0L
    private val lidPopupLock = Any()
    private var shownLidPopupId: String? = null
    private var shownLidPopupSupport: DeviceSupportChannel.Token? = null
    private val cancelledLidPopups = linkedSetOf<String>()
    private val feedPublicationLock = Any()
    private var publishedBatterySupport: DeviceSupportChannel.Token? = null
    private var publishedBatteryAddress: String = ""
    /** 最近一次真实发布过的电量：探针让出会话后仍用它喂桌面，直到 TTL 或真实断连。 */
    @Volatile private var lastFeed: RetainedBatteryFeed? = null
    private val stateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val peerIsland: PeerIslandPublisher by lazy {
        PeerIslandPublisher(this, screenInteractive = ::screenInteractive) {
            withExistingBackend { backend ->
                if (!destroyed) { backend.refreshPeerCallState(); peerIsland.update(backend.uiSnapshot()) }
            }
        }
    }
    // System Settings taps can arrive 600–900 ms apart. An intermediate Transparency/Adaptive
    // command must never be written before the user's final 关闭 tap.
    //
    // 2026-10-15（用户反馈"切模式比以前慢"）：**孤立单点**不再等 1 秒 —— [NoiseModeScheduler.soloMs]
    // 只留 120ms 的宽限，够捕捉"紧接着又点了一下"，之后就走 [burstMs] 挤压。连点时的表现与
    // 之前完全一致（开头那一下仍然不写），所以 modefix1 治的"快速点模式耳机来回切"没有被放开。
    // quietMs 仍是 1200ms：它是"上一次写完→下一次能写"之间的冷却，与单点延迟不是同一件事。
    //
    // 2026-10-21：原来这里还传 debounceMs=1000L，但调度器里那条分支恒不可达（实际首击等的是
    // soloMs=120ms）。死参数已删 —— 别再"调它"来改节奏，改 soloMs/burstMs。
    private val modeScheduler = NoiseModeScheduler(
        soloMs = 120L,
        burstMs = 1000L,
        burstGapMs = 1500L,
        quietMs = 1200L,
        // A missing readback (or an uncertain partial write) must never fight a headset/peer
        // mode change. Only a fresh user action may send another listening-mode command.
        maxRetries = 0
    )
    @Volatile private var modeWriteResult: Int? = null
    @Volatile private var modeState = ServiceModeState()
    private var lastModeDiagnostic = ""
    @Volatile private var destroyed = false
    /** Only the final file write/withdrawal shares this lock; backend reads remain outside. */
    private val widgetSnapshotLock = Any()
    private var lastWidgetSnapshotKey: String? = null
    private var lastWidgetSnapshotWriteMs = 0L
    @Volatile private var foregroundStarted = false
    @Volatile private var lastScreenWakeRefreshMs = 0L
    /** Backend reads and shutdown stay outside this final notification commit barrier. */
    private val notificationPublicationLock = Any()
    /** 上一次发出去的通知的可见签名（渲染器产出）。内容固定后它只剩「文案 + 点击落点」。 */
    private var lastNotificationSignature: List<String>? = null
    @Volatile private var lastAppStateSignature: String? = null
    @Volatile private var lastChargingStateSignature: String? = null
    private val widgetChargeGate = me.hyperpods.bridge.protocol.WidgetChargePublishGate()
    private data class ModeRequestScope(val session: Long, val address: String, val epoch: Long)
    private var scheduledModeScope: ModeRequestScope? = null
    @Volatile private var pendingModeIntentToken: String? = null
    @Volatile private var scheduledModeIntentToken: String? = null
    /**
     * 通知上要写「正在…」/「失败」的时间窗。用户点了通知上的动作之后，链路要几百毫秒
     * （模式切换还要等 4 秒超时才判失败），这段时间通知文案必须跟着动，否则就是"点了没反应"。
     */
    @Volatile private var connectingUntilMs = 0L
/** 上次写「正在连接…」的时刻：5 分钟内只提示一次，避免自动恢复把它刷成随机岛提示。 */
@Volatile private var lastConnectNoticeAtMs = 0L
    /** 低电量提醒的已提示耳机、档位和文案。 */
    private var lowBatteryShown: Set<Int> = emptySet()
    /** Last delivered 20 / 10 / 5 percent tier per bud; persisted beside the membership set. */
    private var lowBatteryThresholds: Map<Int, Int> = emptyMap()
    /** 这一刻该显示通知的耳机（充电中/读数未知只是不显示，不抹掉 [lowBatteryShown]）。 */
    private var lowBatteryVisible: Set<Int> = emptySet()
    private var lowBatteryEpoch = -1L
    private var lowBatteryAddress: String? = null
    private data class RestoredLowBatteryMemory(
        val address: String,
        val notified: Set<Int>,
        val thresholds: Map<Int, Int>,
        val notifiedAtMs: Long
    )
    private var restoredLowBatteryMemory: RestoredLowBatteryMemory? = null
    private var lastLowBatteryText: String? = null
    private var caseBatteryReminder: CaseBatteryReminder? = null
    private var caseReminderScope: Pair<String, Long>? = null
    private var caseDisconnectReceiver: android.content.BroadcastReceiver? = null
    private val connectionEpoch = java.util.concurrent.atomic.AtomicLong()
    private val modeTick = object : Runnable {
        override fun run() {
            val token = scheduledModeIntentToken ?: return
            if (!noiseIntentRegistry.isCurrent(token)) {
                clearModeRequest("superseded")
                dispatchState()
                return
            }
            val scope = scheduledModeScope ?: return
            withExistingBackend { backend ->    
                if (destroyed) return
                if (!modeScopeMatches(backend, scope) || !notificationScopeMatches(backend, token)) {
                    clearModeRequest(if (!backend.isConnected()) "disconnected" else "cancelled")
                    dispatchState()
                    return
                }
                modeScheduler.advance(
                    android.os.SystemClock.elapsedRealtime(), backend.isConnected(), backend.listeningModeReadback(),
                    connectedAfterSend = { backend.isConnected() }
                ) {
                        val code = noiseIntentRegistry.withCurrent(token) {
                            backend.setNoiseModeForSession(it, scope.session, scope.address)
                        } ?: AirPodsResult.ERR_NOT_READY
                    modeWriteResult = code
                    code == AirPodsResult.OK
                }
                logModeDiagnostic()
                val status = when {
                    modeScheduler.diagnostic.phase in setOf("send_failed", "expired_before_send") ->
                        me.hyperpods.bridge.ListeningModePresentation.SEND_FAILED_STATUS
                    modeScheduler.failure -> me.hyperpods.bridge.ListeningModePresentation.UNCONFIRMED_STATUS
                    modeScheduler.pendingMode != null -> "Changing noise mode: ${modeScheduler.pendingMode}"
                    else -> null
                }
                if (updateModeOperation(token, modeScheduler.diagnostic.phase, status,
                        modeScheduler.failure || modeScheduler.diagnostic.phase == "send_failed")) dispatchState()
                // Tight tick: the send deadline now depends on how fast the taps arrive, so the
                // scheduler must not sit on a ready request for up to 220ms.
                if (modeScheduler.pendingMode != null) stateHandler.postDelayed(this, 120)
            }
        }
    }

    /** Main-thread cleanup for the request and all of its presentation state. */
    private fun clearModeRequest(reason: String, token: String? = scheduledModeIntentToken, status: String? = null) {
        token?.let { updateModeOperation(it, "cancelled", status) }
        modeScheduler.clear(reason)
        logModeDiagnostic()
        scheduledModeScope = null
        scheduledModeIntentToken = null
        modeWriteResult = null
        stateHandler.removeCallbacks(modeTick)
    }

    private fun publishModeOperation(snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot,
        token: String, mode: Int, phase: String) = synchronized(noiseIntentRegistry) {
        if (noiseIntentRegistry.isCurrent(token)) {
            modeState = ServiceModeState(me.hyperpods.bridge.backend.SharedModeOperation(
                modeState.operation.revision + 1, token, mode, phase, snapshot.sessionId, snapshot.deviceAddress),
                status = if (phase == "accepted") "Changing noise mode: $mode" else null)
        }
    }

    private fun updateModeOperation(token: String, phase: String, status: String? = null,
        failed: Boolean = false): Boolean = synchronized(noiseIntentRegistry) {
        val current = modeState
        if (current.operation.token != token || !noiseIntentRegistry.isCurrent(token)) return@synchronized false
        val firstFailure = failed && current.failureUntilMs == 0L
        val deadline = when {
            firstFailure -> android.os.SystemClock.elapsedRealtime() + MODE_FAILURE_NOTICE_MS
            failed -> current.failureUntilMs
            else -> 0L
        }
        val next = current.copy(operation = current.operation.copy(phase = phase),
            status = status, failureUntilMs = deadline)
        if (next == current) return@synchronized false
        modeState = next
        // Publish the failure and its expiry together. One delayed repaint withdraws it,
        // even when the scheduler has stopped ticking; it cannot extend a newer request.
        if (firstFailure) stateHandler.postDelayed({ if (!destroyed) notifyServiceState() },
            MODE_FAILURE_NOTICE_MS + 50L)
        true
    }

    private fun modeScopeMatches(backend: AirPodsBackend, scope: ModeRequestScope): Boolean {
        val snapshot = backend.uiSnapshot()
        return !destroyed && scope.epoch == connectionEpoch.get() && snapshot.connected &&
            snapshot.sessionId == scope.session && scope.address.equals(snapshot.deviceAddress, ignoreCase = true)
    }

    private fun logModeDiagnostic() {
        val state = modeScheduler.diagnostic
        val key = "${state.generation}:${state.phase}"
        if (state.phase in setOf("idle", "queued") || key == lastModeDiagnostic) return
        lastModeDiagnostic = key
        Log.i(TAG, "mode_request generation=${state.generation} phase=${state.phase} " +
            "api=${state.mode} wire=${state.mode?.plus(1)} attemptedAtMs=${state.attemptedAtMs} " +
            "session=${state.baseline?.sessionId} beforeSeq=${state.baseline?.sequence} " +
            "reportSession=${state.latest.sessionId} reportSeq=${state.latest.sequence} " +
            "reportedAtMs=${state.latest.observedAtMs} reportedApi=${state.latest.mode} result=$modeWriteResult")
    }

    private fun notificationScopeMatches(backend: AirPodsBackend, token: String): Boolean {
        if (!token.startsWith("notification/")) return true
        val snapshot = backend.uiSnapshot()
        return snapshot.connected && NotificationCommandScope.matches(token, snapshot.sessionId, snapshot.deviceAddress)
    }

    private fun requestNoiseMode(mode: Int, token: String): Int = requestNoiseMode(mode, token, null)

    private fun requestNoiseMode(mode: Int, token: String,
        expected: me.hyperpods.bridge.backend.ScopedNoiseModeEdit?): Int {
        withBackend { backend ->
            val snapshot = backend.uiSnapshot()
            fun rejected(code: Int): Int {
                publishModeOperation(snapshot, token, mode, "rejected")
                return code
            }
            if (mode !in NoiseMode.OFF..NoiseMode.ADAPTIVE) return rejected(AirPodsResult.ERR_INVALID_ARG)
            if (!backend.isConnected()) return rejected(AirPodsResult.ERR_NOT_CONNECTED)
            if (!notificationScopeMatches(backend, token)) return rejected(AirPodsResult.ERR_NOT_READY)
            val model = AirPodsModels.of(backend.modelNumber())
            if (!model.supportsNoiseMode(mode)) return rejected(AirPodsResult.ERR_UNSUPPORTED)
            val epoch = connectionEpoch.get()
            val scope = ModeRequestScope(snapshot.sessionId, snapshot.deviceAddress, epoch)
            if (!snapshot.connected || scope.address.isBlank()) return rejected(AirPodsResult.ERR_NOT_CONNECTED)
            if (expected != null && (expected.sessionId != scope.session ||
                !expected.address.equals(scope.address, true))) return rejected(AirPodsResult.ERR_NOT_READY)
            if (!NotificationCommandScope.matches(token, scope.session, scope.address)) return rejected(AirPodsResult.ERR_NOT_READY)
            pendingModeIntentToken = token
            // User explicitly chose Off. Restore the old restriction only for this action,
            // and keep the request bound to the same live headset/session.
            if (mode == NoiseMode.OFF) {
                if (!modeScopeMatches(backend, scope)) return rejected(AirPodsResult.ERR_NOT_READY)
                val code = backend.ensureOffModeForSession(scope.session, scope.address)
                if (code != AirPodsResult.OK) return rejected(code)
            }
            // Publish admission before returning OK. A callback/read may precede the main
            // queue runnable; consumers must already see one coherent latest operation.
            val acceptedReadback = backend.listeningModeReadback()
            val acceptedAt = android.os.SystemClock.elapsedRealtime()
            publishModeOperation(snapshot, token, mode, "accepted")
            stateHandler.post {
                noiseIntentRegistry.withCurrent(token) {
                    withExistingBackend { backend ->    
                    if (pendingModeIntentToken == token && modeScopeMatches(backend, scope) && notificationScopeMatches(backend, token)) {
                        scheduledModeScope = scope
                        scheduledModeIntentToken = token
                        modeWriteResult = null
                        modeScheduler.request(mode, acceptedAt, acceptedReadback)
                        updateModeOperation(token, modeScheduler.diagnostic.phase, "Changing noise mode: $mode")
                        // 通知要立刻画「正在切到 X…」：modeTick 的状态比较恒不成立（同一串），
                        // 以前只能等 4 秒确认超时才变「切换失败」—— 用户看到的是点了没反应（复核 M1）。
                        dispatchState()
                        stateHandler.removeCallbacks(modeTick)
                        modeTick.run()
                    } else {
                        // 排队期间链路变了（闪断 / 换了设备）：这一帧根本不会发出去。调用方已经拿到 OK，
                        // 所以必须在这里留下**可见的失败状态**，否则状态会永远停在「Changing…」，
                        // 通知与注入页都以为模式已经切好了。
                        Log.w(TAG, "noise request dropped before dispatch: mode=$mode")
                        clearModeRequest("cancelled", token,
                            me.hyperpods.bridge.ListeningModePresentation.SEND_FAILED_STATUS)
                        dispatchState()
                    }
                    }
                }
            }
            // Accepted asynchronously; callbacks report confirmation/failure.
            return AirPodsResult.OK
        }
    }

    /**
     * 断连时对外一律报「未知」——把「上一会话的旧电量 / 旧型号 / 旧名字」挡在服务边界内，
     * 于是小部件与注入页拿到的都是实时值（-1 / 空串），而不是看着像真的旧数据。
     */
    private fun liveBattery(value: Int): Int = withBackendSnapshot(-1) { backend ->
        displayBattery(backend, value)
    }

    /**
     * 电量显示的唯一判据（复核 M1）：连接保持 ≠ 读数还在更新。
     * 超过 [me.hyperpods.bridge.protocol.BatteryFreshness.STALE_AFTER_MS] 没收到有效电池报文就返回 -1，
     * 通知/注入页/组件都走这里，不再各自判「快照写入年龄」。
     */
    private fun displayBattery(backend: me.hyperpods.bridge.backend.AirPodsBackend, value: Int): Int {
        if (!backend.isConnected()) return -1
        val fresh = me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(
            backend.lastBatteryReadingAtMs(),
            android.os.SystemClock.elapsedRealtime()
        )
        return if (fresh) value else -1
    }
    private fun liveInfo(value: String): String = withBackendSnapshot("") { backend -> if (backend.isConnected()) value else "" }

    /** 断连时充电位一律 false：注入页靠它画电量旁的闪电，旧会话的 true 会画出假闪电。 */

    private val binder = object : IAirPodsControl.Stub() {
        override fun runDiagnosticProbe(name: String, value: Int): Int {
            return withBackend { backend ->    
                if (android.os.Binder.getCallingUid() != android.os.Process.myUid()) {
                    return AirPodsResult.ERR_UNSUPPORTED
                }
                if (!backend.isConnected()) return AirPodsResult.ERR_NOT_CONNECTED
                return backend.probeCommand(name, value)
            }
        }

        /**
         * The exported Binder is accessible, but each transaction authenticates the real caller
         * before protocol initialization or commands. Local same-UID calls remain valid.
         */
        override fun onTransact(
            code: Int,
            data: android.os.Parcel,
            reply: android.os.Parcel?,
            flags: Int
        ): Boolean {
            if (destroyed) {
                // 服务已在销毁：让代理侧真的抛出来，而不是让它以为调用成功了。
                try {
                    reply?.writeException(IllegalStateException("HyperPods: service is shutting down"))
                } catch (t: Throwable) {
                    Log.w(TAG, "could not report shutdown to caller", t)
                }
                return true
            }
            val caller = android.os.Binder.getCallingUid()
            val self = android.os.Process.myUid()
            if (!ControlCallerPolicy.isTrusted(caller, self) &&
                !ControlCallerPolicy.isTrusted(caller, self, extraTrustedUids())) {
                Log.w(TAG, "transaction REFUSED uid=$caller code=$code pkgs=${callerPackages(caller)}")
                // 2026-10-20 审查 S2-2：**不能只 return false**。
                // 拒绝时若什么都不往 reply 里写，调用方那一侧看到的是：
                //   transact(...) → readException()（空 Parcel 读 int = 0，等于"没有异常"）
                //                 → readInt()（还是 0）→ 而 AirPodsResult.OK 恰好就是 0。
                // 于是"被拒绝"在调用方看来是"**成功**"—— 正好落进本项目的假成功族。
                // 正确做法：把自己的异常写进 reply 并 return true，让代理的 readException()
                // 真的抛出来（调用方的 runCatching / HpControlBus.write 才会返回失败）。
                try {
                    reply?.writeException(
                        SecurityException("HyperPods: caller uid=$caller is not trusted")
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "could not report refusal to uid=$caller", t)
                }
                return true
            }
            // A status probe, host report or UI hide is not permission to start protocol work.
            // Backend methods acquire one lease lazily; destruction waits for that lease's
            // release without blocking the main thread. Reentrant dispatch reuses its owner.
            if (transactionBackend.get() != null) return super.onTransact(code, data, reply, flags)
            val transaction = BackendTransaction()
            transactionBackend.set(transaction)
            try {
                return super.onTransact(code, data, reply, flags)
            } finally {
                transactionBackend.remove()
                transaction.lease?.close()
            }
        }

        override fun getUiSnapshot(): android.os.Bundle = withBackend { backend ->
            me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(enrichUiSnapshot(stateCapture.capture(backend).ui))
        }

        override fun isServiceReady(): Boolean = withBackend { backend ->
            backend.isReady()
        }

        override fun isConnected(): Boolean = withBackend { backend ->
            backend.isConnected()
        }

        // A failed read is an exception, never a fourth wire value. Use the transaction's lease.
        override fun getLinkState(): Int = withBackend { backend ->
            backend.observedLinkState() ?: error("System link state unavailable")
        }

        /**
         * 前台服务健康：0 = 正常/未知，1 = 最近一次前台化失败且之后没成功过（OI-K85）。
         *
         * 读的是 `startAsForeground()` 自己落的持久标记（[ForegroundServiceHealth]），判据含
         * 「成功是否覆盖失败」与「失败是否已过期/时间倒错」—— 不是简单的"失败过就报"。
         */
        override fun getForegroundState(): Int = runCatching {
            val prefs = getSharedPreferences(ForegroundServiceHealth.PREFS_NAME, MODE_PRIVATE)
            val ok = ForegroundServiceHealth.isHealthy(
                prefs.getLong(ForegroundServiceHealth.KEY_FAILED_AT, 0L),
                prefs.getLong(ForegroundServiceHealth.KEY_OK_AT, 0L),
                System.currentTimeMillis()
            )
            if (ok) 0 else 1
        }.getOrDefault(0)

        override fun notifyUiSurface(visible: Boolean) {
            val uid = android.os.Binder.getCallingUid()
            val changed = synchronized(uiSurfaceLock) { uiSurfaceOwners.setLegacyVisible(uid, visible) }
            if (changed) publishExternalUiVisibility()
        }

        override fun notifyUiSurfaceOwned(owner: IAirPodsCallback?, visible: Boolean) {
            val uid = android.os.Binder.getCallingUid()
            val changed = synchronized(uiSurfaceLock) {
                owner != null && uiSurfaceOwners.setVisible(owner.asBinder(), uid, visible)
            }
            if (changed) publishExternalUiVisibility()
        }

        /**
         * 注入侧上报宿主接线健康（OI-K167）：只落 prefs，App 自检页读。
         * 通用控制权限之外，报告还必须来自对应宿主；版本由实际加载的注入代码携带。
         */
        override fun reportHostWiring(wired: Boolean, detail: String?): Boolean {
            if (detail?.startsWith(NativeHubAvailability.REPORT_PREFIX) == true) {
                if (android.os.Binder.getCallingUid() !in extraTrustedUids()) return false
                val observed = NativeHubAvailability.reportObserved(detail) ?: return false
                return runCatching { NativeHubAvailability.record(this@AirPodsControlService, wired, observed) }
                    .getOrDefault(false)
            }
            val settingsUid = me.hyperpods.bridge.SystemHostIdentity.uid(this@AirPodsControlService, "com.android.settings")
            if (settingsUid < 0 || android.os.Binder.getCallingUid() != settingsUid) return false
            val observed = HostCapabilityEvidence.settingsObserved(detail)
            if (detail?.startsWith(HostCapabilityEvidence.SETTINGS_PREFIX) == true) {
                if (observed == null) return false
                // A cold entitlement read or a paused host is not a failed hook observation.
                if (HostCapabilityEvidence.settingsDetail(detail) == "gated") return false
                return runCatching { HostCapabilityEvidence.recordSettings(this@AirPodsControlService,
                    wired, observed, HostCapabilityEvidence.settingsDetail(detail)) }
                    .onFailure { Log.w(TAG, "host wiring report not stored", it) }.getOrDefault(false)
            }
            // Legacy health remains readable, but only timestamped reports grant new host evidence.
            return runCatching { HostCapabilityEvidence.recordLegacy(this@AirPodsControlService,
                wired, HostCapabilityEvidence.settingsDetail(detail)) }
                .onFailure { Log.w(TAG, "host wiring report not stored", it) }.getOrDefault(false)
        }

        /**
         * 控制后端是否已启动（复核 M2）：不触发惰性初始化，App 先问它再决定读不读 linkState。
         * 旧服务没有这条方法时调用方会收到 RemoteException，自己按「未知」处理。
         */
        override fun isBridgeStarted(): Boolean = backendHolder.isInitialized()

        override fun isCaseConnected(): Boolean = withBackend { backend ->
            backend.isCaseConnected()
        }

        override fun getStatusMessage(): String = withBackend { backend ->
            val state = modeState
            if (state.status == null) backend.statusMessage()
            else state.forSnapshot(backend.uiSnapshot()).status ?: backend.statusMessage()
        }

        override fun getDeviceName(): String = withBackend { backend ->
            liveInfo(backend.deviceName())
        }

        // 与 HpControlBus 同口径：bus 的 isModelKnown/supportsCapability 本身已先查「在且连着」，
        // 所以这里也把断连时的型号归零 —— 设备 info 一律不显示上一会话的旧值。
        override fun getModelNumber(): String = withBackend { backend ->
            liveInfo(backend.modelNumber())
        }

        override fun getModelName(): String = withBackend { backend ->
            liveInfo(
                runCatching { me.hyperpods.bridge.protocol.AirPodsModels.of(backend.modelNumber()).name }
                    .getOrDefault(backend.modelNumber())
            )
        }

        override fun getFirmwareVersion(): String = withBackend { backend ->
            liveInfo(backend.firmwareVersion())
        }

        override fun getSerialNumber(): String = withBackend { backend ->
            liveInfo(backend.serialNumber())
        }

        /** 只有**实时连接**的会话地址才算数；未连接一律空串（后端自身也已这么保证）。 */
        override fun getConnectedDeviceAddress(): String = withBackend { backend ->
            backend.connectedDeviceAddress()
        }

        override fun setDeviceName(name: String?): Int =
            writeBackend { backend -> backend.setDeviceName(name.orEmpty()) }

        override fun getBatteryLeft(): Int = withBackend { backend ->
            liveBattery(backend.batteryLeft())
        }

        override fun getBatteryRight(): Int = withBackend { backend ->
            liveBattery(backend.batteryRight())
        }

        override fun getBatteryCase(): Int = withBackend { backend ->
            liveBattery(backend.batteryCase())
        }

        override fun getNoiseMode(): Int = withBackend { backend ->
            backend.noiseMode()
        }

        override fun setNoiseMode(mode: Int): Int = withBackend {
            val token = java.util.UUID.randomUUID().toString()
            noiseIntentRegistry.submit(mode, token, retry = false) { requestNoiseMode(mode, token) }
        }

        override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int = withBackend { backend ->
            synchronized(noiseIntentRegistry) {
                // Retained notification actions have a physical scope too. Reject an old
                // card before it can supersede a current App/Settings operation.
                if (!notificationScopeMatches(backend, token.orEmpty())) return AirPodsResult.ERR_NOT_READY
                noiseIntentRegistry.submit(mode, token, retry) { requestNoiseMode(mode, token.orEmpty()) }
            }
        }

        override fun isEarDetectionEnabled(): Boolean = withBackend { backend ->
            backend.earDetectionEnabled()
        }

        override fun setEarDetectionEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setEarDetectionEnabled(enabled) }

        override fun isConversationalAwarenessEnabled(): Boolean = withBackend { backend ->
            backend.conversationalAwarenessEnabled()
        }

        override fun setConversationalAwarenessEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setConversationalAwarenessEnabled(enabled) }

        override fun isAdaptiveVolumeEnabled(): Boolean = withBackend { backend ->
            backend.adaptiveVolumeEnabled()
        }

        override fun setAdaptiveVolumeEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setAdaptiveVolumeEnabled(enabled) }

        override fun getAdaptiveAncStrength(): Int = withBackend { backend ->
            backend.adaptiveAncStrength()
        }

        override fun setAdaptiveAncStrength(strength: Int): Int {
            return withBackend { backend ->    
                if (strength !in 0..100) return AirPodsResult.ERR_INVALID_ARG
                val code = backend.setAdaptiveAncStrength(strength)
                // 两条界面（系统页滑杆 / App 控件）都从这里进，日志用于核对两侧实际发出的值是否一致。
                Log.i(TAG, "AIDL setAdaptiveAncStrength=$strength -> $code")
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun isCustomEqEnabled(): Boolean = withBackend { backend ->
            backend.customEqEnabled()
        }

        override fun setCustomEqEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setCustomEqEnabled(enabled) }

        override fun getCustomEqLow(): Int = withBackend { backend ->
            backend.customEqLow()
        }

        override fun getCustomEqMid(): Int = withBackend { backend ->
            backend.customEqMid()
        }

        override fun getCustomEqHigh(): Int = withBackend { backend ->
            backend.customEqHigh()
        }

        override fun setCustomEq(low: Int, mid: Int, high: Int): Int {
            return withBackend { backend ->    
                if (low !in 0..100 || mid !in 0..100 || high !in 0..100) {
                    return AirPodsResult.ERR_INVALID_ARG
                }
                val code = backend.setCustomEq(low, mid, high)
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun getMicMode(): Int = withBackend { backend ->
            backend.micMode()
        }

        override fun setMicMode(mode: Int): Int {
            return withBackend { backend ->    
                // 越界不猜：原来直接下发，`ProtocolSession` 那边 `coerceIn` 把 -1 静默改写成"始终左耳"
                // 并返回 OK —— 调用方以为设置成功了，设备上却是另一个值。
                if (mode !in MIC_MODE_MIN..MIC_MODE_MAX) return AirPodsResult.ERR_INVALID_ARG
                val code = backend.setMicMode(mode)
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun isInCaseToneEnabled(): Boolean = withBackend { backend ->
            backend.inCaseToneEnabled()
        }

        override fun setInCaseToneEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setInCaseToneEnabled(enabled) }

        override fun getInCaseToneVolume(): Int = withBackend { backend ->
            backend.inCaseToneVolume()
        }

        override fun setInCaseToneVolume(volume: Int): Int =
            writeBackend { backend -> backend.setInCaseToneVolume(volume) }

        override fun getToneVolume(): Int = withBackend { backend ->
            backend.toneVolume()
        }

        override fun setToneVolume(volume: Int): Int =
            writeBackend { backend -> backend.setToneVolume(volume) }
        // 未知 id 不再猜：AIDL 文档写的是"unknown id is rejected, never guessed"，set 侧已经做到，
        // get 侧原来直接回落到 `boolFeature(id)` 的 false —— UI 会把一个根本不存在的设置画成「关」。
        override fun getToggle(id: String): Boolean {
            if (id == PeerIslandPreferences.FEATURE_ID) return PeerIslandPreferences.enabled(this@AirPodsControlService)
            if (id == LidIslandPreferences.FEATURE_ID) return LidIslandPreferences.enabled(this@AirPodsControlService)
            if (id == LidPopupPreferences.FEATURE_ID) return LidPopupPreferences.enabled(this@AirPodsControlService)
            if (id == CaseBatteryAlertPreferences.FEATURE_ID) {
                return CaseBatteryAlertPreferences.enabled(this@AirPodsControlService)
            }
            return withBackend { backend -> id in backend.boolFeatureIds() && backend.boolFeature(id) }
        }

        override fun setToggle(id: String, enabled: Boolean): Int {
            if (id == PeerIslandPreferences.FEATURE_ID) {
                PeerIslandPreferences.setEnabled(this@AirPodsControlService, enabled)
                return AirPodsResult.OK
            }
            if (id == LidIslandPreferences.FEATURE_ID) {
                if (enabled && !EnhancementAccess.active(this@AirPodsControlService))
                    return EnhancementAccess.state(this@AirPodsControlService).operationResult
                LidIslandPreferences.setEnabled(this@AirPodsControlService, enabled)
                return AirPodsResult.OK
            }
            if (id == LidPopupPreferences.FEATURE_ID) {
                LidPopupPreferences.setEnabled(this@AirPodsControlService, enabled)
                return AirPodsResult.OK
            }
            if (id == CaseBatteryAlertPreferences.FEATURE_ID) {
                CaseBatteryAlertPreferences.setEnabled(this@AirPodsControlService, enabled)
                return AirPodsResult.OK
            }
            return withBackend { backend ->    
                val code = backend.setBoolFeature(id, enabled)
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun listToggleIds(): Array<String> = withBackend { backend ->
            (backend.boolFeatureIds() + CaseBatteryAlertPreferences.FEATURE_ID + LidPopupPreferences.FEATURE_ID +
                LidIslandPreferences.FEATURE_ID + PeerIslandPreferences.FEATURE_ID).toTypedArray()
        }

        // 未知 id 返回 -1（"没有这一档"），别再回 0 —— 0 是合法档位，UI 会把它画成第 0 项。
        override fun getChoice(id: String): Int = withBackend { backend ->
            if (id in backend.choiceFeatureIds()) backend.choiceFeature(id) else -1
        }

        override fun setChoice(id: String, index: Int): Int =
            writeBackend { backend -> backend.setChoiceFeature(id, index) }

        override fun listChoiceIds(): Array<String> = withBackend { backend ->
            backend.choiceFeatureIds().toTypedArray()
        }

        override fun isHearingAidEnabled(): Boolean = withBackend { backend ->
            backend.hearingAidEnabled()
        }

        override fun setHearingAidEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setHearingAidEnabled(enabled) }

        override fun getLongPressNoiseModes(): Int = withBackend { backend ->
            backend.longPressNoiseModes()
        }

        override fun setLongPressNoiseModes(mask: Int): Int =
            writeBackend { backend -> backend.setLongPressNoiseModes(mask) }

        override fun getPressHoldLeft(): Int = withBackend { backend ->
            backend.pressHoldLeft()
        }

        override fun setPressHoldLeft(action: Int): Int =
            writeBackend { backend -> backend.setPressHoldLeft(action) }

        override fun getPressHoldRight(): Int = withBackend { backend ->
            backend.pressHoldRight()
        }

        override fun setPressHoldRight(action: Int): Int =
            writeBackend { backend -> backend.setPressHoldRight(action) }

        override fun getStemPressAction(pressType: Int): Int = withBackend { backend ->
            backend.stemPressAction(pressType)
        }

        override fun setStemPressAction(pressType: Int, action: Int): Int {
            return withBackend { backend ->    
                // 同上：`setStemPressAction(-1, 99)` 会被静默映射成"把单击改成聆听模式"并返回 OK。
                if (pressType !in STEM_PRESS_TYPE_MIN..STEM_PRESS_TYPE_MAX ||
                    action !in STEM_ACTION_MIN..STEM_ACTION_MAX
                ) {
                    return AirPodsResult.ERR_INVALID_ARG
                }
                val code = backend.setStemPressAction(pressType, action)
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun isMultiDeviceEnabled(): Boolean = withBackend { backend ->
            backend.multiDeviceEnabled()
        }

        override fun setMultiDeviceEnabled(enabled: Boolean): Int {
            if (enabled && !EnhancementAccess.active(this@AirPodsControlService))
                return EnhancementAccess.state(this@AirPodsControlService).operationResult
            return withBackend { backend ->    
                val code = backend.setMultiDeviceEnabled(enabled)
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun isAutomaticConnectionEnabled(): Boolean = withBackend { backend ->
            backend.automaticConnectionEnabled()
        }

        override fun setAutomaticConnectionEnabled(enabled: Boolean): Int =
            writeBackend { backend -> backend.setAutomaticConnectionEnabled(enabled) }

        override fun takeOverAudio(): Int {
            if (!EnhancementAccess.active(this@AirPodsControlService))
                return EnhancementAccess.state(this@AirPodsControlService).operationResult
            return withBackend { backend ->    
                // Prefer phone host then reclaim (router + protocol)
                val code = backend.takeOverAudio()
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun returnAudio(address: String?, sessionId: Long, occupancyGeneration: Long): Int =
            withBackend { backend ->
                val access = EnhancementAccess.state(this@AirPodsControlService)
                if (!access.active) return@withBackend access.operationResult
                val code = backend.returnAudio(address.orEmpty(), sessionId, occupancyGeneration)
                dispatchState()
                code
            }

        override fun playCaseFindSound(): Int =
            writeBackend { backend -> backend.playCaseFindSound() }

        override fun stopCaseFindSound(): Int =
            writeBackend { backend -> backend.stopCaseFindSound() }

        override fun getExtendedConfigJson(): String = withBackend { backend ->
            backend.extendedConfigJson()
        }

        override fun setExtendedConfigJson(json: String?): Int {
            return withBackend { backend ->    
                // Only versioned, validated operations are accepted; unknown schemas stay unsupported.
                when (val mode = me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.decode(json.orEmpty())) {
                    is me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.Decoded.Edit -> {
                        val edit = mode.value
                        // A stale page must not replace the token of a valid newer click.
                        // Use the registry's existing monitor for validation and admission.
                        synchronized(noiseIntentRegistry) {
                            val state = backend.uiSnapshot()
                            if (state.sessionId != edit.sessionId ||
                                !state.deviceAddress.equals(edit.address, true)) return AirPodsResult.ERR_NOT_READY
                            if (!NotificationCommandScope.matches(edit.token, state.sessionId, state.deviceAddress))
                                return AirPodsResult.ERR_NOT_READY
                            return noiseIntentRegistry.submit(edit.mode, edit.token, edit.retry) {
                                requestNoiseMode(edit.mode, edit.token, edit)
                            }
                        }
                    }
                    me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.Decoded.Invalid ->
                        return AirPodsResult.ERR_INVALID_ARG
                    me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.Decoded.Unsupported -> Unit
                }
                val code = backend.setExtendedConfigJson(json.orEmpty())
                if (code == AirPodsResult.OK) dispatchState()
                return code
            }
        }

        override fun registerCallback(cb: IAirPodsCallback?) {
            return withBackend { backend ->    
                if (cb != null) {
                    val uid = android.os.Binder.getCallingUid()
                    synchronized(uiSurfaceLock) {
                        if (callbacks.register(cb, uid)) uiSurfaceOwners.register(cb.asBinder(), uid)
                    }
                    // Immediate snapshot
                    try {
                        pushTo(cb)
                    } catch (t: Throwable) {
                        Log.w(TAG, "callback snapshot failed", t)
                    }
                }
            }
        }

        override fun unregisterCallback(cb: IAirPodsCallback?) {
            if (cb != null) {
                synchronized(uiSurfaceLock) {
                    callbacks.unregister(cb)
                }
                val removed = synchronized(uiSurfaceLock) { uiSurfaceOwners.remove(cb.asBinder()) }
                if (removed) publishExternalUiVisibility()
            }
        }

        override fun requestConnect(): Int {
            // K181：先把三种静态可判的失败说清楚（权限/蓝牙开关/没有配对设备），
            // 别让调用方拿到 0 后只能等 15 秒窗口到期。
            if (!BluetoothConnectAccess.granted(this@AirPodsControlService)) {
                return AirPodsResult.ERR_PERMISSION
            }
            val adapter = runCatching {
                getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            }.getOrNull()
            val adapterEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(true)
            // 读不到配对列表（蓝牙服务重启等）时不要误判成「没有配对设备」；
            // 权限在检查后被收回时直接返回 ERR_PERMISSION。
            val bondedCount = try {
                adapter?.bondedDevices?.size ?: 1
            } catch (_: SecurityException) {
                return AirPodsResult.ERR_PERMISSION
            } catch (_: Throwable) {
                1
            }
            val check = ConnectRequestPolicy.check(
                bluetoothGranted = true,
                adapterEnabled = adapterEnabled,
                bondedCount = bondedCount
            )
            if (check != AirPodsResult.OK) return check
            return withBackend { backend ->    
                val code = backend.requestConnect()
                val now = android.os.SystemClock.elapsedRealtime()
                // 2026-10-21 bindfix2：这里**只**压掉"连点两下"，不再用 5 分钟窗口。
                // 原来的窗口是为了挡住 AACP 自愈 / 换主耳这类自动恢复，但自动恢复走协议层内部，
                // 不经过这个 binder 方法 —— 这条链路上的调用点全是显式用户动作（App 的「重连」、
                // 通知动作、注入页提示、融合设备中心的兜底）。于是用户 5 分钟内再点一次「重连」
                // 既没有「正在连接…」也不重绘通知，看着就是"点了没反应"。
                val mayNotice = now - lastConnectNoticeAtMs > CONNECT_NOTICE_RETAP_MS
                if (code == AirPodsResult.OK && mayNotice) {
                    // 「重连」按下去到真正连上有十几秒，中间通知若还写「未连接」，用户只会反复点。
                    // 先写「正在连接…」，到点自己收回（那时若还没连上，本来就该继续显示未连接）。
                    lastConnectNoticeAtMs = now
                    connectingUntilMs = now + CONNECT_NOTICE_MS
                    stateHandler.postDelayed(
                        { if (!destroyed) notifyServiceState() },
                        CONNECT_NOTICE_MS + 50L
                    )
                    dispatchState()
                }
                return code
            }
        }

        override fun requestConnectDevice(address: String?): Int {
            val granted = BluetoothConnectAccess.granted(this@AirPodsControlService)
            if (!granted) return AirPodsResult.ERR_PERMISSION
            val normalized = ConnectRequestPolicy.normalizeAddress(address)
                ?: return AirPodsResult.ERR_INVALID_ARG
            // Binder calls can overlap while Android reads its paired-device list. Preserve the
            // order of valid selection intents, rather than the order those slow reads finish.
            val generation = selectionRequestGeneration.incrementAndGet()
            val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                ?: return AirPodsResult.ERR_NOT_READY
            val check = try {
                ConnectRequestPolicy.checkSelected(
                    bluetoothGranted = true,
                    adapterEnabled = adapter.isEnabled,
                    address = normalized,
                    bondedAddresses = adapter.bondedDevices?.map { it.address }?.toSet()
                )
            } catch (_: SecurityException) {
                AirPodsResult.ERR_PERMISSION
            } catch (_: RuntimeException) {
                AirPodsResult.ERR_NOT_READY
            }
            if (check != AirPodsResult.OK) return check
            return synchronized(selectionCommitLock) {
                if (generation < committedSelectionGeneration) return@synchronized AirPodsResult.ERR_SUPERSEDED
                // Keep the freshness check and target submission together. A newer intent can
                // retire an older preflight only after its backend accepted the target. Rejected
                // requests retain the current connection and any earlier valid pending selection.
                withBackend { backend ->
                    val code = backend.requestConnectDevice(normalized)
                    if (code == AirPodsResult.OK) {
                        committedSelectionGeneration = generation
                        lastConnectNoticeAtMs = android.os.SystemClock.elapsedRealtime()
                        connectingUntilMs = lastConnectNoticeAtMs + CONNECT_NOTICE_MS
                        stateHandler.postDelayed({ if (!destroyed) notifyServiceState() }, CONNECT_NOTICE_MS + 50L)
                        dispatchState()
                    }
                    code
                }
            }
        }

        override fun settleUiNoiseMode() {
            return withBackend { backend ->    
                backend.settleUiNoiseMode()
                dispatchState()
            }
        }

        override fun getHeadGestureState(): android.os.Bundle = withBackend {
            // Keep current diagnostics available to visible App/native pages without an
            // autonomous idle poll. Never run platform reads on the caller's Binder thread.
            if (headRefreshQueued.compareAndSet(false, true)) stateHandler.post(headStateRefresh)
            android.os.Bundle(headState).apply { putAll(HeadSettings(this@AirPodsControlService).read()) }
        }

        override fun configureHeadGestures(settings: android.os.Bundle?): Int {
            if (settings == null) return AirPodsResult.ERR_INVALID_ARG
            return withBackend {
                if (!HeadSettings(this@AirPodsControlService).update(settings)) AirPodsResult.ERR_INVALID_ARG
                else {
                    stateHandler.post { if (!destroyed) ensureHeadCoordinator().settingsChanged(userInitiated = true) }
                    AirPodsResult.OK
                }
            }
        }

        override fun prepareHeadGestures(): Int = withBackend {
            stateHandler.post { if (!destroyed) ensureHeadCoordinator().prepare() }
            AirPodsResult.OK
        }

        override fun openHeadGestureScopeManager(): Int = withBackend {
            stateHandler.post { if (!destroyed) ensureHeadCoordinator().openScopeManager() }
            AirPodsResult.OK
        }

        override fun setHeadGestureTrial(token: String?, enabled: Boolean): Int {
            if (token == null || !token.matches(Regex("[A-Za-z0-9-]{1,80}"))) return AirPodsResult.ERR_INVALID_ARG
            val caller = Binder.getCallingUid()
            return withBackend {
                stateHandler.post { if (!destroyed) ensureHeadCoordinator().trial(caller, token, enabled) }
                AirPodsResult.OK
            }
        }
    }

    private val lidPopupListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LidPopupPreferences.FEATURE_ID || key == LidIslandPreferences.FEATURE_ID) stateHandler.post {
            if (!destroyed) {
                val hidePopup = synchronized(lidPopupLock) {
                    if (!LidPopupPreferences.enabled(this) && shownLidPopupId != null) {
                        shownLidPopupId = null
                        shownLidPopupSupport = null
                        true
                    } else false
                }
                if (hidePopup) me.hyperpods.bridge.ui.LidPopupWindow.hide()
                dispatchState()
            }
        }
    }

    private val caseAlertListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == CaseBatteryAlertPreferences.KEY_ENABLED) stateHandler.post { if (!destroyed) dispatchState() }
    }

    private val accessListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("honor_pledged_at", "activation_code", "device_code",
                me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY)) stateHandler.post {
            if (!destroyed) {
                // Preference writers already finish evidence invalidation before returning.
                // This queued publication must not erase reports from the new access state.
                if (!EnhancementAccess.active(this)) peerIsland.clear()
                dispatchState()
            }
        }
    }

    private val localPreferenceImportListener: (me.hyperpods.bridge.preferences.PreferenceImportResult) -> Unit = { result ->
        if (!destroyed) {
            withExistingBackend { backend ->
                (backend as? ProtocolAirPodsBackend)?.refreshImportedLocalPreferences(result.deviceAddress)
            }
            if (result.headChanged) headCoordinator?.settingsChanged(userInitiated = false)
            dispatchState()
        }
    }

    private val hostEvidenceListener: () -> Unit = {
        stateHandler.post { if (!destroyed) dispatchState() }
    }

    override fun onCreate() {
        me.hyperpods.bridge.protocol.AppBleBatteryStore.onChanged = {
            stateHandler.post { if (!destroyed) notifyServiceState() }
        }
        me.hyperpods.bridge.protocol.AppBleBatteryStore.onLidObserved = { target, lidOpen, observedAtMs ->
            runOnServiceWorker {
                withExistingBackend { it.onVerifiedLidState(target, lidOpen, observedAtMs) }
            }
        }
        super.onCreate()
        me.hyperpods.bridge.protocol.bluetooth.WireTap.install(applicationContext)
        getSharedPreferences("hyperpods_session", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(accessListener)
        me.hyperpods.bridge.preferences.LocalPreferenceChanges.listener = localPreferenceImportListener
        HostEvidenceWrites.onChanged = hostEvidenceListener
        me.hyperpods.bridge.protocol.DeviceSupportChannel.installPublisher(this)
        CaseBatteryAlertPreferences.preferences(this).registerOnSharedPreferenceChangeListener(caseAlertListener)
        LidPopupPreferences.preferences(this).registerOnSharedPreferenceChangeListener(lidPopupListener)
        caseBatteryReminder = CaseBatteryReminder(this, stateHandler)
        restoreLowBatteryMemory()
        registerCaseDisconnectReceiver()
        // Ensure hidden-API exemptions before any L2CAP socket reflection
        me.hyperpods.bridge.BridgeApp.loadNativeHooks()
        Log.i(TAG, "AirPodsControlService created; awaiting trusted client")
        // Cold creation does not initialize the backend or make the old process's readings fresh.
        runOnServiceWorker { publishWidgetState() }
        // 设置页打开时会请求一次状态（它的接收器注册晚于状态变化），这里立刻回一次。
        // Android 14+ 现场注册接收器必须显式声明导出标志，否则注册直接被拒（实测报错：
        // "One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED should be specified"）。
        try {
            val filter = android.content.IntentFilter(ACTION_REQUEST_STATE)
            filter.addAction(FastConnectBattery.ACTION_REQUEST)
            filter.addAction(OpeningProbeRequest.ACTION)
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context?, i: Intent?) {
                    if (i?.action == OpeningProbeRequest.ACTION) {
                        onOpeningProbeRequest(i)
                        return
                    }
                    if (i?.action == FastConnectBattery.ACTION_REQUEST) {
                        onOpeningBatteryRequest(i)
                        return
                    }
                    val appRequest = i?.getStringExtra(EXTRA_APP_STATE_REQUEST)
                    runOnServiceWorker {
                        me.hyperpods.bridge.protocol.DeviceSupportChannel.replay(this@AirPodsControlService)
                        withExistingBackend { _ ->
                            if (!backendHolder.isInitialized()) return@withExistingBackend
                            // Explicit host/App request must always receive a fresh reply.
                            lastChargingStateSignature = null
                            lastAppStateSignature = null
                            widgetChargeGate.reset()
                            dispatchState(appRequest)
                        }
                    }
                }
            }
            // ── 2026-10-20 审查 OI-K73：**两个接收器，按发送方分权** ─────────────────
            //
            // 缺陷：原来只有一个 RECEIVER_EXPORTED + 零权限的接收器 —— 设备上任意 App
            // 发一条同名广播就能逼我们反复 dispatchState()（主线程 + 通知重建 + 落盘）。
            //
            // 难点（差点又踩 R17）：**合法发送方有两个，持有的权限不同** ——
            //   ① 设置进程（uid 1000）里的注入代码 BatteryUiInjector —— **持有** BLUETOOTH_PRIVILEGED；
            //   ② **我们自己的 App**（MainActivity.requestAppState）—— **不持有** 该权限。
            // 所以只给那一个接收器加 BLUETOOTH_PRIVILEGED 会**把我们自己的请求挡死**，
            // App 侧的电量/状态刷新会静默失效 —— 又一个自伤型修复。
            //
            // 正解：拆成两个接收器、同一个处理函数 ——
            //   · stateRequestReceiver：EXPORTED + BLUETOOTH_PRIVILEGED → 只服务设置进程；
            //   · selfRequestReceiver  ：NOT_EXPORTED                    → 只服务本 App（同 uid 才投递）。
            // 一次广播只会命中其中一个（本 App 发的因不持有该权限被 EXPORTED 那个丢弃、
            // 落到 NOT_EXPORTED 那个；设置进程发的因跨 uid 进不了 NOT_EXPORTED、落到 EXPORTED 那个），
            // 所以 dispatchState 仍只跑一次，没有重复推送。
            val required = android.Manifest.permission.BLUETOOTH_PRIVILEGED
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    receiver, filter, required, null, android.content.Context.RECEIVER_EXPORTED
                )
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter, required, null)
            }
            stateRequestReceiver = receiver

            val selfReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context?, i: Intent?) {
                    val appRequest = i?.getStringExtra(EXTRA_APP_STATE_REQUEST)
                    runOnServiceWorker {
                        me.hyperpods.bridge.protocol.DeviceSupportChannel.replay(this@AirPodsControlService)
                        withExistingBackend { _ ->
                            if (!backendHolder.isInitialized()) return@withExistingBackend
                            lastChargingStateSignature = null
                            lastAppStateSignature = null
                            widgetChargeGate.reset()
                            dispatchState(appRequest)
                        }
                    }
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    selfReceiver,
                    android.content.IntentFilter(ACTION_REQUEST_STATE),
                    android.content.Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(selfReceiver, android.content.IntentFilter(ACTION_REQUEST_STATE))
            }
            selfRequestReceiver = selfReceiver
            Log.i(
                TAG,
                "state request receivers registered (exported=BLUETOOTH_PRIVILEGED, self=NOT_EXPORTED)"
            )
        } catch (t: Throwable) {
            Log.d(TAG, "state request receiver: ${t.message}")
        }
        // 定期补推充电状态：设置页的接收器可能在我们推送之后才注册，一次性广播会丢。
        // 但它只在"已连接 + 屏幕亮"时才有意义（见 BatteryPushPolicy），所以改成亮屏事件来重新上弦。
        registerNotificationStrengthReceiver()
        registerScreenStateReceiver()
        registerBatteryProbeTriggers()
        registerLidPopupReceiver()
        registerWidgetPatchReceiver()
        armChargingTick()
        armWidgetKeepFresh()
    }

    // State-handler confined. Log the first failure of each outage, not every idle tick;
    // a successful publication (or a new connected epoch) rearms diagnostics.
    private var chargingBroadcastFailureLogged = false
    private var connectedBatteryEpochMs = 0L

    private var tickRevision = 0L
    private val chargingTick = object : Runnable {
        override fun run() {
            if (destroyed || !screenInteractive()) return
            if (!backendHolder.isInitialized()) return
            stateHandler.removeCallbacks(this)
            val revision = ++tickRevision
            val epoch = connectionEpoch.get()
            readState { backend ->
                val frame = if (BatteryPushPolicy.shouldTick(backend.isConnected(), screenInteractive()))
                    stateCapture.capture(backend) else null
                stateHandler.post {
                    if (destroyed || revision != tickRevision || epoch != connectionEpoch.get() || !screenInteractive()) return@post
                    if (frame == null || !frame.device.connected) {
                        connectedBatteryEpochMs = 0L
                        return@post
                    }
                    if (!publicationOrder.accept(frame.device.version)) {
                        armChargingTick()
                        return@post
                    }
                    deliver(frame)
                }
            }
        }

        private fun deliver(frame: ServiceStateCapture.Frame) {
            if (connectedBatteryEpochMs <= 0L) {
                connectedBatteryEpochMs = android.os.SystemClock.elapsedRealtime()
                chargingBroadcastFailureLogged = false
            }
            val snapshot = frame.device
            sendAppState(null, snapshot)
            notifyServiceState(frame) // Lightweight: NativeHubAvailability only + signature dedup.
            refreshLowBatteryNotification(snapshot)
            publishFastConnectBattery(snapshot, force = false)
            try {
                publishChargingState(snapshot)
                chargingBroadcastFailureLogged = false
            } catch (t: Throwable) {
                // 充电图标卡在旧状态是「看着有、其实不动」的典型形态，至少留一条可追的线。
                if (!chargingBroadcastFailureLogged) {
                    chargingBroadcastFailureLogged = true
                    Log.w(TAG, "charging state broadcast failed; Settings keeps the last value", t)
                }
            }
            stateHandler.postDelayed(this,
                BatteryPushPolicy.nextDelayMs(connectedBatteryEpochMs, android.os.SystemClock.elapsedRealtime()))
        }
    }

    /**
     * Arms (or cancels) the idle repeat. Nothing is scheduled while disconnected or while the
     * screen is off: the Settings page cannot be looked at then, and every tick costs a wakeup.
     * [delayMs] = 0 is used by the screen-on broadcast to push once immediately.
     */
    private fun armChargingTick(delayMs: Long = BatteryPushPolicy.TICK_MS, connected: Boolean = true) {
        if (destroyed || !backendHolder.isInitialized() || !BatteryPushPolicy.shouldTick(connected, screenInteractive())) {
            tickRevision++
            stateHandler.removeCallbacks(chargingTick)
            connectedBatteryEpochMs = 0L
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val firstVisible = connectedBatteryEpochMs <= 0L
        if (delayMs <= 0L || firstVisible) {
            connectedBatteryEpochMs = now
            stateHandler.removeCallbacks(chargingTick)
            stateHandler.post(chargingTick)
        } else if (!stateHandler.hasCallbacks(chargingTick)) {
            stateHandler.postDelayed(chargingTick, BatteryPushPolicy.nextDelayMs(connectedBatteryEpochMs, now))
        }
    }

    /**
     * 控制待命（系统链路在、没有会话）时保活桌面读数。
     *
     * 连接中由连接的 0x0F 续读负责；没有会话时只能靠有界探针，且必须比 10 分钟 TTL 短：
     * 每 [WIDGET_KEEPFRESH_MS] 检查一次，读数缺失/已过期才开一次探针（读到即让出）。
     * 只在亮屏时排；不引入常驻唤醒。
     */
    private val widgetKeepFresh = object : Runnable {
        override fun run() {
            if (destroyed) return
            if (!screenInteractive()) return
            readState { backend ->
                val snapshot = backend.uiSnapshot()
                if (destroyed || !screenInteractive()) return@readState
                val now = android.os.SystemClock.elapsedRealtime()
                val readingAt = batteryReadingAt(snapshot)
                // 判据不是「现在还新鲜」，而是「能撑到下一次检查」：TTL 10 分钟、节拍 9 分钟，
                // 若只看 isFresh，9:00 那一跳会判新鲜跳过，下一跳已在 18:00 → 中间 8 分钟空白。
                val remaining = me.hyperpods.bridge.protocol.WidgetBatteryFreshness.remainingMs(readingAt, now)
                    .coerceAtLeast(lastFeed?.let {
                        me.hyperpods.bridge.protocol.WidgetBatteryFreshness.remainingMs(it.readingAtMs, now)
                    } ?: 0L)
                val coversNextCheck = remaining > WIDGET_KEEPFRESH_MS
                val linkUp = LinkState.fromCode(snapshot.linkState)?.let { it != LinkState.OFFLINE } == true
                if (!snapshot.connected && linkUp && !coversNextCheck) requestBatteryProbe("widget keep-fresh")
            }
            stateHandler.postDelayed(this, WIDGET_KEEPFRESH_MS)
        }
    }

    private fun armWidgetKeepFresh() {
        stateHandler.removeCallbacks(widgetKeepFresh)
        if (destroyed || !screenInteractive()) return
        stateHandler.postDelayed(widgetKeepFresh, WIDGET_KEEPFRESH_MS)
    }

    /** No exported start extras or new Binder transaction. Old cards cannot cross sessions/processes. */
    private fun registerNotificationStrengthReceiver() {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                if (intent?.action != NotificationStrengthCommand.ACTION) return
                if (!NotificationCommandScope.isCurrentPublisher(
                        intent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER))) {
                    android.widget.Toast.makeText(this@AirPodsControlService,
                        R.string.notification_card_command_failed, android.widget.Toast.LENGTH_LONG).show()
                    return
                }
                val value = intent.getIntExtra(NotificationStrengthCommand.EXTRA_VALUE, -1)
                val session = intent.getLongExtra(NotificationCommandScope.EXTRA_SESSION, -1)
                val address = intent.getStringExtra(NotificationCommandScope.EXTRA_ADDRESS).orEmpty()
                if (value !in NotificationStrengthCommand.stops || session < 0 || address.isBlank()) return
                var result = AirPodsResult.ERR_NOT_READY
                withExistingBackend { backend ->
                    val before = backend.uiSnapshot()
                    result = backend.setAdaptiveAncStrengthScoped(value, session, address)
                    val after = backend.uiSnapshot()
                    if (result == AirPodsResult.OK && after.connected && after.sessionId == session &&
                        address.equals(after.deviceAddress, true)) {
                        notificationStrengthAccepted = NotificationStrengthCommand.accepted(before, value)
                    }
                }
                if (result != AirPodsResult.OK) {
                    notificationStrengthAccepted = null
                    android.widget.Toast.makeText(this@AirPodsControlService,
                        R.string.notification_card_command_failed, android.widget.Toast.LENGTH_LONG).show()
                }
                dispatchState()
            }
        }
        val filter = android.content.IntentFilter(NotificationStrengthCommand.ACTION)
        val permission = "$packageName.permission.A2DP_CONTROL"
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, permission, null, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter, permission, null)
        }
        notificationStrengthReceiver = receiver
    }

    /** Unknown counts as "on": if the power service cannot be asked, keep the old behaviour. */
    private fun screenInteractive(): Boolean = runCatching {
        getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
    }.getOrDefault(true)

    /**
     * Screen state is the cheapest honest signal for "someone may be looking at the Settings page".
     * Screen-on re-arms with an immediate push so a page that registered late still catches up.
     */
    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context?, intent: Intent?) {
                    // Re-evaluate lock-screen privacy on the system event, without waiting for
                    // the periodic headset tick or creating a coordinator while it is unused.
                    if (headCoordinator != null) readState { backend ->
                        val head = backend.headTrackingState()
                        stateHandler.post { if (!destroyed) withHeadObservation(head) { headCoordinator?.onBackendState(includeDiagnostics = false) } }
                    }
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                            val now = android.os.SystemClock.elapsedRealtime()
                            val duplicateUnlock = intent.action == Intent.ACTION_USER_PRESENT &&
                                now - lastScreenWakeRefreshMs in 0L until 2_000L
                            if (duplicateUnlock) return
                            lastScreenWakeRefreshMs = now
                            peerIsland.onScreenStateChanged(true)
                            // Screen-on guarantees one fresh Settings charging catch-up if needed.
                            lastChargingStateSignature = null
                            armChargingTick(0L)
                            armWidgetKeepFresh()
                            // The widget snapshot cannot change while the screen is off; refresh it
                            // as soon as the phone is looked at again (never initialises the backend).
                            readState { backend ->
                                val frame = stateCapture.capture(backend)
                                if (screenInteractive()) publishWidgetState(frame.device)
                                postFrame(frame) {
                                    if (!screenInteractive()) return@postFrame
                                    publishWidgetCharge(frame.device, force = true)
                                }
                            }
                            // 亮屏 = 用户可能在看桌面/通知：官方「设备电量」也要有数（读完自动让出）。
                            stateReader.execute { if (!destroyed && screenInteractive()) requestBatteryProbe("screen on") }
                        }
                        Intent.ACTION_SCREEN_OFF -> {
                            tickRevision++
                            peerIsland.onScreenStateChanged(false)
                            stateHandler.removeCallbacks(chargingTick)
                            stateHandler.removeCallbacks(widgetKeepFresh)
                        }
                    }
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(receiver, filter)
            screenStateReceiver = receiver
        } catch (t: Throwable) {
            Log.d(TAG, "screen state receiver: ${t.message}")
        }
    }

    /**
     * 方案 A：连上耳机 / 亮屏时读一次电量，让官方「设备电量」小组件平时也有数。
     *
     * 为什么要服务来触发：协议层只在会话跑起来之后才能发现链路，而没开会话时根本没有轮询。
     * 这里收到系统 A2DP 连上广播就直接请求一次有界窗口；读完（或 15 s 超时）通道自动让出，
     * 不常驻唤醒盒里的耳机。
     *
     * 节流 60 s：按本项目「未鉴权可达」的教训做上限 —— A2DP 广播虽是系统受保护广播，
     * 也不能让一次连上把耳机反复唤醒。
     */
    private fun requestBatteryProbe(reason: String, address: String? = null) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastProbeRequestMs != 0L && now - lastProbeRequestMs < PROBE_MIN_INTERVAL_MS) return
        lastProbeRequestMs = now
        try {
            // 本进程自己的系统事件（不是导出组件的未鉴权调用），允许把懒后端拉起来。
            Log.i(TAG, "battery probe: $reason")
            withOptionalBackend { backend -> backend.requestBatteryProbe(address) }
        } catch (t: Throwable) {
            Log.d(TAG, "battery probe failed: ${t.message}")
        }
    }

    /** Physical link loss withdraws only the case reminder; probe standby is not a disconnect. */
    private fun registerCaseDisconnectReceiver() {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                if (intent?.action != android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED) return
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                val address = runCatching { device?.address }.getOrNull() ?: return
                caseBatteryReminder?.onDisconnected(address)
                onLowBatteryDisconnected(address)
            }
        }
        try {
            val filter = android.content.IntentFilter(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, android.content.Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            caseDisconnectReceiver = receiver
        } catch (error: RuntimeException) {
            Log.w(TAG, "case disconnect receiver unavailable", error)
        }
    }

    /** A system connection event can refresh only the selected, verified AirPods address. */
    private fun registerBatteryProbeTriggers() {
        if (a2dpProbeReceiver != null) return
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    val connected = when (action) {
                        A2DP_CONNECTION_STATE_CHANGED, HEADSET_CONNECTION_STATE_CHANGED ->
                            intent.getIntExtra(EXTRA_A2DP_STATE, -1) == A2DP_STATE_CONNECTED
                        // ACL 先到、profile 还没起：同样是「耳机连上了」的合法信号。
                        android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> true
                        else -> false
                    }
                    if (!connected) return
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    onA2dpProbe(runCatching { device?.address }.getOrNull())
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(A2DP_CONNECTION_STATE_CHANGED)
                addAction(HEADSET_CONNECTION_STATE_CHANGED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, android.content.Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            a2dpProbeReceiver = receiver
        } catch (t: Throwable) {
            Log.d(TAG, "a2dp probe receiver: ${t.message}")
        }
    }

    private fun onA2dpProbe(address: String?) {
        val target = ConnectRequestPolicy.normalizeAddress(address) ?: return
        runOnServiceWorker {
            val model = getSharedPreferences(DeviceSupportChannel.PREFS, MODE_PRIVATE).getString(target, null)
            if (!AirPodsModels.isKnown(model.orEmpty())) return@runOnServiceWorker
            withExistingBackend { backend ->
                if (!backend.uiSnapshot().deviceAddress.equals(target, ignoreCase = true)) return@withExistingBackend
                requestBatteryProbe("a2dp connected", target)
            }
        }
    }

    /**
     * 开盖自定义卡片：蓝牙进程发来的「开盖了」。
     *
     * 接收器要求发送方持有 `BLUETOOTH_PRIVILEGED`（蓝牙进程有、普通 App 没有），
     * 所以不会被第三方伪造。这里再按权限/亮屏/锁屏/节流判一次，然后拉起透明卡片。
     */
    private fun registerLidPopupReceiver() {
        if (lidPopupReceiver != null) return
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context?, intent: Intent?) {
                    if (intent?.action == CustomLidPopupContract.ACTION_CANCEL) {
                        val id = intent.getStringExtra(CustomLidPopupContract.EXTRA_ID) ?: return
                        val support = popupToken(intent) ?: return
                        val hidePopup = synchronized(lidPopupLock) {
                            if (DeviceSupportChannel.token(support.address) != support && shownLidPopupSupport != support) return
                            cancelledLidPopups.add(popupKey(id, support))
                            while (cancelledLidPopups.size > 64) cancelledLidPopups.remove(cancelledLidPopups.first())
                            if (shownLidPopupId == id && shownLidPopupSupport == support) {
                                shownLidPopupId = null
                                shownLidPopupSupport = null
                                true
                            } else false
                        }
                        if (hidePopup) me.hyperpods.bridge.ui.LidPopupWindow.hide()
                        return
                    }
                    if (intent?.action != CustomLidPopupContract.ACTION) return
                    if (!isOrderedBroadcast) return
                    resultCode = if (onLidPopupRequest(intent)) CustomLidPopupContract.SHOWN else 0
                }
            }
            val filter = android.content.IntentFilter(CustomLidPopupContract.ACTION).apply {
                addAction(CustomLidPopupContract.ACTION_CANCEL)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    receiver,
                    filter,
                    CustomLidPopupContract.SENDER_PERMISSION,
                    null,
                    android.content.Context.RECEIVER_EXPORTED
                )
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter, CustomLidPopupContract.SENDER_PERMISSION, null)
            }
            lidPopupReceiver = receiver
        } catch (t: Throwable) {
            Log.d(TAG, "lid popup receiver: " + t.message)
        }
    }

    private fun onLidPopupRequest(intent: Intent): Boolean {
        val id = intent.getStringExtra(CustomLidPopupContract.EXTRA_ID) ?: return false
        val support = popupToken(intent) ?: return false
        if (synchronized(lidPopupLock) { popupKey(id, support) in cancelledLidPopups }) return false
        val deadline = intent.getLongExtra(CustomLidPopupContract.EXTRA_DEADLINE, 0L)
        val requested = intent.getStringExtra(CustomLidPopupContract.EXTRA_ADDRESS) ?: return false
        val snapshot = withBackendSnapshot<ControlUiSnapshot?>(null) { it.uiSnapshot() } ?: return false
        if (supportFor(snapshot) != support) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (deadline < now || deadline - now > CustomLidPopupContract.REQUEST_MS) return false
        if (!LidPopupPreferences.enabled(this)) return false
        val canOverlay = runCatching {
            android.provider.Settings.canDrawOverlays(this)
        }.getOrDefault(false)
        val screenOn = runCatching {
            getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
        }.getOrDefault(true)
        val locked = runCatching {
            getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked ?: false
        }.getOrDefault(false)
        // 没授权悬浮窗时**不消费**这次开盖：让蓝牙那边继续走原生面板（这里只是没显示）。
        val show = CustomLidPopupPolicy.shouldShow(
            enabled = LidPopupPreferences.enabled(this),
            canDrawOverlays = canOverlay,
            screenOn = screenOn,
            locked = locked,
            nowMs = now,
            lastShownMs = lastLidPopupShownMs
        )
        if (!show) {
            Log.i(
                TAG,
                "lid popup skipped overlay=" + canOverlay + " screenOn=" + screenOn + " locked=" + locked
            )
            return false
        }
        // 悬浮窗而不是 Activity：Android 17 上后台起 Activity 会被拦（实测 Abort background activity starts）。
        val snap = batteryDisplay(snapshot)
        if (!LidPopupPreferences.enabled(this) || DeviceSupportChannel.token(requested) != support) return false
        val shown = me.hyperpods.bridge.ui.LidPopupWindow.show(this, snap, deadline)
        if (shown) {
            val stillValid = synchronized(lidPopupLock) {
                val ok = !destroyed && popupKey(id, support) !in cancelledLidPopups &&
                    DeviceSupportChannel.token(requested) == support
                if (ok) {
                    shownLidPopupId = id
                    shownLidPopupSupport = support
                }
                ok
            }
            if (!stillValid) {
                me.hyperpods.bridge.ui.LidPopupWindow.hide()
                return false
            }
            lastLidPopupShownMs = android.os.SystemClock.elapsedRealtime()
            Log.i(TAG, "lid popup shown for ${requested.takeLast(5)}")
        }
        return shown
    }

    private fun popupToken(intent: Intent): DeviceSupportChannel.Token? =
        supportToken(intent, intent.getStringExtra(CustomLidPopupContract.EXTRA_ADDRESS))

    private fun supportToken(intent: Intent, target: String?): DeviceSupportChannel.Token? {
        val address = ConnectRequestPolicy.normalizeAddress(target) ?: return null
        val publisher = intent.getLongExtra("support_publisher", -1L)
        val session = intent.getLongExtra("support_session", -1L)
        return if (publisher < 0L || session < 0L) null else DeviceSupportChannel.Token(address, publisher, session)
    }

    private fun onOpeningProbeRequest(intent: Intent) {
        if (destroyed || intent.`package` != me.hyperpods.bridge.ModuleContract.APPLICATION_ID) return
        val address = ConnectRequestPolicy.normalizeAddress(intent.getStringExtra(FastConnectBattery.EXTRA_ADDRESS)) ?: return
        val openingAt = intent.getLongExtra(FastConnectBattery.EXTRA_OPENING_AT, 0L)
        @Suppress("DEPRECATION")
        val cancel = intent.extras?.get(FastConnectBattery.EXTRA_CANCEL) as? Boolean ?: return
        runOnServiceWorker {
            me.hyperpods.bridge.protocol.DeviceSupportChannel.replay(this@AirPodsControlService)
            withExistingBackend { it.onOpeningProbe(address, openingAt, cancel) }
        }
    }

    /** A delayed host request keeps its original admission; it cannot refresh a newer session. */
    private fun onOpeningBatteryRequest(intent: Intent) {
        val support = supportToken(intent, intent.getStringExtra(FastConnectBattery.EXTRA_ADDRESS)) ?: return
        val openingAt = intent.getLongExtra(FastConnectBattery.EXTRA_OPENING_AT, 0L)
        val cancel = intent.getBooleanExtra(FastConnectBattery.EXTRA_CANCEL, false)
        val deadline = intent.getLongExtra(FastConnectBattery.EXTRA_DEADLINE, 0L)
        runOnServiceWorker {
            me.hyperpods.bridge.protocol.DeviceSupportChannel.replay(this@AirPodsControlService)
            withExistingBackend { backend ->
                val snapshot = backend.uiSnapshot()
                if (supportFor(snapshot) != support) return@withExistingBackend
                if (cancel) {
                    backend.cancelOpeningBattery(support.address, openingAt, support)
                    return@withExistingBackend
                }
                if (openingAt > 0L) {
                    val accepted = backend.requestOpeningBattery(support.address, openingAt, deadline, support)
                    Log.i(TAG, "lid battery request probe=$accepted device=…${support.address.takeLast(5)}")
                }
                // Recheck before publication, which itself captures a fresh, admitted snapshot.
                if (DeviceSupportChannel.token(support.address) == support) publishFastConnectBattery(force = true)
            }
        }
    }

    private fun popupKey(id: String, support: DeviceSupportChannel.Token) = "$support/$id"

    private fun supportFor(snapshot: ControlUiSnapshot): DeviceSupportChannel.Token? {
        if (!snapshot.connected || !AirPodsModels.isKnown(snapshot.textValues["model_number"].orEmpty())) return null
        return DeviceSupportChannel.token(snapshot.deviceAddress)?.takeIf { it.session == snapshot.sessionId }
    }

    /** Validate queued raw reports against the current target, including intentional probe retirement. */
    private fun deliverCaseBatteryState(current: ControlUiSnapshot, captured: CaseBatteryState,
        origin: DeviceSupportChannel.Token?) {
        val reminder = caseBatteryReminder ?: return
        val active = supportFor(current)
        val retired = current.textValues["retired_case_session"]?.toLongOrNull()?.takeIf { it > 0 }
        val scope = when {
            active != null -> active.address to active.session
            !current.connected && current.linkState == LinkState.SYSTEM_ONLY.code() && retired != null ->
                current.deviceAddress to retired
            else -> null
        }
        if (scope != caseReminderScope) {
            reminder.withdraw()
            caseReminderScope = scope
        }
        if (scope == null) return
        val report = captured.observation?.takeIf {
            origin != null && origin.address == scope.first && origin.session == scope.second &&
                it.deviceAddress == origin.address && it.sessionId == origin.session &&
                (active == null || active == origin)
        }
        reminder.onBackendState(CaseBatteryState(report, current.deviceAddress,
            LinkState.fromCode(current.linkState)?.let { it != LinkState.OFFLINE } == true))
    }

    private fun batteryReadingAt(snapshot: ControlUiSnapshot) = snapshot.textValues["battery_reading_at"]?.toLongOrNull() ?: 0L

    private fun batteryReadingFresh(snapshot: ControlUiSnapshot) =
        me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(
            batteryReadingAt(snapshot), android.os.SystemClock.elapsedRealtime())

    private fun batteryDisplay(snapshot: ControlUiSnapshot): BatterySnapshotStore.Snapshot {
        val ready = supportFor(snapshot) != null
        val fresh = ready && batteryReadingFresh(snapshot)
        fun level(slot: String) = snapshot.intValues["battery_$slot"]?.takeIf { fresh && it in 0..100 } ?: -1
        val model = snapshot.textValues["model_number"].orEmpty().takeIf { ready }.orEmpty()
        return BatterySnapshotStore.Snapshot(ready, level("left"), level("right"), level("case"),
            snapshot.textValues["device_name"].orEmpty().takeIf { ready }.orEmpty(),
            snapshot.textValues["status"].orEmpty(), System.currentTimeMillis(),
            if (ready) snapshot.intValues["noise_mode"] ?: -1 else -1,
            snapshot.linkState == LinkState.SYSTEM_ONLY.code(),
            ready && AirPodsModels.of(model).supports(Capability.ADAPTIVE_AUDIO), model,
            snapshot.deviceAddress.takeIf { ready }.orEmpty())
    }

    private fun publishChargingState(snapshot: ControlUiSnapshot) {
        val support = supportFor(snapshot) ?: run {
            lastChargingStateSignature = null
            return
        }
        val fresh = batteryReadingFresh(snapshot)
        val leftOn = fresh && snapshot.booleanValues["battery_left_charging"] == true
        val rightOn = fresh && snapshot.booleanValues["battery_right_charging"] == true
        val caseOn = fresh && snapshot.booleanValues["battery_case_charging"] == true
        val model = snapshot.textValues["model_number"]
        val signature = "$support|${snapshot.deviceAddress}|$model|$leftOn|$rightOn|$caseOn"
        // While actively charging, keep refreshing Settings' freshness window. Once all three
        // slots are reported as not charging, avoid waking Settings/AMS every 10s with false/false/false.
        if (!leftOn && !rightOn && !caseOn && signature == lastChargingStateSignature) return
        if (me.hyperpods.bridge.SystemHostIdentity.uid(this, "com.android.settings") < 0) return
        sendBroadcast(support.attachTo(Intent(ACTION_CHARGING_STATE).setPackage("com.android.settings"))
            .putExtra(EXTRA_DEVICE_ADDRESS, snapshot.deviceAddress)
            .putExtra(EXTRA_MODEL_NUMBER, model)
            .putExtra(EXTRA_CHARGING_LEFT, leftOn)
            .putExtra(EXTRA_CHARGING_RIGHT, rightOn)
            .putExtra(EXTRA_CHARGING_CASE, caseOn)
            .putExtra(EXTRA_CHARGING_PUBLISHED_AT, android.os.SystemClock.elapsedRealtime())
            .putExtra(EXTRA_CHARGING_READING_AT, batteryReadingAt(snapshot))
            .putExtra(EXTRA_BATTERY_SEQUENCE, snapshot.textValues["battery_sequence"]?.toLongOrNull() ?: -1L))
        lastChargingStateSignature = signature
    }

    /** 一键补丁的自动化入口（App 内按钮走同一条 run()）。 */
    private fun registerWidgetPatchReceiver() {
        if (widgetPatchReceiver != null) return
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context?, intent: Intent?) {
                    if (intent?.action != WidgetPatchSpec.ACTION) return
                    Thread {
                        val result = runCatching { OfficialWidgetPatcher.run(this@AirPodsControlService) }
                        Log.i(TAG, "widget patch: " + (result.getOrNull()?.text() ?: result.exceptionOrNull()?.javaClass?.simpleName))
                    }.start()
                }
            }
            val filter = android.content.IntentFilter(WidgetPatchSpec.ACTION)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, WidgetPatchSpec.PERMISSION, null, android.content.Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter, WidgetPatchSpec.PERMISSION, null)
            }
            widgetPatchReceiver = receiver
        } catch (t: Throwable) {
            Log.d(TAG, "widget patch receiver: " + t.message)
        }
    }

    private fun chooseBackend(): AirPodsBackend {
        Log.i(TAG, "Using embedded ProtocolAirPodsBackend (LibrePods-derived AACP)")
        return ProtocolAirPodsBackend(applicationContext)
    }

    /** Read-only diagnostics for device verification; excludes names, addresses and serials. */
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        // 2026-10-30 首发前审查 N2：版本行与「未初始化」分支原来在 withExistingBackend 里面，
        // 而那个 helper 拿不到 backend 时**直接 return** —— 于是在最需要 dumpsys 的启动阶段，
        // dump 一个字都不打，看起来像「服务根本不存在」。挪到外面，任何时候至少有一行可读。
        writer.println("HyperPods Bridge ${me.hyperpods.bridge.BuildConfig.VERSION_NAME}")
        if (!backendHolder.isInitialized()) {
            writer.println("service=initializing")
            return
        }
        withExistingBackend { backend ->
            val modeStatus = modeState.forSnapshot(backend.uiSnapshot()).status
            writer.println("controlConnected=${backend.isConnected()}")
            writer.println("status=${modeStatus ?: backend.statusMessage()}")
            writer.println("protocolStatus=${backend.statusMessage()}")
            writer.println("modeStatus=${modeStatus ?: "none"}")
            writer.println("reportedNoiseMode=${backend.confirmedNoiseMode()}")
            writer.println("displayNoiseMode=${backend.noiseMode()}")
            val report = backend.listeningModeReadback()
            val request = modeScheduler.diagnostic
            writer.println("modeReportSession=${report.sessionId} sequence=${report.sequence} " +
                "observedAtMs=${report.observedAtMs} raw=${report.rawValue} api=${report.mode}")
            writer.println("modeRequestGeneration=${request.generation} phase=${request.phase} api=${request.mode} " +
                "requestedAtMs=${request.requestedAtMs} attemptedAtMs=${request.attemptedAtMs} " +
                "baselineSession=${request.baseline?.sessionId} baselineSequence=${request.baseline?.sequence} " +
                "transportResult=$modeWriteResult")
            val strength = backend.adaptiveStrengthReadback()
            writer.println("adaptiveStrengthLocal=${backend.adaptiveAncStrength()} " +
                "adaptiveStrengthReported=${strength.strength} strengthReportSession=${strength.sessionId} " +
                "strengthReportSequence=${strength.sequence} strengthObservedAtMs=${strength.observedAtMs}")
            writer.println("allowOff=${backend.boolFeature("allow_off")}")
            writer.println("oneBudAnc=${backend.boolFeature("one_bud_anc")}")
            writer.println("multipoint=${backend.multiDeviceEnabled()}")
            // Read one live snapshot: peerHolds in the state digest is a user
            // policy, not evidence that the other device is currently playing.
            val peerSnapshot = backend.uiSnapshot()
            writer.println("peerOccupancy=${peerSnapshot.textValues["peer_occupancy"] ?: "unknown"}")
            writer.println("peerPhase=${peerSnapshot.textValues["peer_phase"] ?: "unknown"}")
            writer.println("peerLocalCall=${peerSnapshot.booleanValues["peer_local_call"]?.toString() ?: "unknown"}")
            // 连接诊断（复核 L3/L4）：这四个值以前没有任何消费者，现在进 dump，
            // 下次 K159/U1 探针可以直接读「为什么没连/停在哪一步」。
            writer.println("linkDropReason=${backend.linkDropReasonCode()} " +
                "controlRecoveryAttempts=${backend.controlRecoveryAttempts()} " +
                "controlRecoveryStopped=${backend.controlRecoveryStopped()} " +
                "controlBlockedByUser=${backend.controlBlockedByUser()}")
            // 随时可看的一行状态快照（不必等状态转换）：与 logcat 的 HyperPods/State 同源。
            writer.println("state=" + backend.stateDigest("dump"))
            backend.connectionTrace().forEach { writer.println("connectionTrace=$it") }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Exported starts may establish FGS, but cannot initialize the protocol backend.
        // 2026-10-30 首发前审查：这里是**主线程**，抛一次就是整个 App 进程崩；同一个函数在
        // onBind 里一直是有兜底的（runCatching），只有这条路径漏了 —— 补齐成同一强度。
        val ok = runCatching { startAsForeground() }.getOrElse {
            Log.e(TAG, "startAsForeground threw on the main thread", it)
            false
        }
        if (!ok) {
            Log.e(TAG, "Failed to enter foreground — stop self to avoid crash loop")
            stopSelf()
            return START_NOT_STICKY
        }
        // Exported starts keep the service alive; diagnostic extras use InternalControlService.
        if (intent == null && !backendHolder.isInitialized() && restartState.getBoolean("active", false)) {
            // System recreation, not an exported command. The private relay performs the
            // ordinary same-UID isServiceReady activation without a media/connect request.
            runCatching { startService(Intent(this, InternalControlService::class.java)) }
                .onFailure { Log.w(TAG, "sticky control activation failed", it) }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? {
        // Binding returns only the guarded Binder; it never starts protocol work.
        Log.i(TAG, "onBind from ${intent?.action}")
        if (!foregroundStarted) {
            val foreground = runCatching { startAsForeground() }.getOrDefault(false)
            // 绑定时前台化失败不能只是一行 runCatching：服务不在前台就会被随时回收，
            // 而后面的控制失败看起来像"随机没反应"。持久失败位已由 startAsForeground 写入
            // （ForegroundServiceHealth），这里至少让日志能对上这条路径。
            if (!foreground) Log.w(TAG, "onBind: foreground start failed; the service may be reclaimed")
        }
        return binder
    }

    /** 仅为拒绝日志的可读性；查询失败不影响判定结果。 */
    private fun callerPackages(uid: Int): String = runCatching {
        packageManager.getPackagesForUid(uid)?.joinToString(",") ?: "?"
    }.getOrElse { "?" }

    /**
     * 融合设备中心与 crossdeviceservice 共用 uid；不能写死，也不持有本模块签名。
     * 仅信任系统预装宿主及其更新包，包名本身不授予控制和设备信息读取权限。
     * 最近成功的 uid 只用于日志去重，每次事务仍复核已安装包，防止旧 uid 被复用。
     */
    @Volatile private var hubUidCache: Int? = null
    /** 解析失败按 [HUB_UID_RETRY_MS] 重试，启动早期暂时缺包不会永久拒绝宿主。 */
    @Volatile private var hubUidRetryAtMs = 0L

    private fun extraTrustedUids(): Set<Int> {
        val cached = hubUidCache
        // Recheck the installed owner: a removed host's UID can later belong to an ordinary app.
        val now = android.os.SystemClock.elapsedRealtime()
        val retryAt = hubUidRetryAtMs
        if (now < retryAt) return emptySet()
        val resolved = me.hyperpods.bridge.SystemHostIdentity.uid(this, "com.milink.service")
        if (resolved > 0) {
            hubUidCache = resolved
            hubUidRetryAtMs = 0L
            if (cached != resolved) Log.i(TAG, "hub uid trusted for control: $resolved")
            return setOf(resolved)
        }
        hubUidCache = null
        hubUidRetryAtMs = now + HUB_UID_RETRY_MS
        Log.w(TAG, "system hub identity unresolved (com.milink.service); hub controls refused for now")
        return emptySet()
    }

    override fun onDestroy() {
        synchronized(notificationPublicationLock) {
            destroyed = true
            restartState.edit().remove("active").apply()
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { manager?.cancel(NOTIFICATION_ID) }
            runCatching { manager?.cancel(LOW_BATTERY_NOTIFICATION_ID) }
        }
        if (me.hyperpods.bridge.preferences.LocalPreferenceChanges.listener === localPreferenceImportListener)
            me.hyperpods.bridge.preferences.LocalPreferenceChanges.listener = null
        if (HostEvidenceWrites.onChanged === hostEvidenceListener) HostEvidenceWrites.onChanged = null
        me.hyperpods.bridge.protocol.AppBleBatteryStore.onChanged = null
        me.hyperpods.bridge.protocol.AppBleBatteryStore.onLidObserved = null
        peerIsland.stop()
        synchronized(widgetSnapshotLock) {
            BatterySnapshotStore.invalidate(this)
        }
        // 服务停止 = 真实收尾：按最后发布过的地址清，探针待命（support 已为 null）也要清。
        synchronized(feedPublicationLock) {
            val lastAddress = publishedBatteryAddress.ifEmpty {
                publishedBatterySupport?.address.orEmpty()
            }
            if (lastAddress.isNotEmpty()) {
                me.hyperpods.bridge.protocol.SecurityCenterBatteryFeed.clear(
                    this, lastAddress, publishedBatterySupport)
            }
            publishedBatterySupport = null
            publishedBatteryAddress = ""
            lastFeed = null
            lastAppStateSignature = null
            lastChargingStateSignature = null
            stateHandler.removeCallbacks(widgetKeepFresh)
            publishWidgetCharge()
        }
        headCoordinator?.close()
        headCoordinator = null
        CaseBatteryAlertPreferences.preferences(this).unregisterOnSharedPreferenceChangeListener(caseAlertListener)
        LidPopupPreferences.preferences(this).unregisterOnSharedPreferenceChangeListener(lidPopupListener)
        getSharedPreferences("hyperpods_session", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(accessListener)
        caseBatteryReminder?.close()
        caseBatteryReminder = null
        caseDisconnectReceiver?.let { runCatching { unregisterReceiver(it) } }
        caseDisconnectReceiver = null
        stateReader.shutdown()
        backendHolder.close()
        stateHandler.removeCallbacksAndMessages(null)
        modeScheduler.clear("destroyed")
        noiseIntentRegistry.clear()
        stateRequestReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            stateRequestReceiver = null
        }
        selfRequestReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            selfRequestReceiver = null
        }
        notificationStrengthReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            notificationStrengthReceiver = null
        }
        notificationStrengthAccepted = null
        screenStateReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            screenStateReceiver = null
        }
        a2dpProbeReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            a2dpProbeReceiver = null
        }
        lidPopupReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            lidPopupReceiver = null
        }
        widgetPatchReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            widgetPatchReceiver = null
        }
        synchronized(lidPopupLock) {
            shownLidPopupId = null
            shownLidPopupSupport = null
        }
        runCatching { me.hyperpods.bridge.ui.LidPopupWindow.hide() }
        callbacks.kill()
        uiSurfaceOwners.clear()
        foregroundStarted = false
        super.onDestroy()
    }

    /**
     * @return false if FGS could not start (e.g. missing BLUETOOTH_CONNECT runtime grant).
     */
    private fun startAsForeground(): Boolean {
        // 2026-10-30：建 channel 与建通知原本在 try **之外**——那里的异常不是「前台化失败」，
        // 而是直接摔到调用方（onStartCommand 在主线程 → 进程崩）。挪进来一起按失败处理。
        val notification: Notification = try {
            ensureNotificationChannels()
            buildServiceNotification()
        } catch (t: Throwable) {
            Log.e(TAG, "foreground notification build failed", t)
            recordForegroundStart(ok = false)
            return false
        }
        return try {
            // targetSdk 35 + connectedDevice requires runtime BLUETOOTH_CONNECT (etc.)
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            foregroundStarted = true
            recordForegroundStart(ok = true)
            true
        } catch (t: Throwable) {
            foregroundStarted = false
            // 权限缺失是最常见的那一种，单独一句话，方便用户照着自检卡去授权。
            if (t is SecurityException) {
                Log.e(TAG, "startForeground SecurityException — grant Bluetooth permission first", t)
            } else {
                Log.e(TAG, "startForeground failed", t)
            }
            recordForegroundStart(ok = false)
            false
        }
    }

    /**
     * 把"前台服务起没起来"落成**持久**状态（2026-10-20 审查 OI-K72）。
     *
     * 原来失败只有一行 `Log.e` + `stopSelf()`：用户看到的是「常驻通知没了、控制全没了」，
     * 而 App 里没有任何一处能解释为什么 —— 典型的静默失效（本项目六大坑之一）。
     * 现在写一个时间戳，`ui/DailyReadiness` 会把它变成「连接与排障」自检卡上的一行红字；
     * 判据（多久算旧、成功是否覆盖失败）在 [ForegroundServiceHealth] 里，可脱 Android 单测。
     *
     * 失败本身也要 try 住：这一步只是"让失败可见"，绝不能因为写不进 prefs 就把服务带崩。
     */
    private fun recordForegroundStart(ok: Boolean) {
        runCatching {
            val now = System.currentTimeMillis()
            val editor = getSharedPreferences(
                ForegroundServiceHealth.PREFS_NAME,
                MODE_PRIVATE
            ).edit()
            if (ok) {
                editor.putLong(ForegroundServiceHealth.KEY_OK_AT, now)
                    .remove(ForegroundServiceHealth.KEY_FAILED_AT)
            } else {
                editor.putLong(ForegroundServiceHealth.KEY_FAILED_AT, now)
            }
            editor.apply()
        }.onFailure { t ->
            Log.w(TAG, "could not persist foreground-service health", t)
        }
    }
    private fun notificationCard(): NotificationCardState =
        withBackendSnapshot(NotificationCardState()) { backend ->
            notificationCard(stateCapture.capture(backend))
        }

    private fun enrichUiSnapshot(snapshot: ControlUiSnapshot): ControlUiSnapshot =
        EnhancementAccess.state(this).append(PassiveBatterySnapshot.append(this,
            HostCapabilityEvidence.append(this, NativeHubAvailability.append(this, snapshot))))
            .serviceValues(snapshot.textValues[ControlUiSnapshot.STATUS].orEmpty(),
                CaseBatteryAlertPreferences.enabled(this), LidPopupPreferences.enabled(this),
                LidIslandPreferences.enabled(this), PeerIslandPreferences.enabled(this))

    private fun notificationCard(frame: ServiceStateCapture.Frame): NotificationCardState {
        // NotificationCardRenderer only uses NativeHubAvailability's runtime_native_hub_state plus
        // frame.ui core fields; skip unrelated HostCapabilityEvidence/PassiveBatterySnapshot IPCs.
        val snapshot = NativeHubAvailability.append(this, frame.ui)
        val operation = frame.mode.operation
        val pending = operation.target.takeIf { operation.pending }
        val phase = NotificationPresentation.phaseOf(
            systemOnlyLink = snapshot.linkState == LinkState.SYSTEM_ONLY.code(),
            connected = snapshot.connected,
            nowMs = android.os.SystemClock.elapsedRealtime(),
            connectingUntilMs = connectingUntilMs,
            modeFailureUntilMs = frame.mode.failureUntilMs,
            pendingMode = pending,
            systemLinkObserved = LinkState.fromCode(snapshot.linkState) != null)
        val card = NotificationCardState.from(snapshot, phase, pending)
        val accepted = notificationStrengthAccepted
        return if (accepted != null && accepted.appliesTo(snapshot)) {
            card.copy(adaptiveStrength = accepted.value, strengthSent = true)
        } else {
            notificationStrengthAccepted = null
            card
        }
    }

    private fun buildServiceNotification(): Notification =
        NotificationCardRenderer(this).build(notificationCard(), CHANNEL_ID)

    /**
     * 常驻通知内容已固定（B1a/D-18）：只有文案与点击落点会变，电量刷新不再重画。
     * 失败重试仍走 runCatching —— 渲染/发布失败不能把 dispatchState 一起带走。
     */
    private fun notifyServiceState() {
        if (android.os.Looper.myLooper() != stateHandler.looper) return notifyServiceState(null)
        readState { backend ->
            val frame = stateCapture.capture(backend)
            postFrame(frame) { notifyServiceState(frame) }
        }
    }

    @Synchronized
    private fun notifyServiceState(frame: ServiceStateCapture.Frame?) {
        if (destroyed || !backendHolder.isInitialized()) return
        runCatching {
            val card = frame?.let(::notificationCard) ?: notificationCard()
            val renderer = NotificationCardRenderer(this)
            val signature = renderer.repaintSignature(card)
            if (signature == lastNotificationSignature) return
            val notification = renderer.build(card, CHANNEL_ID)
            val manager = getSystemService(NotificationManager::class.java) ?: return
            synchronized(notificationPublicationLock) {
                if (destroyed) return
                manager.notify(NOTIFICATION_ID, notification)
                lastNotificationSignature = signature
            }
        }.onFailure { Log.w(TAG, "notifyServiceState: build/notify failed", it) }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        notifyServiceState()
    }

    /**
     * 低电量提醒是**第二条**通知（静默、可划掉），与前台常驻那条分开：
     * 常驻通知承担连接态与模式动作，不该被一次电量提醒改写成别的内容。
     * 判定本身是纯函数 [LowBatteryAlert]；这里只负责"什么时候发、什么时候收"。
     */
    /** 重启恢复「已提醒过」的记忆；过期（6h）或没有断连回调兜底时不能无限期压掉新提醒。 */
    private fun restoreLowBatteryMemory() {
        runCatching {
            val prefs = getSharedPreferences(ALERTS_PREFS_NAME, MODE_PRIVATE)
            val stored = LowBatteryPersistence.decode(prefs.getString(KEY_LOW_BATTERY_NOTIFIED, null))
            val thresholds = LowBatteryPersistence.decodeThresholds(
                prefs.getString(KEY_LOW_BATTERY_THRESHOLDS, null), stored)
            val at = prefs.getLong(KEY_LOW_BATTERY_NOTIFIED_AT, 0L)
            val fresh = LowBatteryPersistence.shouldRestore(stored, at, LowBatteryPersistence.nowMs())
            val address = ConnectRequestPolicy.normalizeAddress(
                prefs.getString(KEY_LOW_BATTERY_ADDRESS, null))
            if (fresh.isNotEmpty() && address != null) {
                // Startup is not an observed disconnect. Adopt only after this same device
                // is admitted and has fresh battery data; a different device cannot inherit it.
                restoredLowBatteryMemory = RestoredLowBatteryMemory(address, fresh,
                    thresholds.filterKeys { it in fresh }, at)
                Log.i(TAG, "restored low-battery notice memory pending current device")
            } else if (stored.isNotEmpty()) {
                persistLowBatteryMemory(emptySet())
            }
        }.onFailure { Log.w(TAG, "could not restore low-battery memory", it) }
    }

    private fun persistLowBatteryMemory(
        notified: Set<Int>,
        thresholds: Map<Int, Int> = lowBatteryThresholds
    ) {
        runCatching {
            getSharedPreferences(ALERTS_PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_LOW_BATTERY_NOTIFIED, LowBatteryPersistence.encode(notified))
                .putString(KEY_LOW_BATTERY_THRESHOLDS,
                    LowBatteryPersistence.encodeThresholds(thresholds.filterKeys { it in notified }))
                .putString(KEY_LOW_BATTERY_ADDRESS, lowBatteryAddress.takeIf { notified.isNotEmpty() })
                .putLong(
                    KEY_LOW_BATTERY_NOTIFIED_AT,
                    if (notified.isEmpty()) 0L else LowBatteryPersistence.nowMs()
                )
                .apply()
        }.onFailure { Log.w(TAG, "could not persist low-battery memory", it) }
    }

    @Synchronized
    private fun onLowBatteryDisconnected(address: String) {
        val target = ConnectRequestPolicy.normalizeAddress(address) ?: return
        val pendingMatches = restoredLowBatteryMemory?.address == target
        val activeMatches = lowBatteryAddress == target
        if (!pendingMatches && !activeMatches) return
        if (pendingMatches) restoredLowBatteryMemory = null
        if (activeMatches) {
            lowBatteryAddress = null
            lowBatteryShown = emptySet()
            lowBatteryVisible = emptySet()
            lowBatteryThresholds = emptyMap()
            lastLowBatteryText = null
        }
        persistLowBatteryMemory(emptySet())
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(LOW_BATTERY_NOTIFICATION_ID) }
    }

    @Synchronized
    private fun refreshLowBatteryNotification() {
        withExistingBackend { backend -> refreshLowBatteryNotification(backend.uiSnapshot()) }
    }

    @Synchronized
    private fun refreshLowBatteryNotification(snapshot: ControlUiSnapshot) {
        if (destroyed || !backendHolder.isInitialized()) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val display = batteryDisplay(snapshot)
        val connected = display.connected
        val epoch = connectionEpoch.get()
        if (!connected) {
            lowBatteryEpoch = epoch
            if (lowBatteryShown.isNotEmpty() || lowBatteryVisible.isNotEmpty() ||
                lowBatteryThresholds.isNotEmpty() || lastLowBatteryText != null) {
                lowBatteryShown = emptySet()
                lowBatteryVisible = emptySet()
                lowBatteryThresholds = emptyMap()
                lastLowBatteryText = null
                persistLowBatteryMemory(emptySet())
                runCatching { nm.cancel(LOW_BATTERY_NOTIFICATION_ID) }
            }
            return
        }
        val address = ConnectRequestPolicy.normalizeAddress(snapshot.deviceAddress) ?: return
        val pending = restoredLowBatteryMemory
        val restored = pending?.takeIf { it.address == address }?.let {
            LowBatteryPersistence.shouldRestore(it.notified, it.notifiedAtMs, LowBatteryPersistence.nowMs())
        }.orEmpty()
        val restoredThresholds = pending?.takeIf { it.address == address && restored.isNotEmpty() }
            ?.thresholds?.filterKeys { it in restored }.orEmpty()
        // Admission can precede the first battery packet. Do not turn that startup
        // unknown into a visible-state change that would re-post a dismissed alert.
        if (restored.isNotEmpty() && !batteryReadingFresh(snapshot)) return
        restoredLowBatteryMemory = null
        if (pending != null || epoch != lowBatteryEpoch || address != lowBatteryAddress) {
            lowBatteryEpoch = epoch
            lowBatteryAddress = address
            lowBatteryShown = restored
            lowBatteryVisible = restored
            lowBatteryThresholds = restoredThresholds
            lastLowBatteryText = null
            if (restored.isEmpty()) persistLowBatteryMemory(emptySet(), emptyMap())
        }
        val state = LowBatteryAlert.next(
            shown = lowBatteryShown,
            // M1（今日改动整体复核）：低电量提醒也必须走统一的电量新鲜度判据，
            // 否则读数停了 20 分钟后所有界面显示「—」，提醒却还按旧读数挂着。
            levelLeft = display.left,
            levelRight = display.right,
            chargingLeft = snapshot.booleanValues["battery_left_charging"] == true,
            chargingRight = snapshot.booleanValues["battery_right_charging"] == true,
            connected = true,
            shownThresholds = lowBatteryThresholds
        )
        // Compare tiers too: 20 -> 10 -> 5 updates one stable notification without a new sound.
        if (state.notified == lowBatteryShown && state.visible == lowBatteryVisible &&
            state.thresholds == lowBatteryThresholds) return
        // 电量恢复可以结束旧周期；新耳机的提醒记忆只在 notify 成功后加入。
        // 权限/渠道关闭或发送失败时，保留已经成功提醒且仍在低电量周期内的记忆。
        val retained = lowBatteryShown.intersect(state.notified)
        if (retained != lowBatteryShown) {
            lowBatteryShown = retained
            lowBatteryThresholds = lowBatteryThresholds.filterKeys { it in retained }
            persistLowBatteryMemory(retained, lowBatteryThresholds)
        }
        if (!state.show) {
            lowBatteryVisible = emptySet()
            lastLowBatteryText = null
            runCatching { nm.cancel(LOW_BATTERY_NOTIFICATION_ID) }
            return
        }
        ensureNotificationChannels()
        runCatching {
            if (!nm.areNotificationsEnabled() ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    nm.getNotificationChannel(LOW_BATTERY_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE)) return
            // Only the fixed 20 / 10 / 5% tier appears here; live readings within a tier do not republish.
            val text = state.visible.groupBy { state.thresholds.getValue(it) }
                .toSortedMap(compareByDescending { it })
                .entries.joinToString(" · ") { (threshold, buds) ->
                    val names = buds.sorted().joinToString("、") { getString(LowBatteryAlert.budNameRes(it)) }
                    getString(R.string.notification_low_battery_text, names, threshold)
                }
            if (text == lastLowBatteryText && state.notified == lowBatteryShown &&
                state.thresholds == lowBatteryThresholds) return
            val notification = buildLowBatteryNotification(text)
            synchronized(notificationPublicationLock) {
                if (destroyed) return
                nm.notify(LOW_BATTERY_NOTIFICATION_ID, notification)
                lowBatteryShown = state.notified
                lowBatteryVisible = state.visible
                lowBatteryThresholds = state.thresholds
                lastLowBatteryText = text
                persistLowBatteryMemory(state.notified, state.thresholds)
            }
        }.onFailure { Log.w(TAG, "low-battery notification failed; will retry", it) }
    }

    private fun buildLowBatteryNotification(text: CharSequence): Notification =
        NotificationCompat.Builder(this, LOW_BATTERY_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_low_battery_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    2,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()

    /** 两个渠道都幂等创建；通知可能在前台服务起来之前就被要求画（绑定创建的路径）。 */
    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    LOW_BATTERY_CHANNEL_ID,
                    getString(R.string.notification_channel_battery),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun dispatchState(appRequest: String? = null) {
        readState { backend ->
            val frame = stateCapture.capture(backend)
            postFrame(frame) { publishState(frame, appRequest) }
        }
    }

    private fun publishState(frame: ServiceStateCapture.Frame, appRequest: String?) {
        val snapshot = frame.device
        val hidePopup = synchronized(lidPopupLock) {
            if (shownLidPopupSupport != null && supportFor(snapshot) != shownLidPopupSupport) {
                shownLidPopupId = null
                shownLidPopupSupport = null
                true
            } else false
        }
        if (hidePopup) me.hyperpods.bridge.ui.LidPopupWindow.hide()
        val n = callbacks.beginBroadcast()
        try {
            for (i in 0 until n) {
                try {
                    pushTo(callbacks.getBroadcastItem(i), frame.ui)
                } catch (t: Throwable) {
                    Log.w(TAG, "callback failed", t)
                }
            }
        } finally {
            callbacks.finishBroadcast()
        }
        sendAppState(appRequest, snapshot)
        // 充电状态单独发给设置页：OS4 上系统 AirCore 的充电位是全 0，电量旁的闪电
        // 只能由设置页用我们这份真实数据自己画。
        try {
            publishChargingState(snapshot)
        } catch (t: Throwable) {
            Log.d(TAG, "charging broadcast: ${t.message}")
        }
        publishFastConnectBattery(snapshot, force = false)
        peerIsland.update(snapshot)
        if (screenInteractive()) publishWidgetState(snapshot)
        notifyServiceState(frame)
        refreshLowBatteryNotification(snapshot)
    }

    /**
     * The native fast-connect sheet takes its battery from the fast-connect host process, which
     * cannot see our AACP session — see [FastConnectBattery]. Publish on every state change and on
     * the charging tick, so a host restart (Bluetooth toggled) is caught within one tick.
     */
    private fun publishFastConnectBattery(force: Boolean = false) {
        withExistingBackend { backend -> publishFastConnectBattery(backend.uiSnapshot(), force) }
    }

    private fun publishFastConnectBattery(snapshot: ControlUiSnapshot, force: Boolean) {
        synchronized(feedPublicationLock) {
            if (destroyed || !backendHolder.isInitialized()) return
            val support = supportFor(snapshot)
            val now = android.os.SystemClock.elapsedRealtime()
            // 真实断连（linkState OFFLINE）、或同一地址已经被**另一个会话**接管时丢掉保留读数；
            // 探针让出（控制租约撤销、没有新会话）时保留。
            val leaseHolder = snapshot.deviceAddress.takeIf { it.isNotEmpty() }
                ?.let { DeviceSupportChannel.token(it) }
            val newerSessionOwnsTarget = support == null && leaseHolder != null &&
                leaseHolder.session != snapshot.sessionId
            if (snapshot.linkState == LinkState.OFFLINE.code() || newerSessionOwnsTarget) lastFeed = null
            // 会话在 → 现场读数；会话已让出（探针收尾）→ 仍新鲜的保留读数。
            val feed = if (support != null) {
                RetainedBatteryFeed(snapshot.deviceAddress, snapshot.textValues["model_number"].orEmpty(),
                    snapshot.intValues["battery_left"] ?: -1, snapshot.intValues["battery_right"] ?: -1,
                    snapshot.intValues["battery_case"] ?: -1,
                    snapshot.booleanValues["battery_left_charging"] == true,
                    snapshot.booleanValues["battery_right_charging"] == true,
                    snapshot.booleanValues["battery_case_charging"] == true,
                    batteryReadingAt(snapshot)).also { lastFeed = it }
            } else {
                val expectedAddress = snapshot.deviceAddress
                val expectedModel = snapshot.textValues["model_number"].orEmpty()
                lastFeed?.takeIf {
                    it.isFresh(now) &&
                        (expectedAddress.isEmpty() || it.address.equals(expectedAddress, true)) &&
                        (expectedModel.isEmpty() || it.model == expectedModel)
                }
            }
            try {
                // 只有目标换了/没了才清；探针让出后读数租约还在，不清。
                publishedBatteryAddress.takeIf { it.isNotEmpty() && !it.equals(feed?.address.orEmpty(), true) }
                    ?.let {
                        me.hyperpods.bridge.protocol.SecurityCenterBatteryFeed.clear(this, it, publishedBatterySupport)
                        publishedBatterySupport = null
                        publishedBatteryAddress = ""
                    }
                if (support != null) {
                    val values = snapshot.intValues
                    val flags = snapshot.booleanValues
                    FastConnectBattery.publish(this, snapshot.deviceAddress,
                        values["battery_left"] ?: -1, values["battery_right"] ?: -1, values["battery_case"] ?: -1,
                        flags["battery_left_charging"] == true, flags["battery_right_charging"] == true,
                        flags["battery_case_charging"] == true, force = force,
                        modelNumber = snapshot.textValues["model_number"].orEmpty(),
                        readingAtMs = batteryReadingAt(snapshot), support = support)
                }
                if (feed != null && feed.readingAtMs > 0L) {
                    // 手机管家的接收器是进程起来才注册的，早先那包广播会丢。
                    // 跟充电补推走同一拍（亮屏且连着时约 10 秒），晚注册也能接到；
                    // 读数租约只在读数 TTL 内有效，重复发同一包不会续命。
                    me.hyperpods.bridge.protocol.SecurityCenterBatteryFeed.publish(this, feed.address,
                        feed.left, feed.right, feed.case,
                        readingAtMs = feed.readingAtMs, model = feed.model, support = support, force = force)
                    publishedBatteryAddress = feed.address
                    publishedBatterySupport = support
                }
            } catch (t: Throwable) {
                Log.d(TAG, "fast-connect battery publish: ${t.message}")
            }
            publishWidgetCharge(snapshot, force = force)
        }
    }
    /**
     * 给桌面官方「电池」小组件送一个布尔：耳机是不是在充电。
     *
     * 那份 MAML 已被本模块打过补丁（`visibility` 里加了 `#hpCharge` 条件），
     * 没有这个广播时角标保持隐藏 —— 发不出去只影响角标，不影响电量数字。
     */
    private fun publishWidgetCharge(snapshot: ControlUiSnapshot? = null, force: Boolean = false) {
        synchronized(feedPublicationLock) {
            if (destroyed && snapshot != null) return
            val now = android.os.SystemClock.elapsedRealtime()
            val wallNow = System.currentTimeMillis()
            val support = snapshot?.let(::supportFor)
            // 探针让出后控制租约没了，但保留读数还在：角标跟着读数走，别比数字先消失。
            val retained = lastFeed?.takeIf { it.isFresh(now) }
            val ready = EnhancementAccess.active(this) && (support != null || retained != null)
            val readingAt = when {
                support != null -> snapshot?.let(::batteryReadingAt) ?: 0L
                retained != null -> retained.readingAtMs
                else -> 0L
            }
            val fresh = readingAt > 0L && now - readingAt in 0 until WIDGET_CHARGE_TTL_MS
            val feedRemaining = me.hyperpods.bridge.protocol.WidgetBatteryFreshness.remainingMs(readingAt, now)
            val leaseRemaining = support?.let(DeviceSupportChannel::remainingLeaseMs) ?: 0L
            val remaining = if (!ready) 0L else if (support != null) minOf(feedRemaining, leaseRemaining) else feedRemaining
            val validUntil = if (remaining > 0L) wallNow + remaining else 0L
            // 有会话时读现场快照；探针让出后快照里的电量已清空，只能读保留读数。
            val live = support != null
            val left = fresh && remaining > 0L &&
                (if (live) snapshot?.booleanValues?.get("battery_left_charging") == true else retained?.leftCharging == true)
            val right = fresh && remaining > 0L &&
                (if (live) snapshot?.booleanValues?.get("battery_right_charging") == true else retained?.rightCharging == true)
            val caseCharging = fresh && remaining > 0L &&
                (if (live) snapshot?.booleanValues?.get("battery_case_charging") == true else retained?.caseCharging == true)
            val model = if (live) snapshot?.textValues?.get("model_number").orEmpty() else retained?.model.orEmpty()
            val artId = me.hyperpods.bridge.ui.AppleDeviceArt.id(if (ready) model else "")
            if (!widgetChargeGate.shouldPublish(ready, left, right, caseCharging, artId, validUntil, wallNow, force = force, live = live)) {
                return
            }
            try {
                me.hyperpods.bridge.protocol.WidgetHostBroadcasts.send(this,
                    Intent(WidgetChargeContract.ACTION)
                        .putExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, if (left) 1 else 0)
                        .putExtra(WidgetChargeContract.EXTRA_CHARGE_RIGHT, if (right) 1 else 0)
                        .putExtra(WidgetChargeContract.EXTRA_CHARGE_CASE, if (caseCharging) 1 else 0)
                        .putExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, validUntil)
                        .putExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC,
                            WidgetChargeContract.validUntilSec(validUntil))
                        .putExtra(WidgetChargeContract.EXTRA_ART_ID, artId)
                )
            } catch (t: Throwable) {
                Log.d(TAG, "widget charge broadcast: " + t.javaClass.simpleName)
            }
        }
    }

    /**
     * Publishes the shared snapshot still read by connection diagnostics and the hub launcher
     * (the Quick Settings tile that used to read it was removed in B1b/D-16).
     * The official battery widget uses the separate system feed and MAML path.
     */
    private fun publishWidgetState() {
        try {
            val lease = backendHolder.acquireExisting()
            if (lease == null) publishWidgetState(null)
            else lease.use { publishWidgetState(it.backend.uiSnapshot()) }
        } catch (t: Throwable) {
            Log.d(TAG, "widget refresh: ${t.message}")
        }
    }

    private fun publishWidgetState(snapshot: ControlUiSnapshot?) {
        try {
            val display = snapshot?.let(::batteryDisplay)
            synchronized(widgetSnapshotLock) {
                if (destroyed) return
                if (display == null) {
                    lastWidgetSnapshotKey = null
                    lastWidgetSnapshotWriteMs = 0L
                    BatterySnapshotStore.invalidate(this)
                } else {
                    val key = "${display.connected}|${display.left}|${display.right}|${display.caseBatt}|" +
                        "${display.name}|${display.status}|${display.mode}|${display.systemLinkUp}|" +
                        "${display.supportsAdaptive}|${display.modelNumber}|${display.deviceAddress}"
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (key == lastWidgetSnapshotKey && now - lastWidgetSnapshotWriteMs in 0L until 300_000L) {
                        return
                    }
                    BatterySnapshotStore.write(
                        this,
                        connected = display.connected,
                        left = display.left, right = display.right, caseBatt = display.caseBatt,
                        name = display.name, status = display.status, mode = display.mode,
                        systemLinkUp = display.systemLinkUp, supportsAdaptive = display.supportsAdaptive,
                        modelNumber = display.modelNumber, deviceAddress = display.deviceAddress
                    )
                    lastWidgetSnapshotKey = key
                    lastWidgetSnapshotWriteMs = now
                }
            }
            // 2026-11-13 B1b：QS 磁贴已取消，这里不再 nudge SystemUI 的 TileService
            // （原来每 30s 一次 requestListeningState 只为了刷新那张磁贴）。
        } catch (t: Throwable) {
            Log.d(TAG, "widget refresh: ${t.message}")
        }
    }

    private fun pushTo(cb: IAirPodsCallback) {
        withExistingBackend { backend -> pushTo(cb, stateCapture.capture(backend).ui) }
    }

    private fun pushTo(cb: IAirPodsCallback, snapshot: ControlUiSnapshot) {
        val display = batteryDisplay(snapshot)
        cb.onStateChanged(
            display.connected,
            display.mode,
            display.left, display.right, display.caseBatt,
            snapshot.booleanValues["ear_detection"] == true,
            snapshot.booleanValues["conversation"] == true,
            // 断连时回调里也不带旧名字：与 getDeviceName() 同一口径，避免注入页/别的客户端拿到上一会话的设备名。
            display.name,
            display.status
        )
        // 三态单独一条（追加的回调方法），老客户端不认识也不会崩 —— oneway 调用不会阻塞服务。
        LinkState.fromCode(snapshot.linkState)?.let { state -> runCatching { cb.onLinkState(state.code()) } }
    }

    /** App-private optional extras; the existing Settings charging broadcast is unchanged. */
    private fun sendAppState(request: String? = null) {
        withExistingBackend { backend -> sendAppState(request, backend.uiSnapshot()) }
    }

    private fun sendAppState(request: String?, snapshot: ControlUiSnapshot) {
        val ready = supportFor(snapshot) != null
        val fresh = ready && batteryReadingFresh(snapshot)
        val session = snapshot.sessionId
        fun value(key: String) = snapshot.intValues[key]?.takeIf { ready } ?: -1
        fun battery(key: String) = snapshot.intValues[key]?.takeIf { fresh && it in 0..100 } ?: -1
        fun sequence(key: String) = snapshot.textValues[key]?.toLongOrNull()?.takeIf { ready } ?: 0L
        val batterySequence = sequence("battery_sequence")
        val batteryLeft = battery("battery_left")
        val batteryRight = battery("battery_right")
        val batteryCase = battery("battery_case")
        val chargingLeft = fresh && snapshot.booleanValues["battery_left_charging"] == true
        val chargingRight = fresh && snapshot.booleanValues["battery_right_charging"] == true
        val chargingCase = fresh && snapshot.booleanValues["battery_case_charging"] == true
        val strengthSequence = sequence("strength_sequence")
        val strengthObservedAt = sequence("strength_observed_at")
        val strengthValue = value("strength_value")
        val signature = "${snapshot.deviceAddress}|$ready|$fresh|$session|$batterySequence|" +
            "$batteryLeft|$batteryRight|$batteryCase|$chargingLeft|$chargingRight|$chargingCase|" +
            "$strengthSequence|$strengthObservedAt|$strengthValue"
        if (request == null && signature == lastAppStateSignature) return
        lastAppStateSignature = signature
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName).apply {
            putExtra(EXTRA_DEVICE_ADDRESS, snapshot.deviceAddress)
            putExtra(EXTRA_APP_STATE_REQUEST, request)
            putExtra(EXTRA_BATTERY_SESSION, session)
            putExtra(EXTRA_BATTERY_SEQUENCE, batterySequence)
            putExtra(EXTRA_BATTERY_LEFT, batteryLeft)
            putExtra(EXTRA_BATTERY_RIGHT, batteryRight)
            putExtra(EXTRA_BATTERY_CASE, batteryCase)
            putExtra(EXTRA_CHARGING_LEFT, chargingLeft)
            putExtra(EXTRA_CHARGING_RIGHT, chargingRight)
            putExtra(EXTRA_CHARGING_CASE, chargingCase)
            putExtra(EXTRA_STRENGTH_SESSION, session)
            putExtra(EXTRA_STRENGTH_SEQUENCE, strengthSequence)
            putExtra(EXTRA_STRENGTH_OBSERVED_AT, strengthObservedAt)
            putExtra(EXTRA_STRENGTH_VALUE, strengthValue)
        })
    }

    companion object {
        const val EXTRA_DEVICE_ADDRESS = "deviceAddress"
        const val EXTRA_MODEL_NUMBER = "modelNumber"
        const val EXTRA_APP_STATE_REQUEST = "appStateRequest"
        const val EXTRA_BATTERY_SESSION = "batterySession"
        const val EXTRA_BATTERY_SEQUENCE = "batterySequence"
        const val EXTRA_BATTERY_LEFT = "batteryLeft"
        const val EXTRA_BATTERY_RIGHT = "batteryRight"
        const val EXTRA_BATTERY_CASE = "batteryCase"
        const val EXTRA_STRENGTH_SESSION = "strengthSession"
        const val EXTRA_STRENGTH_SEQUENCE = "strengthSequence"
        const val EXTRA_STRENGTH_OBSERVED_AT = "strengthObservedAt"
        const val EXTRA_STRENGTH_VALUE = "strengthValue"
        private const val TAG = BridgeApp.TAG
        private const val NOTIFICATION_ID = 42
        /** 麦克风模式：0 自动 / 1 始终右 / 2 始终左（与 `ProtocolSession` 的 `coerceIn(0, 2)` 同一口径）。 */
    private const val MIC_MODE_MIN = 0
    private const val MIC_MODE_MAX = 2

    /** 耳机柄按几次：0 单击 / 1 双击 / 2 三击。 */
    private const val STEM_PRESS_TYPE_MIN = 0
    private const val STEM_PRESS_TYPE_MAX = 2

    /** 按键动作：0 播放暂停 … 4 聆听模式（与 `ProtocolSession.STEM_CYCLE` 同一口径）。 */
    private const val STEM_ACTION_MIN = 0
    private const val STEM_ACTION_MAX = 4

    /** 通知内容点击的 requestCode（与桌面小部件的 0 区分，见 buildServiceNotification）。 */

    /** 官方「设备电量」探针：A2DP 连上广播与取值口径。 */
    private const val A2DP_CONNECTION_STATE_CHANGED =
        "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
    private const val HEADSET_CONNECTION_STATE_CHANGED =
        "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED"
    private const val EXTRA_A2DP_STATE = "android.bluetooth.profile.extra.STATE"
    private const val A2DP_STATE_CONNECTED = 2

    /** 两次探针之间的最短间隔（连上+亮屏可能连着来，别每次都唤醒耳机）。 */
    private const val PROBE_MIN_INTERVAL_MS = 60_000L

    /**
     * 控制待命（系统链路在、无会话）时保活桌面读数的节奏：比 10 分钟 TTL 短一点，
     * 只在亮屏且读数缺失/过期时开一次有界探针，读到就自然让出 —— 不常驻唤醒耳机。
     */
    private const val WIDGET_KEEPFRESH_MS = 9 * 60 * 1000L

    /** 电量读数的最长有效期；展示还受当前接管授权期限限制。 */
    private const val WIDGET_CHARGE_TTL_MS = me.hyperpods.bridge.protocol.WidgetBatteryFreshness.TTL_MS

    /** 常驻服务那条 channel。**对外可见**：App 的自检卡要查它是否被单独关掉。 */
    internal const val FOREGROUND_CHANNEL_ID = "hyperpods_bridge"
    private const val CHANNEL_ID = FOREGROUND_CHANNEL_ID
        private const val LOW_BATTERY_NOTIFICATION_ID = 43
        /** 低电量提醒的 channel；自检卡也要查它是否被单独关掉（复核 M3）。 */
        internal const val LOW_BATTERY_CHANNEL_ID = "hyperpods_battery"
        /** 低电量提醒去重的持久化（复核 L3）；与前台服务健康位分开一份。 */
        private const val ALERTS_PREFS_NAME = "hyperpods_alerts"
        private const val KEY_LOW_BATTERY_NOTIFIED = "low_battery_notified"
        private const val KEY_LOW_BATTERY_THRESHOLDS = "low_battery_thresholds"
        private const val KEY_LOW_BATTERY_NOTIFIED_AT = "low_battery_notified_at_ms"
        private const val KEY_LOW_BATTERY_ADDRESS = "low_battery_address"

        /** 失败文案钉多久：够用户从通知栏看一眼，又不至于让过期的失败看起来像当前状态。 */
        private const val MODE_FAILURE_NOTICE_MS = 8_000L

        /** 「正在连接…」最长展示：够慢速重连走完，超时就老实写「未连接」。 */
        private const val CONNECT_NOTICE_MS = 15_000L

    /** 「正在连接…」的重绘去重间隔：只挡住连点，不再吞掉 5 分钟内第二次手动重连。 */
    private const val CONNECT_NOTICE_RETAP_MS = 3_000L

    /** 融合设备中心 uid 解析失败后的重试间隔（失败不缓存，见 extraTrustedUids）。 */
    private const val HUB_UID_RETRY_MS = 30_000L

        const val ACTION_STATE_CHANGED = "me.hyperpods.bridge.STATE_CHANGED"
        /** 充电状态（左/右/仓）发给 com.android.settings，用于画电量旁的闪电。 */
        const val ACTION_CHARGING_STATE = "me.hyperpods.bridge.CHARGING_STATE"

        /** 充电位广播的签名级权限（挑刺第 15 轮）；声明见 AndroidManifest.xml。 */
        const val CHARGING_PERMISSION = ModuleContract.CHARGING_STATE_PERMISSION
        /** 设置页请求立刻推一次状态（注册接收器晚于状态变化时用）。 */
        const val ACTION_REQUEST_STATE = "me.hyperpods.bridge.REQUEST_STATE"
        const val EXTRA_CHARGING_PUBLISHED_AT = "chargingPublishedAt"
        const val EXTRA_CHARGING_READING_AT = "chargingReadingAt"
        const val EXTRA_CHARGING_LEFT = "chargingLeft"
        const val EXTRA_CHARGING_RIGHT = "chargingRight"
        const val EXTRA_CHARGING_CASE = "chargingCase"
        const val ACTION_BIND = "me.hyperpods.bridge.action.BIND_CONTROL"
    }
}



