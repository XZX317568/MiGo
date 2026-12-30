/*
 * HyperPods standalone protocol session.
 * Connection / control patterns derived from LibrePods AirPodsService + AACPManager (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 */
package me.hyperpods.bridge.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.data.AirPodsNotifications
import me.hyperpods.bridge.protocol.data.BatteryComponent
import me.hyperpods.bridge.protocol.data.BatteryStatus
import me.hyperpods.bridge.protocol.data.toDiagnosticHex
import me.hyperpods.bridge.protocol.transparency.*
import me.hyperpods.bridge.protocol.routing.mayAttachAudioForControl
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Owns lifecycle, physical identity and event admission for the single AACP session.
 * Settings, transport and media coordinate through the same state/monitor, not copied truth.
 * PSM 4097 + UUID from LibrePods AirPodsService.connectToSocket.
 */
class ProtocolSession(private val appContext: Context) {

    private val state = SessionState()
    private val settings get() = state.settings
    private val aacp = AACPManager()
    private val headTracking = HeadTrackingController(aacp::sendStartHeadTracking, aacp::sendStopHeadTracking)
    private val running by state::running
    /** 用户/服务希望连接循环在跑（stop() 清除）；看门狗只在这个意图仍成立时重启。 */
    private var desiredRunning by state::desiredRunning
    /** 同一次故障里看门狗已经重启过几次（成功连上后归零）。 */
    private var watchdogRestarts by state::watchdogRestarts
    private val connectionPolicy by state::connectionPolicy
    private val reportedBooleanFeatures by state::reportedBooleanFeatures
    private var pendingAudioTakeover: AudioTakeoverRequest? by state::pendingAudioTakeover
    private var takeoverGeneration by state::takeoverGeneration
    private var controlReady by state::controlReady
    @Volatile private var runtimeHost = RuntimeHostEvidence()
    private var lastRuntimeProbeAt = -1L
    private var runtimeProbeBudget = 3
    private var runtimeEnvironmentEpoch = 0L
    private val runtimeProbeLock = Any()
    private var runtimeWatch: RuntimeHostBridge.Watch? = null
    private var runtimeWatchSession = -1L
    private var runtimeRevision = 0L
    private var enhancementPreferenceListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val enhancementsPaused: Boolean get() =
        me.hyperpods.bridge.service.SystemEnhancementPreferences.paused(appContext)
    private val enhancementAccess: me.hyperpods.bridge.service.EnhancementAccess.State get() =
        me.hyperpods.bridge.service.EnhancementAccess.state(appContext)

    private val preciseRoutingAvailable: Boolean get() = enhancementAccess.active &&
        RuntimeHostBridge.permitted(appContext) && runtimeHost.preciseRoutingReady == true
    private val earPlaybackAvailable: Boolean get() =
        RuntimeHostBridge.permitted(appContext) && runtimeHost.earPlaybackReady == true
    private val multipointAvailable: Boolean get() = runtimeHost.vendorIdReady == true &&
        preciseRoutingAvailable && RuntimeCapabilities.validLocalAddress(localMac)
    val multiDeviceDesired: Boolean get() = state.multiDeviceDesired

    /** Rendering reads permission and observed host state without opening a connection. */
    private fun runtimeCapabilities(): RuntimeCapabilities {
        val permitted = RuntimeHostBridge.permitted(appContext)
        return RuntimeCapabilities.capture(
            connected = connected && permitted,
            identityConfirmed = confirmedControlReady,
            readbackObserved = (appBatterySnapshot.sequence > 0 && listOf(appBatterySnapshot.left.level,
                appBatterySnapshot.right.level, appBatterySnapshot.case.level).any { it in 0..100 }) ||
                listeningModeReadback.mode >= 0 || reportedBooleanFeatures.isNotEmpty(),
            host = if (permitted) runtimeHost else RuntimeHostEvidence(),
            localAddress = if (permitted) localMac else "", now = android.os.SystemClock.elapsedRealtime(),
            enhancementsPaused = enhancementsPaused, enhancementEntitled = true)
    }

    /** Connection worker only. A reply is scoped to the generation that requested it. */
    private fun refreshRuntimeEnvironment() {
        synchronized(runtimeProbeLock) {
            val generation = synchronized(pendingControls) {
                if (!running.get()) return
                if (!RuntimeHostBridge.permitted(appContext)) {
                    invalidateRuntimeEnvironment()
                    return
                }
                ensureRuntimeWatch()
                val now = android.os.SystemClock.elapsedRealtime()
                if ((earPlaybackAvailable && (!enhancementAccess.active || multipointAvailable)) || runtimeProbeBudget <= 0) return
                if (lastRuntimeProbeAt >= 0 && now - lastRuntimeProbeAt in 0 until 30_000L) return
                lastRuntimeProbeAt = now
                runtimeProbeBudget--
                runtimeWatch?.request() // bounded retries also recover a late host receiver
                Triple(controlSessionId, runtimeEnvironmentEpoch, runtimeRevision)
            }
            val observed = RuntimeHostBridge.query(appContext)
            synchronized(pendingControls) {
                if (!running.get() || controlSessionId != generation.first ||
                    runtimeEnvironmentEpoch != generation.second || runtimeRevision != generation.third ||
                    !RuntimeHostBridge.permitted(appContext)) return
                applyRuntimeEvidence(observed)
            }
        }
    }

    /** Caller owns pendingControls. Old physical-session callbacks never update a new session. */
    private fun ensureRuntimeWatch() {
        if (!running.get() || !RuntimeHostBridge.permitted(appContext)) return
        if (runtimeWatch != null && runtimeWatchSession == controlSessionId) return
        runtimeWatch?.close()
        val session = controlSessionId
        val environment = runtimeEnvironmentEpoch
        val order = RuntimeObservationOrder()
        val watch = RuntimeHostBridge.Watch(appContext) { source, sequence, evidence ->
            synchronized(pendingControls) {
                if (source !== runtimeWatch || session != controlSessionId ||
                    environment != runtimeEnvironmentEpoch || !running.get()) return@synchronized
                if (!RuntimeHostBridge.permitted(appContext)) {
                    invalidateRuntimeEnvironment()
                    return@synchronized
                }
                if (order.accept(sequence)) applyRuntimeEvidence(evidence)
            }
        }
        runtimeWatchSession = session
        runtimeWatch = watch
        watch.request()
    }

    private fun applyRuntimeEvidence(evidence: RuntimeHostEvidence) {
        runtimeRevision++
        runtimeHost = evidence
        localMac = resolveLocalMac()
        if (currentTransparencyKey() == null) transparencyTuning.invalidate()
        mediaCoordinator.refreshRuntimeCapabilities()
        notifyState()
    }

    private fun invalidateRuntimeEnvironment(preserveEarPlayback: Boolean = false) {
        runtimeEnvironmentEpoch++
        runtimeRevision++
        val previous = runtimeWatch
        runtimeWatch = null
        runtimeWatchSession = -1L
        previous?.close()
        runtimeHost = if (preserveEarPlayback) RuntimeHostEvidence(
            observedAtElapsedMs = runtimeHost.observedAtElapsedMs, earPlaybackReady = runtimeHost.earPlaybackReady)
        else RuntimeHostEvidence()
        localMac = ""
        lastRuntimeProbeAt = -1L
        runtimeProbeBudget = 3
        transparencyTuning.invalidate()
        mediaCoordinator.refreshRuntimeCapabilities()
        notifyState()
    }

    /**
     * 会话代次：每次新的 AACP socket 会话建立 / 停止时自增。排队动作带上入队时的代次，
     * 出队时按 [ControlSubmitPolicy.isSameSession] 校验，防止「断开又重连」后把上一会话的
     * 设置动作串到当前会话（或另一台设备）上。
     */
    private var controlSessionId: Long by state::controlSessionId
    private val listeningReports by state::listeningReports
    val listeningModeReadback: ListeningModeReadback
        get() = listeningReports.snapshot(controlSessionId)
    private val strengthReports by state::strengthReports

    val adaptiveStrengthReadback: AdaptiveStrengthReadback
        get() = strengthReports.snapshot(controlSessionId)

    private var appBatteryReport by state::appBatteryReport
    /** Not normalized by display-slot fallback, and never restored from disk. */
    var caseBatteryObservation: me.hyperpods.bridge.backend.CaseBatteryObservation?
        get() = state.caseBatteryObservation
        private set(value) { state.caseBatteryObservation = value }
    private var caseBatterySequence by state::caseBatterySequence
    /** The same normalized report supplies the App snapshot and legacy battery fields. */
    val appBatterySnapshot: me.hyperpods.bridge.backend.AppBatterySnapshot
        get() = appBatteryReport.forSession(controlSessionId)

    /** 排队中的设置动作：记住入队时的会话代次与目标设备地址，出队时对账。 */

    private val pendingControls by state::pendingControls

    /** Admission uses current physical identity and observed environment, never a display cache. */
    private fun currentTransparencyKey(): TransparencySessionKey? {
        if (!confirmedControlReady || modelNumber != "A3049" || enhancementsPaused ||
            !RuntimeHostBridge.permitted(appContext) ||
            runtimeHost.vendorIdReady != true) return null
        val address = connectedDeviceAddress
        if (address.isBlank()) return null
        return TransparencySessionKey(address.uppercase(java.util.Locale.ROOT), controlSessionId)
    }

    private val transparencyTuning = TransparencyTuningHost(
        authority = object : TransparencyAuthority {
            override fun current(): TransparencySessionKey? = synchronized(pendingControls) {
                currentTransparencyKey()
            }
            override fun executeIfCurrent(key: TransparencySessionKey, action: () -> Unit): Boolean =
                synchronized(pendingControls) {
                    if (currentTransparencyKey() != key) false else { action(); true }
                }
        },
        channels = { key -> ClassicTransparencyChannel(appContext, key) }
    )

    /** Listener runs under the AACP monitor; consumers should post work to their own event loop. */
    fun setHeadTrackingListener(listener: ((HeadTrackingSample) -> Unit)?) = synchronized(pendingControls) {
        headTracking.listener = listener
    }

    fun headTrackingState(): HeadTrackingState = synchronized(pendingControls) {
        val source = aacp.audioSource
        val sourceKnown = source != null && source.type != AACPManager.Companion.AudioSourceType.NONE &&
            localMac.isNotEmpty()
        val sourceLocal = sourceKnown && source!!.mac.replace('-', ':').equals(localMac.replace('-', ':'), true)
        val wearMask = if (!earStateInitialized) 0 else
            (if (state.leftInEar) 1 else 0) or (if (state.rightInEar) 2 else 0)
        headTracking.observe(HeadTrackingState(
            address = connectedDeviceAddress,
            sessionId = controlSessionId,
            ready = running.get() && connected && controlReady && state.identityHandshakeComplete && AirPodsModels.isKnown(modelNumber) &&
                socket?.isConnected == true,
            worn = wearMask != 0 && (leftStablyWorn || rightStablyWorn),
            localAudio = sourceLocal,
            peerBusy = (sourceKnown && !sourceLocal) || state.peerAudio.remote,
            support = currentModel().supports(Capability.HEAD_GESTURES),
        ), wearMask)
    }

    /** Tracking never requests a connection, ownership, audio routing or playback. */
    fun startHeadTracking(address: String, sessionId: Long): Boolean = synchronized(pendingControls) {
        val current = headTrackingState()
        current.sessionId == sessionId && current.address.equals(address, true) && headTracking.start(current)
    }

    fun stopHeadTracking(address: String, sessionId: Long) = synchronized(pendingControls) {
        headTracking.stop(address, sessionId)
    }

    private fun handleHeadTracking(packet: ByteArray) {
        headTracking.receive(packet, headTrackingState(), android.os.SystemClock.elapsedRealtime())
    }

    /** The reader, settings submissions and physical-session changes use this same monitor.
     * Local remembered settings intentionally remain available before firmware readback.
     * No transport/media operation or active-connect request belongs in this capture.
     */
    fun uiSnapshot(): me.hyperpods.bridge.backend.ControlUiSnapshot = synchronized(pendingControls) {
        val admitted = uiConnected
        val runtime = runtimeCapabilities()
        val battery = if (admitted) appBatterySnapshot else me.hyperpods.bridge.backend.AppBatterySnapshot()
        val strength = if (admitted) adaptiveStrengthReadback else AdaptiveStrengthReadback()
        val verificationAddress = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
        val displayAddress = verificationAddress.ifBlank { prefs.getString(KEY_DEVICE_MAC, "").orEmpty() }.uppercase()
        val remembered = me.hyperpods.bridge.backend.RememberedDevicePresentation.select(displayAddress,
            prefs.getString(KEY_DEVICE_MAC, "").orEmpty(), prefs.getString(KEY_DEVICE_NAME, "").orEmpty(),
            prefs.getString(KEY_VERIFIED_MODEL, "").orEmpty(),
            prefs.getString("$KEY_DEVICE_NAME:$displayAddress", null),
            prefs.getString("$KEY_VERIFIED_MODEL:$displayAddress", null))
        val batteryFresh = admitted && BatteryFreshness.isFresh(lastBatteryReadingAtMs,
            android.os.SystemClock.elapsedRealtime())
        me.hyperpods.bridge.backend.ControlUiSnapshot(
            controlSessionId, android.os.SystemClock.elapsedRealtime(), verificationAddress,
            admitted, linkStateCode(admitted) ?: me.hyperpods.bridge.backend.ControlUiSnapshot.UNREAD_LINK_STATE,
            mapOf("device_name" to if (admitted) deviceName.ifEmpty { "AirPods" } else "",
                "model_number" to if (admitted) modelNumber else "",
                "display_device_name" to if (admitted) deviceName else remembered.name,
                "display_model_number" to if (admitted) modelNumber else remembered.model,
                "model_name" to if (admitted) currentModel().name else "",
                "firmware" to if (admitted) firmwareVersion else "",
                "serial" to if (admitted) serialNumber else "", "status" to statusMessage,
                "battery_reading_at" to (if (admitted) lastBatteryReadingAtMs else 0L).toString(),
                "battery_sequence" to battery.sequence.toString(),
                "retired_case_session" to state.retiredCaseSession.toString(),
                "strength_sequence" to strength.sequence.toString(),
                "strength_observed_at" to strength.observedAtMs.toString(),
                "wear_observed_at" to (if (admitted) state.wearObservedAtMs else 0L).toString(),
                "preference_owner" to boundSettingsAddress.orEmpty(),
                    "preference_target" to preferenceTarget(),
                    "peer_occupancy" to state.peerAudio.occupancy,
                "peer_name" to state.peerAudio.name, "peer_phase" to state.peerAudio.phase,
                "peer_generation" to state.peerAudio.generation.toString()) + runtime.textValues() +
                settingsController.settingStatusFields(verificationAddress),
            mapOf("ear_detection" to earDetection, "conversation" to conversational,
                "adaptive_volume" to adaptiveVolume, "case_connected" to (admitted && isCaseConnected),
                "in_case_tone" to inCaseToneEnabled, "hearing_aid" to hearingAidEnabled,
                "multi_device" to multiDeviceDesired, "multi_device_active" to (admitted && multiDeviceEnabled),
                "control_blocked_by_user" to controlBlockedByUser,
                "enhancements_paused" to enhancementsPaused,
                "system_enhancements_active" to enhancementAccess.active,
                "automatic_audio_return" to state.automaticAudioReturn,
                "auto_connect" to automaticConnectionEnabled,
                "eq_enabled" to customEqEnabled,
                "peer_visible" to (admitted && multiDeviceEnabled && state.peerAudio.visible),
                "peer_can_return" to (admitted && state.peerAudio.canReturn),
                "peer_local_call" to state.peerAudio.localCall,
                "source_call" to (admitted && headsetCall()),
                "peer_local_audio_unavailable" to state.peerAudio.localAudioUnavailable,
                "notification_battery_fresh" to batteryFresh,
                "wear_left" to (admitted && state.wearReportLeft),
                "wear_right" to (admitted && state.wearReportRight),
                "battery_left_charging" to battery.left.charging,
                "battery_right_charging" to battery.right.charging,
                "battery_case_charging" to battery.case.charging),
            mapOf("noise_mode" to if (admitted) uiNoiseMode else -1, "adaptive_strength" to adaptiveAncStrength,
                "confirmed_noise_mode" to if (admitted) confirmedNoiseMode else -1,
                "strength_value" to strength.strength,
                "battery_left" to battery.left.level, "battery_right" to battery.right.level,
                "battery_case" to battery.case.level,
                "mic_mode" to if (admitted && micModeKnown) micMode else -1,
                "press_hold_left" to pressHoldLeft, "press_hold_right" to pressHoldRight,
                "stem_single" to stemPressAction(0), "stem_double" to stemPressAction(1),
                "stem_triple" to stemPressAction(2), "long_press_modes" to longPressNoiseModes,
                "chime_volume" to toneVolume, "in_case_tone_volume" to inCaseToneVolume,
                "eq_low" to customEqLow, "eq_mid" to customEqMid, "eq_high" to customEqHigh) +
                listOfNotNull(state.identityResult?.let { "identity_result" to it }).toMap() + runtime.intValues(),
            BoolFeature.entries.associate { it.id to boolFeature(it.id) } +
                (SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN to state.automaticAudioReturn),
            ChoiceFeature.entries.associate { it.id to choiceFeature(it.id) })
            .let { snapshot ->
                me.hyperpods.bridge.backend.CaseBatteryProvenance.appendReport(
                    snapshot, if (admitted) caseBatteryObservation else null)
            }
    }

    /** Published readings belong to this admission and are withdrawn when it ends. */
    private var batteryFeedAddress by state::batteryFeedAddress
    private var batteryFeedSupport: DeviceSupportChannel.Token? = null
    private var batteryFeedSessionId = -1L

    /**
     * Explicit controls wait for the handshake; opening/refreshing a page never calls this.
     *
     * **断连禁发**（2026-10-11）：未连接时立即以 ERR_NOT_CONNECTED 失败 —— 不排队、不因设置动作
     * 触发重连。连接只由显式 `requestConnect` / 接管连接发起。判定见 [ControlSubmitPolicy]。
     */
    internal fun submitControl(key: String, queueWhileHandshaking: Boolean = true, action: () -> Int): Int =
        synchronized(pendingControls) {
            if (key == "setChoiceFeature:crown_rotation") return@synchronized AirPodsResult.ERR_UNSUPPORTED
            // 判定 + 捕获会话代次/目标 + 入队必须在**同一把锁**里完成：否则「判定已连接」与
            // 「真正入队」之间一旦断连（会话代次已变），这条设置就会挂到错误的会话上。
            when (ControlSubmitPolicy.decideSubmit(connected, controlReady, queueWhileHandshaking)) {
                ControlSubmitPolicy.SubmitDecision.RUN_NOW -> {
                    connectionPolicy.noteControlRequested(android.os.SystemClock.elapsedRealtime())
                    action()
                }

                ControlSubmitPolicy.SubmitDecision.REJECT_NOT_CONNECTED -> {
                    Log.i(TAG, "submitControl($key) 拒绝：未连接（断连禁发，不因设置动作重连）")
                    AirPodsResult.ERR_NOT_CONNECTED
                }
                ControlSubmitPolicy.SubmitDecision.REJECT_NOT_READY -> AirPodsResult.ERR_NOT_READY

                // 已连接但握手未完成：只排队等**当前**这次握手，绝不 requestImmediateAttempt/start ——
                // 否则「检查通过后断连又恢复」就会变成设置动作触发了重连。
                ControlSubmitPolicy.SubmitDecision.QUEUE -> {
                    connectionPolicy.noteControlRequested(android.os.SystemClock.elapsedRealtime())
                    pendingControls[key] = PendingControl(controlSessionId, airPodsDevice?.address, action)
                    AirPodsResult.OK
                }
            }
        }

    // A socket/session pair owns admission until its mandatory writes finish. Another reader
    // or handshake callback may observe the same identity, but must not replay those writes.
    private var admissionInFlight: Pair<BluetoothSocket, Long>? = null
    private val transport: AacpSessionTransport<BluetoothSocket> by lazy { createTransport() }
    private val socket: BluetoothSocket? get() = transport.socket

    private fun createTransport(): AacpSessionTransport<BluetoothSocket> = AacpSessionTransport(pendingControls,
        BluetoothSessionSocketIo(), AacpHandshakeWire(aacp),
        object : SessionTransportHost<BluetoothSocket> {
            override fun isCurrent(socket: BluetoothSocket, sessionId: Long) =
                isCurrentControlSession(socket, sessionId)
            override fun claimOwnership() = mayAttachCurrentAudio()
            override fun isAdmitted(socket: BluetoothSocket, sessionId: Long) =
                isCurrentControlSession(socket, sessionId) && controlReady && AirPodsModels.isKnown(modelNumber)
            override fun onReady(socket: BluetoothSocket, sessionId: Long) =
                onTransportReady(socket, sessionId)
            override fun onPacket(socket: BluetoothSocket, sessionId: Long, packet: ByteArray) {
                val receivedAt = if (packet.getOrNull(4)?.toInt() == 0x04)
                    android.os.SystemClock.elapsedRealtime() else 0L
                synchronized(pendingControls) {
                    if (!isCurrentControlSession(socket, sessionId)) return
                    admitIncoming(packet, receivedAt)
                }
                // INFORMATION may complete identity, but its parser is called under the owner
                // monitor. Do not retain that monitor across the physical admission writes.
                tryControlAdmission(socket, sessionId)
            }
            override fun onFailure(socket: BluetoothSocket, sessionId: Long,
                reason: LinkDropReason, message: String) =
                failCurrentControlSession(socket, sessionId, reason, when (reason) {
                    LinkDropReason.CONNECT_FAILED -> appContext.getString(R.string.connection_handshake_failed)
                    LinkDropReason.CONTROL_EOF -> appContext.getString(R.string.connection_control_disconnected)
                    else -> message
                })
        })
    /** Active A2DP device for multipoint connect/disconnect. */
    private var airPodsDevice: BluetoothDevice? by state::airPodsDevice
    /** Public Bluetooth address or current host evidence; empty while unavailable. */
    private var localMac: String by state::localMac
    private var otherDeviceTookOver: Boolean by state::otherDeviceTookOver

    /**
     * 是否已知**对端（iPad 等）正持有音频**（OI-C12）。
     *
     * 与 [otherDeviceTookOver] 的区别：那个表示"我们让出了所有权（yield）"，语义被多处逻辑使用；
     * 这个只用来回答"要不要**自动**发 OWNS=1"，避免动到既有 yield 逻辑。
     * 会话内由 AACP `audio source` 响应更新，并**跨会话持久化**（页面一开就握手，那时还读不到音源，
     * 只能靠上一次会话记住的状态来避免"第一下就抢"）。
     */
    private var peerHoldsAudio: Boolean by state::peerHoldsAudio
    /** Uptime of the last headset-initiated drop, for reconnect latency logging. */
    private var lastDropAtMs: Long by state::lastDropAtMs

    /**
     * Consecutive ACL checks that reported "not connected" while the AACP socket still claimed
     * to be up. A BluetoothSocket never notices the peer going away, so without this the loop can
     * sit in the idle branch for minutes while battery/control are dead (135s in the 09-29 log).
     */
    private var aclMissStreak by state::aclMissStreak

    /** Page-timeout aware sleep policy for [tryConnectLoop] (see ConnectRetryPolicy). */
    private val connectRetryPolicy by state::connectRetryPolicy
    private val connectionWake = ConnectionWakeSignal()
    private var localUiWakeObserver: AutoCloseable? = null

    /**
     * 空闲退避（用户 2026-10-04 报障的后半段）。
     *
     * 看门狗那条路已经会静默，但**应用侧的连接循环**仍在戳：耳机放仓里时它每几秒试一次，
     * 每次都把耳机唤醒、还让系统弹「正在连接…」面板（实测打开设置页那几分钟里 ~10s 一轮）。
     * 这里按"最后一次已知的稳定佩戴 = 一只都没戴上"判定空闲：连续 [IDLE_AFTER_FAILS] 次连不上
     * 就把重试放慢到 [IDLE_RETRY_MS] 一次；用户戴上耳机后系统会自己连回来，
     * 而打开设置页 / 主动操作会调 [requestImmediateAttempt] 立刻试一次。
     */
    private val IDLE_AFTER_FAILS = 3
    private val IDLE_RETRY_MS = 120_000L

    /** 连续失败次数（连上即清零），用于上面的空闲退避。 */
    private var failedConnectAttempts by state::failedConnectAttempts

    /** 外部（设置页/用户）要求立刻重试一次，跳过剩下的等待。 */
    private var immediateAttempt by state::immediateAttempt
    /** Protected by pendingControls, from attempt ownership until every early return. */
    private var connectInProgress by state::connectInProgress

    /**
     * 立刻重试一次（带 30 秒去重）。
     *
     * 去重是必须的：设置页一次加载会绑三次服务（150/500/1000ms 三轮注入），
     * 不去重就会连着戳三次，每次都吃一次 5 秒页超时 —— 那正是我们要消灭的抖动。
     */
    fun requestImmediateAttempt() {
        synchronized(pendingControls) {
            state.retiredCaseSession = 0L
            clearEarlyLidClosed()
            val wakeFromSleep = clearCaseSleepHidden()
            val now = android.os.SystemClock.elapsedRealtime()
            connectionPolicy.request(now)
            if (!multipointAvailable) runtimeProbeBudget = maxOf(runtimeProbeBudget, 1)
            immediateAttempt = true
            connectionWake.signal(state.connectLoopGeneration)
            mediaCoordinator.syncPeerHoldsAudioToBridge()
            if (wakeFromSleep) notifyState()
        }
    }

    /** A selected paired device is only an identification candidate, even after a previous rejection. */
    @SuppressLint("MissingPermission")
    fun requestConnectDevice(address: String): Int {
        val target = address.trim().uppercase()
        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(target)) return AirPodsResult.ERR_INVALID_ARG
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            appContext.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return AirPodsResult.ERR_PERMISSION
        val device = try {
            val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
                ?: return AirPodsResult.ERR_NOT_READY
            if (!adapter.isEnabled) return AirPodsResult.ERR_NOT_READY
            adapter.bondedDevices.firstOrNull { it.address.equals(target, true) }
                ?: return AirPodsResult.ERR_INVALID_ARG
        } catch (_: SecurityException) { return AirPodsResult.ERR_PERMISSION }
        catch (_: RuntimeException) { return AirPodsResult.ERR_NOT_READY }
        synchronized(pendingControls) {
            clearEarlyLidClosed()
            openingProbes.disconnect(android.os.SystemClock.elapsedRealtime())
            LidIdentity.forgetOtherTarget(appContext, target)
            applySavedConnectionPreferences(target)
            closeSocket()
            clearBatteryFeed()
            airPodsDevice = device
            state.selectedAddress = target
            state.rejectedAddresses.remove(target)
            state.rejectionMessage = ""
            clearRejectedPairing(appContext, target)
            // Retire the previous target's link observation before granting the new request.
            // Otherwise B's first ACL=false looks like A disconnecting and clears B's request.
            updateSystemLink(null, targetChanged = true)
            requestImmediateAttempt()
            statusMessage = appContext.getString(R.string.connection_checking_selected_model)
        }
        start()
        notifyState()
        return AirPodsResult.OK
    }

    var deviceName: String
        get() = state.deviceName
        private set(value) { synchronized(pendingControls) { state.deviceName = value } }
    var connected: Boolean
        get() = state.connected
        set(value) { synchronized(pendingControls) { state.connected = value } }

    /** Public connection truth: this socket passed both identification and its handshake. */
    val confirmedControlReady: Boolean
        get() = synchronized(pendingControls) {
            running.get() && connected && controlReady && state.identityHandshakeComplete &&
                AirPodsModels.isKnown(modelNumber) && socket?.isConnected == true
        }

    /**
     * 系统蓝牙链路（ACL）是否还连着我们这台耳机。
     *
     * **只用于如实显示**（"系统已连接 · 控制待命" vs "未连接"），不参与任何鉴权判定 ——
     * 见 [LinkTruth] 的说明：控制通道断掉不等于耳机断开。
     */
    val systemLinkUp: Boolean
        get() = state.systemLinkObservation == true

    /** Presentation/service connection truth: hides a confirmed case-sleep (0x03) session without closing L2CAP. */
    val uiConnected: Boolean
        get() = synchronized(pendingControls) { confirmedControlReady && !state.caseSleepHidden }

    fun observedLinkState(): Int? = synchronized(pendingControls) {
        linkStateCode(uiConnected)
    }

    private fun earlyLidClosedActive(now: Long): Boolean {
        val target = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
        return EarlyLidClosePolicy.isHoldActive(
            state.earlyLidClosedAddress, target, state.earlyLidClosedUntilMs, now
        )
    }

    private val caseSleepHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val caseSleepGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var caseSleepArmedSession: Long = -1L

    private fun cancelCaseSleepCheck() {
        caseSleepGeneration.incrementAndGet()
        caseSleepArmedSession = -1L
    }

    private fun clearCaseSleepHidden(): Boolean {
        cancelCaseSleepCheck()
        if (!state.caseSleepHidden) return false
        state.caseSleepHidden = false
        state.caseSleepHiddenAtMs = 0L
        return true
    }

    private fun isCaseSleepCandidate(): Boolean {
        val battery = appBatterySnapshot
        return EarlyLidClosePolicy.caseSleepCandidate(
            sessionReady = confirmedControlReady,
            caseConnected = isCaseConnected,
            leftBud = state.leftBud,
            rightBud = state.rightBud,
            leftCharging = battery.left.charging,
            rightCharging = battery.right.charging,
            leftKnown = battery.left.level in 0..100,
            rightKnown = battery.right.level in 0..100,
            musicActive = mediaActions.isMusicActive(),
            inCall = headsetCall(),
        )
    }

    private fun evaluateCaseSleepDisconnect() {
        val notifyNow = synchronized(pendingControls) {
            if (!running.get() || !isCaseSleepCandidate()) {
                return@synchronized clearCaseSleepHidden()
            }
            if (state.caseSleepHidden) return@synchronized false
            val expectedSession = controlSessionId
            if (caseSleepArmedSession == expectedSession) return@synchronized false
            val expectedAddress = airPodsDevice?.address?.uppercase().orEmpty()
            if (expectedAddress.isEmpty()) return@synchronized false
            val gen = caseSleepGeneration.incrementAndGet()
            caseSleepArmedSession = expectedSession
            caseSleepHandler.postDelayed({
                if (caseSleepGeneration.get() != gen) return@postDelayed
                val changed = synchronized(pendingControls) {
                    if (caseSleepGeneration.get() != gen || !running.get()) return@synchronized false
                    if (controlSessionId != expectedSession) return@synchronized false
                    val current = airPodsDevice?.address?.uppercase().orEmpty()
                    if (current.isEmpty() || current != expectedAddress || !isCaseSleepCandidate()) {
                        return@synchronized clearCaseSleepHidden()
                    }
                    caseSleepArmedSession = -1L
                    if (state.caseSleepHidden) return@synchronized false
                    state.caseSleepHidden = true
                    state.caseSleepHiddenAtMs = android.os.SystemClock.elapsedRealtime()
                    Log.i(TAG, "case sleep (0x03) + both buds in case + idle -> hidden offline (L2CAP retained for instant reopen)")
                    true
                }
                if (changed) notifyState()
            }, EarlyLidClosePolicy.CASE_SLEEP_DEBOUNCE_MS)
            false
        }
        if (notifyNow) {
            Log.i(TAG, "case sleep ended -> instant UI restore")
            notifyState()
        }
    }

    private fun clearEarlyLidClosed(address: String? = null) {
        if (address == null || state.earlyLidClosedAddress.equals(address, true)) {
            state.earlyLidClosedAddress = ""
            state.earlyLidClosedUntilMs = 0L
        }
    }

    fun onVerifiedLidState(targetAddress: String, lidOpen: Boolean, observedAtMs: Long) {
        val normalized = targetAddress.trim().uppercase()
        if (normalized.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(pendingControls) {
            if (!running.get()) return
            val current = airPodsDevice?.address?.uppercase()
                ?: state.selectedAddress.uppercase().ifEmpty {
                    prefs.getString(KEY_DEVICE_MAC, "").orEmpty().uppercase()
                }
            if (current.isEmpty() || current != normalized) return
            if (lidOpen) {
                if (state.earlyLidClosedAddress.equals(normalized, true)) {
                    clearEarlyLidClosed(normalized)
                    Log.i(TAG, "verified lid open -> cleared early close hold")
                    connectionWake.signal(state.connectLoopGeneration)
                }
                return
            }
            val battery = appBatterySnapshot
            val leftKnown = battery.left.level in 0..100
            val rightKnown = battery.right.level in 0..100
            val leftInCase = EarlyLidClosePolicy.budInCase(state.leftBud, battery.left.charging, leftKnown)
            val rightInCase = EarlyLidClosePolicy.budInCase(state.rightBud, battery.right.charging, rightKnown)
            val shouldClose = EarlyLidClosePolicy.shouldDisconnect(
                sameTarget = current == normalized,
                sessionReady = confirmedControlReady,
                caseConnected = isCaseConnected,
                lidOpen = false,
                leftInCase = leftInCase,
                rightInCase = rightInCase,
                musicActive = mediaActions.isMusicActive(),
                inCall = headsetCall(),
                observedAtMs = observedAtMs,
                nowMs = now,
                sessionStartedAtMs = state.controlSessionStartedAtMs,
            )
            if (!shouldClose) return
            state.earlyLidClosedAddress = normalized
            state.earlyLidClosedUntilMs = now + EarlyLidClosePolicy.MAX_HOLD_MS
            connectionPolicy.clearRequest()
            openingProbes.disconnect(now)
            closeSocket()
            updateSystemLink(false, preserveEarlyCloseHold = true)
            statusMessage = appContext.getString(R.string.connection_waiting_bluetooth)
            Log.i(TAG, "verified lid closed + both buds in case + idle -> early disconnect")
            notifyState()
            connectionWake.signal(state.connectLoopGeneration)
        }
    }

    private fun linkStateCode(controlReady: Boolean): Int? = when {
        state.caseSleepHidden -> LinkState.OFFLINE.code()
        controlReady -> LinkState.CONTROL_READY.code()
        earlyLidClosedActive(android.os.SystemClock.elapsedRealtime()) -> LinkState.OFFLINE.code()
        else -> state.systemLinkObservation?.let { LinkTruth.of(false, it).code() }
    }

    /** 最近一次控制链路掉线的原因（诊断用）。 */
    internal val linkDropReason: LinkDropReason get() = connectionPolicy.lastDropReason()

    /** 恢复状态机已经尝试过几次（诊断用）。 */
    val controlRecoveryAttempts: Int get() = connectionPolicy.recoveryAttempts()

    /** 空闲恢复已经主动停手（不再唤醒耳机）。 */
    val controlRecoveryStopped: Boolean get() = connectionPolicy.isRecoveryStopped()

    /** 被「让出 / 用户断开 / 停止」取消过，等用户动作。 */
    val controlBlockedByUser: Boolean get() = connectionPolicy.isCancelled()

    /**
     * 跨进程的「本模块界面在前台」（注入页在 settings 进程，进程内计数传不过来）。
     * 只影响控制通道何时开，**不影响媒体路由**。
     */
    private var externalUiVisible by state::externalUiVisible

    /** 注入页/跨进程客户端上报界面可见性。 */
    fun notifyUiSurface(visible: Boolean): Unit = synchronized(pendingControls) {
        val becameVisible = visible && !externalUiVisible
        externalUiVisible = visible
        val now = android.os.SystemClock.elapsedRealtime()
        connectionPolicy.observeInUse(isSurfaceInUse(), now)
        // 界面刚打开：跳过剩余等待，用户马上就能看到结果。
        if (becameVisible) immediateAttempt = true
        connectionWake.signalChanged(state.connectLoopGeneration, "external-ui", visible)
    }

    /** 「在用」= 正在本地放音（多设备模式须系统链路在线以防手机外放误唤醒），或本模块自己的界面（含跨进程上报的注入页）在前台。 */
    private fun isSurfaceInUse(): Boolean =
        ((systemLinkUp || !multiDeviceDesired) && mediaCoordinator.playbackRequestsControl()) ||
            UiSessionRegistry.isAnySurfaceVisible() || externalUiVisible

    /**
     * 请求一次「只读电量」（连上耳机 / 亮屏时由服务触发）。
     *
     * 为什么要这个：官方「设备电量」小组件读的是 AACP 电量，而本模块的控制通道是
     * **按需打开**的 —— 不播放、不开页面时根本没有电量，小组件就只能空着。
     * 这里开一个有界窗口，读到电量就自动让出（见 [ControlConnectionPolicy.shouldCloseProbeSession]），
     * 不做常驻唤醒。被用户「断开 / 让出」拦过时不会生效。
     */
    fun requestBatteryProbe(address: String? = null): Boolean {
        return synchronized(pendingControls) {
            if (address != null) {
                val target = address.uppercase()
                val selected = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
                val known = appContext.getSharedPreferences(DeviceSupportChannel.PREFS, Context.MODE_PRIVATE)
                    .getString(target, "").orEmpty()
                if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(target) ||
                    !target.equals(selected, true) || target in state.rejectedAddresses ||
                    !AirPodsModels.isKnown(known)) return@synchronized false
            }
            val now = android.os.SystemClock.elapsedRealtime()
            // 已经有会话：不去开探针（那会把用户会话变短连接），直接在会话里补一次电量请求。
            // 这条分支同时修掉了「连着超过 10 分钟桌面就空」的路径。
            if (connected && controlReady) {
                val refreshed = refreshBatteryIfStale(now)
                Log.i(TAG, "battery probe requested accepted=$refreshed (in-session refresh)")
                return@synchronized refreshed
            }
            // An existing control session already receives battery reports. A screen-on
            // event must not relabel it as a probe and close it when that report arrives.
            val accepted = automaticFor(preferenceTarget()) && multiDeviceDesired && !connected && !connectInProgress &&
                pendingAudioTakeover == null && pendingControls.isEmpty() &&
                connectionPolicy.requestProbe(now)
            if (accepted) {
                state.retiredCaseSession = 0L
                immediateAttempt = true
                connectionWake.signal(state.connectLoopGeneration)
            }
            Log.i(TAG, "battery probe requested accepted=$accepted")
            accepted
        }
    }

    private val openingProbes get() = state.openingProbes

    private fun openingTarget(): String = state.selectedAddress.ifEmpty {
        prefs.getString(KEY_DEVICE_MAC, "").orEmpty()
    }

    private fun openingProbeAllowed(address: String): Boolean =
        running.get() && automaticFor(address) && multiDeviceDesired && enhancementAccess.active &&
            address.equals(openingTarget(), true) && address !in state.rejectedAddresses &&
            AirPodsModels.isKnown(appContext.getSharedPreferences(DeviceSupportChannel.PREFS, Context.MODE_PRIVATE)
                .getString(address, null).orEmpty()) &&
            me.hyperpods.bridge.service.LidIslandPreferences.enabled(appContext) &&
            !me.hyperpods.bridge.service.LidPopupPreferences.enabled(appContext) &&
            appContext.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            !connectionPolicy.isCancelled() && pendingAudioTakeover == null && pendingControls.isEmpty() &&
            !openingProbeBlocked()

    /** The host supplies intent, never link truth. Do not start a worker or select a device. */
    @SuppressLint("MissingPermission")
    fun onOpeningProbe(address: String, openingAt: Long, cancel: Boolean): Unit = synchronized(pendingControls) {
        if (!OpeningProbeGate.valid(openingAt, android.os.SystemClock.elapsedRealtime()) ||
            !address.equals(openingTarget(), true)) return@synchronized
        val eligible = !cancel && !connected && !connectInProgress && lastBatteryReadingAtMs < openingAt &&
            openingProbeAllowed(address) && runCatching {
                appContext.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                    ?.any { it.address.equals(address, true) } == true
            }.getOrDefault(false)
        if (openingProbes.receive(address, openingAt, cancel, android.os.SystemClock.elapsedRealtime(), eligible)) {
            connectionWake.signal(state.connectLoopGeneration)
        }
    }

    /** Only the existing discovery loop has both a current bonded target and a fresh ACL read. */
    private fun checkOpeningProbe(device: BluetoothDevice?, reading: Boolean?) {
        val address = device?.address?.uppercase() ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (connectionPolicy.isOpeningProbe() &&
            (!openingProbes.owns(address) || reading != true || !openingProbeAllowed(address))) {
            connectionPolicy.cancelOpeningProbe(now)
        }
        if (!openingProbes.matched(now)) return
        val allowed = openingProbeAllowed(address)
        if (openingProbes.consume(address, android.os.SystemClock.elapsedRealtime(), reading, allowed,
                connected || connectInProgress)) {
            traceConnection("opening_battery_probe")
        }
    }

    private data class OpeningRefresh(val address: String, val startedAt: Long,
        val support: DeviceSupportChannel.Token, val cancelled: Boolean = false)
    /** One read-only notification request per opening; never grants socket or audio ownership. */
    private var lastOpeningRefresh: OpeningRefresh? = null

    /** A lid request may read this selected, live target; it must never select or take over one. */
    fun requestOpeningBattery(address: String, openingAt: Long, deadline: Long,
        support: DeviceSupportChannel.Token? = null): Boolean = synchronized(pendingControls) {
        val origin = support ?: DeviceSupportChannel.token(address) ?: return@synchronized false
        if (!isCurrentSupport(address, origin)) return@synchronized false
        val now = android.os.SystemClock.elapsedRealtime()
        if (openingAt <= 0L || openingAt > now || deadline <= now || deadline - openingAt > 15_000L ||
            pendingAudioTakeover != null || pendingControls.isNotEmpty() || openingProbeBlocked() ||
            connectionPolicy.isCancelled()) return@synchronized false
        val device = airPodsDevice ?: return@synchronized false
        if (queryDeviceConnected(device) != true) return@synchronized false
        val previous = lastOpeningRefresh
        if (previous != null && previous.support == origin && previous.startedAt >= openingAt)
            return@synchronized !previous.cancelled && previous.startedAt == openingAt
        val battery = appBatterySnapshot
        if (BatteryFreshness.isFresh(lastBatteryReadingAtMs, now) &&
            listOf(battery.left, battery.right, battery.case).any { it.level in 0..100 }) return@synchronized true
        // The original ready session owns this write; no discovery, reconnect or OWNS command.
        aacp.sendNotificationRequest().also { accepted ->
            if (accepted) lastOpeningRefresh = OpeningRefresh(address, openingAt, origin)
        }
    }

    fun cancelOpeningBattery(address: String, openingAt: Long,
        support: DeviceSupportChannel.Token? = null) = synchronized(pendingControls) {
        val origin = support ?: DeviceSupportChannel.token(address) ?: return@synchronized
        if (!isCurrentSupport(address, origin)) return@synchronized
        if (openingAt <= 0L || openingAt > android.os.SystemClock.elapsedRealtime()) return@synchronized
        // Refresh writes are immediate. A cancellation watermark drops a request that was
        // already queued by the host without closing this user's control/audio session.
        val request = lastOpeningRefresh
        if (request == null || request.support != origin || request.startedAt <= openingAt)
            lastOpeningRefresh = OpeningRefresh(address, openingAt, origin, cancelled = true)
    }

    private fun isCurrentSupport(address: String, support: DeviceSupportChannel.Token): Boolean =
        confirmedControlReady && connectedDeviceAddress.equals(address, true) &&
            support.address.equals(address, true) && support.session == controlSessionId &&
            DeviceSupportChannel.token(address) == support

    private fun openingProbeBlocked(): Boolean = peerHoldsAudio || otherDeviceTookOver ||
        mediaActions.isCommunicationBlocked() ||
        aacp.audioSource?.type == AACPManager.Companion.AudioSourceType.CALL

    /** Early source reports are loaded before OWNS; local calls and a peer source keep audio put. */
    private fun mayAttachCurrentAudio(): Boolean {
        if (!connected || !state.identityHandshakeComplete || !AirPodsModels.isKnown(modelNumber) ||
            !preciseRoutingAvailable || !mayAttachAudioForControl(multiDeviceDesired) || openingProbeBlocked()) return false
        val source = aacp.audioSource ?: return true
        return source.type == AACPManager.Companion.AudioSourceType.NONE ||
            (localMac.isNotEmpty() && source.mac.replace('-', ':').equals(localMac.replace('-', ':'), true))
    }

    /**
     * 当前会话**实时连接**的耳机蓝牙地址（大写 MAC）；未连接 / 未知一律空串。
     *
     * 只读、只反映实时会话 —— 不猜名字，也不返回「已配对但未连接」的设备地址。
     * 供 AIDL 的 `getConnectedDeviceAddress()` / 查找提示音选路使用。
     */
    val connectedDeviceAddress: String
        get() = synchronized(pendingControls) {
            if (confirmedControlReady) airPodsDevice?.address.orEmpty() else ""
        }
    var noiseMode: Int
        get() = state.noiseMode
        private set(value) { state.noiseMode = value }

    /**
     * Mode the UI rows highlight. Only an actual Conversation Awareness detection can mark
     * Transparency as temporary; an ordinary mode report must not be hidden as assumed speech.
     */
    val uiNoiseMode: Int
        get() {
            modeState.expirePending(android.os.SystemClock.elapsedRealtime())
            return if (connected) modeState.displayMode() else -1
        }
    val confirmedNoiseMode: Int
        get() {
            modeState.expirePending(android.os.SystemClock.elapsedRealtime())
            return if (connected) modeState.confirmedMode else -1
        }
    var batteryLeft: Int by state::batteryLeft
    /** 最近一次**真正解析成功**的电池报文时刻（单调时钟）；0 = 从未收到。 */
    var lastBatteryReadingAtMs: Long
        get() = state.lastBatteryReadingAtMs
        private set(value) { state.lastBatteryReadingAtMs = value }
    var batteryRight: Int
        get() = state.batteryRight
        private set(value) { state.batteryRight = value }
    var batteryCase: Int
        get() = state.batteryCase
        private set(value) { state.batteryCase = value }
    var batteryLeftCharging: Boolean
        get() = state.batteryLeftCharging
        private set(value) { state.batteryLeftCharging = value }
    var batteryRightCharging: Boolean
        get() = state.batteryRightCharging
        private set(value) { state.batteryRightCharging = value }
    var batteryCaseCharging: Boolean
        get() = state.batteryCaseCharging
        private set(value) { state.batteryCaseCharging = value }
    /**
     * Charging case is linked/reporting (Apple-like: case features need case present).
     * True when last battery CASE component was not DISCONNECTED.
     */
    var isCaseConnected: Boolean
        get() = state.isCaseConnected
        private set(value) { synchronized(pendingControls) { state.isCaseConnected = value } }
    var earDetection: Boolean
        get() = settings.earDetection
        private set(value) { settings.earDetection = value }
    var conversational: Boolean
        get() = settings.conversational
        private set(value) { settings.conversational = value }
    var adaptiveVolume: Boolean
        get() = settings.adaptiveVolume
        private set(value) { settings.adaptiveVolume = value }
    /**
     * Stem long-press noise-mode cycle bitmask (AACP 0x1A).
     * bit0 Off, bit1 ANC, bit2 Transparency, bit3 Adaptive.
     * Default 0x0E = ANC | Transparency | Adaptive (Apple Pro default-ish).
     */
    var longPressNoiseModes: Int
        get() = settings.longPressNoiseModes
        private set(value) { settings.longPressNoiseModes = value }
    /**
     * Press-and-hold action per bud: 0 = 聆听模式 cycle, 1 = 手机助理 (XiaoAI etc.).
     * Firmware CLICK_HOLD_MODE: 0x05 noise, 0x01 digital assistant path
     * (on iOS = Siri; we intercept STEM_PRESS and launch the phone assistant).
     */
    var pressHoldLeft: Int
        get() = settings.pressHoldLeft
        private set(value) { settings.pressHoldLeft = value }
    var pressHoldRight: Int
        get() = settings.pressHoldRight
        private set(value) { settings.pressHoldRight = value }
    /**
     * Single / double / triple stem actions (host-handled).
     * Indices: 0=single 1=double 2=triple
     * Values: 0=playPause 1=next 2=prev 3=assistant 4=cycleNoise
     * Defaults match Apple: play / next / previous.
     */
    private val stemPressActions get() = settings.stemPressActions
    /**
     * Multi-device with iPad/Mac/other phone. Needs VendorID spoof (Apple 0x004C).
     * Default on —user can disable in 功能设置.
     */
    var multiDeviceEnabled: Boolean
        get() = state.multiDeviceEnabled
        private set(value) { state.multiDeviceEnabled = value }
    var automaticConnectionEnabled: Boolean
        get() = settings.automaticConnectionEnabled
        private set(value) { settings.automaticConnectionEnabled = value }
    /**
     * Mic mode AACP 0x01: 0=自动 1=始终右耳 2=始终左耳
     */
    var micMode: Int
        get() = settings.micMode
        private set(value) { settings.micMode = value }
    /** Only a report bound to the current device and control session establishes this value. */
    val micModeKnown: Boolean get() = settingsController.isSettingReported("mic_mode")
    /** In-case tone AACP 0x31: chime when docking buds. */
    var inCaseToneEnabled: Boolean
        get() = settings.inCaseToneEnabled
        private set(value) { settings.inCaseToneEnabled = value }

    /** Hearing Aid (AACP 0x2C): enrolled + enabled, toggled together. */
    var hearingAidEnabled: Boolean
        get() = settings.hearingAidEnabled
        private set(value) { settings.hearingAidEnabled = value }

    /** modelNumber from the INFORMATION packet; blank until one arrives. */
    var modelNumber: String
        get() = state.modelNumber
        private set(value) { state.modelNumber = value }

    /**
     * 固件版本（INFORMATION 包里的 version1/2/3，Apple 在 AirPods 页底部显示「固件版本」）。
     * 只用于「关于」卡片的只读展示，不参与任何控制逻辑 —— 认不出也要能把页面画出来。
     */
    var firmwareVersion: String
        get() = state.firmwareVersion
        private set(value) { state.firmwareVersion = value }

    /** 序列号（INFORMATION 包）。同样只做展示。 */
    var serialNumber: String
        get() = state.serialNumber
        private set(value) { state.serialNumber = value }

    /** Model-supported capabilities; an unknown model has no advanced capabilities. */
    fun currentModel(): AirPodsModel = AirPodsModels.of(modelNumber)

    private fun supportsFeature(feature: String): Boolean = ModelFeaturePolicy.supports(modelNumber, feature)

    /**
     * Chime loudness 0..100 (AACP IN_CASE_TONE_VOLUME 0x40, range taken from LibrePods docs).
     * Before this existed the module hard-coded 0x50 (80) every time the chime was switched on,
     * so the volume was the same on every device and not adjustable at all.
     */
    var inCaseToneVolume: Int
        get() = settings.inCaseToneVolume
        private set(value) { settings.inCaseToneVolume = value }
    /**
     * 提示声音量 0..100(AACP CHIME_VOLUME 0x1F)。
     *
     * 与充电盒提示音量是**两个独立设置**:无障碍页的「提示声音量」说的是这个(0x1F),
     * 充电盒开关旁边的音量说的是 inCaseToneVolume(0x40)。2026-10-12 查明两者曾被接成
     * 同一个方法、0x1F 与 0x40 互相夹带,这里拆开。默认 75 取自 LibrePods。
     */
    var toneVolume: Int
        get() = settings.toneVolume
        private set(value) { settings.toneVolume = value }
    /**
     * Adaptive Audio strength UI value 0..100 (LibrePods style).
     * Protocol raw = ui (AACP AUTO_ANC_STRENGTH 0x2E) —— 2026-10-15 用户实测修正：raw 与界面值同向。
     * 0 = 更多环境声, 100 = 更强自适应降噪.
     */
    var adaptiveAncStrength: Int
        get() = settings.adaptiveAncStrength
        private set(value) { settings.adaptiveAncStrength = value }
    /** Custom EQ AACP 0x63: state 1=推荐(关), 2=自定义(开). */
    var customEqEnabled: Boolean
        get() = settings.customEqEnabled
        private set(value) { settings.customEqEnabled = value }
    var customEqLow: Int
        get() = settings.customEqLow
        private set(value) { settings.customEqLow = value }
    var customEqMid: Int
        get() = settings.customEqMid
        private set(value) { settings.customEqMid = value }
    var customEqHigh: Int
        get() = settings.customEqHigh
        private set(value) { settings.customEqHigh = value }
    var statusMessage: String
        get() = state.statusMessage
        private set(value) { state.statusMessage = value }

    var onStateChanged: (() -> Unit)? = null

    private val batteryParser = AirPodsNotifications.BatteryNotification()
    private val findMyCaseSound = FindMyCaseSound(appContext)
    private val mediaActions = MediaActions(appContext)

    /** 稳定戴上。暂停、恢复、降噪回读、空闲重连都看这个。 */
    private var leftStablyWorn: Boolean by state::leftStablyWorn
    private var rightStablyWorn: Boolean by state::rightStablyWorn
    /** First ear packet only seeds state —never pause/play (avoids auto-play on connect). */
    private var earStateInitialized: Boolean by state::earStateInitialized
    /** Only for offline retry pacing; never reused as media state in a new session. */
    private var lastWearAddress by state::lastWearAddress
    private var lastWearWasOut by state::lastWearWasOut

    private val modeState by state::modeState
    private val modeWriter = ListeningModeWriter(modeState) { raw ->
        // Bypass the optimistic status cache: a socket write is not a device readback.
        aacp.sendDataPacket(aacp.createControlCommandPacket(
            AACPManager.Companion.ControlCommandIdentifiers.LISTENING_MODE.value,
            byteArrayOf(raw.toByte())
        )).also { sent ->
            if (sent) {
                // The caller holds pendingControls through both writes. Request one report;
                // failure to refresh cannot reject the mode write or fabricate confirmation.
                val requested = runCatching { aacp.sendNotificationRequest() }.getOrDefault(false)
                Log.i(TAG, "listening mode notification refresh session=$controlSessionId sent=$requested")
            }
        }
    }

    private var preferredNoiseMode: Int by state::preferredNoiseMode
    /** True only while a CA detection packet reports speech (status 1/2). */
    private var conversationSpeaking: Boolean by state::conversationSpeaking
    /**
     * Mode immediately before the last transition into Transparency.
     * Used to recover preferred if an older build clobbered it to Transparency.
     */
    private var modeBeforeLastTransparency: Int by state::modeBeforeLastTransparency

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private var boundSettingsPrefs: android.content.SharedPreferences? = null
    private var boundSettingsAddress: String? = null
    private val settingsPrefs: android.content.SharedPreferences get() = boundSettingsPrefs ?: prefs

    private fun devicePreferences(address: String) = appContext.getSharedPreferences(
        "${PREFS_NAME}_device_${address.uppercase().replace(':', '_')}", Context.MODE_PRIVATE)

    // Looking up a candidate must never transfer write ownership or activate a pending import.
    private fun automaticFor(address: String): Boolean {
        if (address.isBlank() || address.equals(boundSettingsAddress, true)) return automaticConnectionEnabled
        val profile = devicePreferences(address)
        return profile.getBoolean(KEY_AUTO_CONNECT, true) &&
            !profile.getBoolean(me.hyperpods.bridge.preferences.LocalPreferenceStore.CONNECTION_PENDING, false)
    }

    private fun bindDeviceSettings(address: String) = synchronized(pendingControls) {
        val profile = devicePreferences(address)
        SessionSettingsProfiles.migrateLegacy(prefs, profile, address)
        boundSettingsPrefs = profile
        boundSettingsAddress = address.uppercase()
        loadRememberedSettings()
        // These are live firmware observations, not user preferences.
        earDetection = true
        conversational = false
        adaptiveVolume = false
        reportedBooleanFeatures.clear()
    }
    @Volatile private var pairingReceiver: android.content.BroadcastReceiver? = null

    /** System broadcasts only wake a fresh platform read; they never authorize protocol writes. */
    @Suppress("DEPRECATION")
    private fun observeBluetoothConnectionHint(intent: android.content.Intent?): Boolean {
        val action = intent?.action ?: return false
        val source = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> "acl"
            android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> "a2dp"
            android.bluetooth.BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> "headset"
            else -> return false
        }
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return true
        synchronized(pendingControls) {
            if (!running.get()) return true
            val address = runCatching { device.address.uppercase() }.getOrNull() ?: return true
            val target = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
                .ifEmpty { prefs.getString(KEY_DEVICE_MAC, "").orEmpty() }
            if (address in state.rejectedAddresses ||
                (target.isNotEmpty() && !address.equals(target, true)) ||
                (target.isEmpty() && !isAirPodsName(deviceNameOrNull(device)))) return true
            val value = when (action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> 1
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> 0
                else -> intent.getIntExtra(android.bluetooth.BluetoothProfile.EXTRA_STATE, -1)
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val classic = android.os.Build.VERSION.SDK_INT < 33 ||
                intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO) != BluetoothDevice.TRANSPORT_LE
            if (source == "acl" && classic && address.equals(airPodsDevice?.address ?: target, true)) {
                if (value == 0) {
                    state.pendingAclDisconnectSession = controlSessionId
                    state.pendingAclDisconnectAddress = address
                    clearEarlyLidClosed(address)
                } else if (value == 1) {
                    state.pendingAclDisconnectSession = -1L
                    state.pendingAclDisconnectAddress = ""
                    clearEarlyLidClosed(address)
                }
            }
            if ((source == "headset" || source == "a2dp") &&
                value == android.bluetooth.BluetoothProfile.STATE_CONNECTED &&
                state.caseSleepHidden &&
                now - state.caseSleepHiddenAtMs >= 1_500L &&
                address.equals(airPodsDevice?.address ?: target, true)
            ) {
                clearCaseSleepHidden()
                notifyState()
            }
            if (address.equals(openingTarget(), true)) {
                when {
                    source == "acl" && classic && value == 0 -> openingProbes.disconnect(now)
                    (source == "acl" && classic && value == 1) ||
                        (source == "a2dp" && value == android.bluetooth.BluetoothProfile.STATE_CONNECTED) -> {
                        if (openingProbes.connected(address, now, connected || connectInProgress)) {
                            connectionWake.signal(state.connectLoopGeneration)
                        }
                    }
                }
            }
            connectionWake.signalChanged(state.connectLoopGeneration, source, "$address:$value")
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun observePairingChanges() {
        if (pairingReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                if (pairingReceiver !== this) return
                if (intent?.action == android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED) {
                    val adapterState = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
                    val shutdown = adapterState == android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF ||
                        adapterState == android.bluetooth.BluetoothAdapter.STATE_OFF
                    val observedSession = controlSessionId
                    // Read outside the session monitor: the radio or the current physical
                    // session may have advanced while this broadcast waited on the main thread.
                    val adapterEnabled = if (shutdown) runCatching {
                        appContext.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
                    }.getOrNull() else null
                    if (adapterState !=
                        android.bluetooth.BluetoothAdapter.STATE_ON) synchronized(pendingControls) {
                        if (shutdown) {
                            if (adapterEnabled == true || controlSessionId != observedSession ||
                                pairingReceiver !== this) return
                            // The adapter event can precede the socket reader's EOF. Revoke
                            // this physical session before any callback can reuse its admission.
                            openingProbes.disconnect(android.os.SystemClock.elapsedRealtime())
                            closeSocket()
                            updateSystemLink(false)
                            statusMessage = appContext.getString(me.hyperpods.bridge.R.string.connect_bluetooth_off)
                        }
                        invalidateRuntimeEnvironment()
                    } else synchronized(pendingControls) {
                        ensureRuntimeWatch()
                    }
                    connectionWake.signalChanged(state.connectLoopGeneration, "adapter", adapterState)
                    return
                }
                if (observeBluetoothConnectionHint(intent)) return
                val observedSession = controlSessionId
                val address = pairingChangeAddress(intent) ?: return
                val observedRejection = rejectedPairingGeneration(address)
                val resetRejection = PairingChange.resetsRejection(
                    intent?.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1) ?: -1,
                    intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) ?: -1)
                if (!pairingStateStillCurrent(intent)) return
                synchronized(pendingControls) {
                    // The Binder read above may finish after a new socket has been admitted.
                    if (controlSessionId != observedSession || pairingReceiver !== this) return
                    val rejectionCleared = resetRejection &&
                        clearRejectedPairing(appContext, address, observedRejection) &&
                        state.rejectedAddresses.remove(address)
                    val target = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
                        .ifEmpty { prefs.getString(KEY_DEVICE_MAC, "").orEmpty() }
                    // Another accessory's re-pairing clears only its own history. It cannot
                    // rewrite this target's ready/error state or wake its connection worker.
                    if (target.isNotEmpty() && !address.equals(target, true)) return@synchronized
                    if (address.equals(openingTarget(), true)) openingProbes.disconnect(android.os.SystemClock.elapsedRealtime())
                    if (rejectionCleared) {
                        state.rejectionMessage = ""
                        statusMessage = appContext.getString(R.string.connection_pairing_changed)
                    }
                    // An unpaired active accessory immediately loses all module authorization.
                    if (intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) == BluetoothDevice.BOND_NONE &&
                        airPodsDevice?.address.equals(address, true)) {
                        closeSocket()
                        DeviceSupportChannel.invalidate(appContext, address)
                    }
                    notifyState()
                    connectionWake.signalChanged(state.connectLoopGeneration, "bond",
                        "$address:${intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)}")
                }
            }
        }
        try {
            val filter = android.content.IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
                addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(android.bluetooth.BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
            pairingReceiver = receiver
        } catch (error: RuntimeException) {
            Log.w(TAG, "pairing observer unavailable", error)
        }
    }

    private val mediaCoordinator by lazy { createMediaCoordinator() }
    private fun createMediaCoordinator() = SessionMediaCoordinator(state, { prefs }, AacpSessionMediaWire(aacp),
        AndroidSessionMediaPlayback { mediaActions },
        AndroidSessionMediaRoutes({ appContext }, { airPodsDevice }, { preciseRoutingAvailable }, ::headsetCall),
        object : SessionMediaHost {
            override val socketIdentity get() = socket
            override val deviceAddress get() = airPodsDevice?.address
            override val multipointAvailable get() = this@ProtocolSession.multipointAvailable
            override val preciseRoutingAvailable get() = this@ProtocolSession.preciseRoutingAvailable
            override val earPlaybackAvailable get() = this@ProtocolSession.earPlaybackAvailable
            override fun enhancementAccessAvailable() = enhancementAccess.active
            override fun enhancementAccessResult() = enhancementAccess.operationResult
            override fun notifyState() = this@ProtocolSession.notifyState()
            override fun logState(reason: String) = this@ProtocolSession.logState(reason)
            override fun requestImmediateAttempt() = this@ProtocolSession.requestImmediateAttempt()
            override fun startIfStopped() { if (!running.get()) start() }
        })

    private val settingsController by lazy { createSettingsController() }

    private fun createSettingsController() =
        SessionSettingsController(settings, { settingsPrefs }, AacpSettingsWire(aacp), appContext,
            pendingControls, object : SessionSettingsHost {
                override val connected get() = this@ProtocolSession.connected
                override val controlReady get() = this@ProtocolSession.controlReady
                override val sessionId get() = controlSessionId
                override val deviceAddress get() = this@ProtocolSession.connectedDeviceAddress
                override val settingsAddress get() = boundSettingsAddress.orEmpty()
                override val settingsTarget get() = preferenceTarget()
                override val modelNumber get() = this@ProtocolSession.modelNumber
                override val reportedBooleanFeatures get() = this@ProtocolSession.reportedBooleanFeatures
                override var statusMessage: String
                    get() = this@ProtocolSession.statusMessage
                    set(value) { this@ProtocolSession.statusMessage = value }
                override fun notifyState() = this@ProtocolSession.notifyState()
                override fun scheduleSettingsRefresh(delayMs: Long) {
                    val expectedSession = controlSessionId
                    val expectedAddress = deviceAddress
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        synchronized(pendingControls) {
                            if (connected && controlSessionId == expectedSession && deviceAddress == expectedAddress)
                                notifyState()
                        }
                    }, delayMs)
                }
                override fun startIfStopped() { if (!running.get()) start() }
                override fun updateEarDetection(enabled: Boolean) = mediaCoordinator.updateEarDetection(enabled)
                override fun requireCaseConnected() = this@ProtocolSession.requireCaseConnected()
                override fun onListeningModeReport(raw: Int) {
                    val mapped = mapListeningMode(raw) ?: run {
                        Log.w(TAG, "LISTENING_MODE unknown aacp=$raw")
                        return
                    }
                    applyListeningModeFromHeadset(mapped, raw)
                }
                override fun recordAdaptiveStrength(raw: Int) = strengthReports.record(
                    controlSessionId, raw, android.os.SystemClock.elapsedRealtime())
            })

    private fun loadRememberedSettings() {
        val prefs = settingsPrefs
        preferredNoiseMode = prefs.getInt(KEY_PREFERRED_MODE, NoiseMode.NOISE_CANCELLATION)
            .coerceIn(NoiseMode.OFF, NoiseMode.ADAPTIVE)
        modeBeforeLastTransparency = prefs.getInt(KEY_BEFORE_TRANSPARENCY, preferredNoiseMode)
            .coerceIn(NoiseMode.OFF, NoiseMode.ADAPTIVE)
        longPressNoiseModes = prefs.getInt(KEY_LONG_PRESS_MODES, 0x0F) and 0x0F
        if (Integer.bitCount(longPressNoiseModes) < 2) longPressNoiseModes = 0x0F
        pressHoldLeft = prefs.getInt(KEY_PRESS_HOLD_LEFT, 0).coerceIn(0, 1)
        pressHoldRight = prefs.getInt(KEY_PRESS_HOLD_RIGHT, 0).coerceIn(0, 1)
        stemPressActions[0] = prefs.getInt(KEY_STEM_SINGLE, STEM_PLAY_PAUSE).coerceIn(0, STEM_CYCLE)
        stemPressActions[1] = prefs.getInt(KEY_STEM_DOUBLE, STEM_NEXT).coerceIn(0, STEM_CYCLE)
        stemPressActions[2] = prefs.getInt(KEY_STEM_TRIPLE, STEM_PREV).coerceIn(0, STEM_CYCLE)
        automaticConnectionEnabled = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        modeState.setInitial(preferredNoiseMode)
        micMode = prefs.getInt(KEY_MIC_MODE, 0).coerceIn(0, 2)
        inCaseToneEnabled = prefs.getBoolean(KEY_IN_CASE_TONE, true)
        inCaseToneVolume = prefs.getInt(KEY_IN_CASE_TONE_VOLUME, DEFAULT_CASE_VOLUME).coerceIn(0, 100)
        toneVolume = prefs.getInt(KEY_TONE_VOLUME, DEFAULT_TONE_VOLUME).coerceIn(0, 100)
        hearingAidEnabled = prefs.getBoolean(KEY_HEARING_AID, false)
        adaptiveAncStrength = prefs.getInt(KEY_ADAPTIVE_ANC, 50).coerceIn(0, 100)
        customEqEnabled = prefs.getBoolean(KEY_CUSTOM_EQ_ON, false)
        customEqLow = prefs.getInt(KEY_CUSTOM_EQ_LOW, 50).coerceIn(0, 100)
        customEqMid = prefs.getInt(KEY_CUSTOM_EQ_MID, 50).coerceIn(0, 100)
        customEqHigh = prefs.getInt(KEY_CUSTOM_EQ_HIGH, 50).coerceIn(0, 100)
    }

    init {
        statusMessage = appContext.getString(R.string.connection_idle)
        mediaCoordinator.bindCallbacks()
        val savedAddress = prefs.getString(KEY_DEVICE_MAC, "").orEmpty().uppercase()
        if (android.bluetooth.BluetoothAdapter.checkBluetoothAddress(savedAddress)) bindDeviceSettings(savedAddress)
        else loadRememberedSettings()
        mediaCoordinator.restoreMultipointPreferences()
        // The old snapshot supplies a display name only. Battery and identity belong to this socket.
        val snapshot = me.hyperpods.bridge.widget.BatterySnapshotStore.read(appContext)
        deviceName = prefs.getString(KEY_DEVICE_NAME, snapshot.name).orEmpty()
        noiseMode = -1
        modelNumber = ""
        firmwareVersion = ""
        serialNumber = ""
        state.rejectedAddresses.addAll(prefs.getStringSet(KEY_REJECTED_ADDRESSES, emptySet()).orEmpty())
        // Keep vendor_id_spoof in sync for BluetoothHooks to read
        prefs.edit().putBoolean(KEY_VENDOR_SPOOF, multiDeviceDesired).apply()
        // A saved address is a historical hint, never evidence about this runtime.
        localMac = ""
        Log.i(
            TAG,
            "preferred loaded=${modeName(preferredNoiseMode)} beforeT=${modeName(modeBeforeLastTransparency)} " +
                "longPress=0x${longPressNoiseModes.toString(16)} holdL=$pressHoldLeft holdR=$pressHoldRight " +
                "stem=[${stemPressActions.joinToString()}] multi=$multiDeviceEnabled auto=$automaticConnectionEnabled " +
                "localMac=$localMac"
        )

        // Decoded events are routed to their state owners after transport identity admission.
        aacp.setPacketCallback(createPacketDispatcher())
    }

    private fun createPacketDispatcher() = SessionPacketDispatcher(
        battery = ::onBatteryInfoReceived, ear = mediaCoordinator::handleEarDetectionPacket,
        conversation = ::handleConversationAwareness, control = ::onControlCommandReceived,
        information = ::onDeviceInformationReceived, proximity = ::onProximityKeysReceived,
        stem = ::handleStemPress, audioSource = mediaCoordinator::onAudioSourceReceived,
        ownership = mediaCoordinator::onOwnershipChangeReceived,
        connectedDevices = mediaCoordinator::onConnectedDevicesReceived,
        yieldRequest = mediaCoordinator::onOwnershipToFalseRequest,
        nearby = ::onShowNearbyUI, equalizer = settingsController::applyCustomEqFromHeadset,
        peerIdentity = mediaCoordinator::onPeerIdentityChanged, headTracking = ::handleHeadTracking)

    private fun onBatteryInfoReceived(batteryInfo: ByteArray) {
        try {
            if (!connected || !controlReady || !AirPodsModels.isKnown(modelNumber)) return
            // Count-driven decoding; malformed reports must never refresh old readings.
            if (!batteryParser.setBattery(batteryInfo, singleUnit = currentModel().singleBattery)) {
                Log.d(TAG, "battery packet ignored size=${batteryInfo.size}")
                return
            }
            caseBatteryObservation = if (!currentModel().hasCaseBattery) null else me.hyperpods.bridge.backend.CaseBatteryObservation.fromPacket(
                connectedDeviceAddress, controlSessionId, ++caseBatterySequence,
                android.os.SystemClock.elapsedRealtime(), batteryInfo)
            applyBatteryList(batteryParser.getBattery(), batteryInfo)
            lastBatteryReadingAtMs = android.os.SystemClock.elapsedRealtime()
            state.batteryRefreshMisses = 0
            Log.i(
                TAG,
                "battery L=$batteryLeft${if (batteryLeftCharging) "+" else ""} " +
                    "R=$batteryRight${if (batteryRightCharging) "+" else ""} " +
                    "C=$batteryCase${if (batteryCaseCharging) "+" else ""}"
            )
            // 把真实电量送给手机管家进程，供其「设备电量」小组件显示（2026-10-22 接入）。
            // 跨进程原因：AACP 在 App 进程，手机管家的 WidgetProvider 在 securitycenter 进程。
            publishBatteryFeed()
            // 电量到了 = 探针的目的已达到，下一轮把只为读电量打开的通道让出。
            connectionPolicy.noteBatteryReceived(android.os.SystemClock.elapsedRealtime())
            notifyState()
        } catch (t: Throwable) {
            Log.w(TAG, "onBatteryInfoReceived", t)
        }
    }

    private fun onDeviceInformationReceived(
        deviceInformation: AACPManager.Companion.AirPodsInformation
    ) {
        // This callback used to be empty, so the model number was read off the wire and
        // thrown away — which is exactly what the settings screen needs in order to hide
        // rows the attached buds cannot honour.
        try {
            val m = deviceInformation.modelNumber.trim().uppercase()
            if (m.isBlank()) {
                socket?.let { failCurrentIdentity(it, controlSessionId) }
                return
            }
            if (!AirPodsModels.isKnown(m)) {
                rejectCurrentDevice(appContext.getString(R.string.connection_unsupported_model, m))
                return
            }
            if (modelNumber.isNotEmpty() && modelNumber != m) {
                rejectCurrentDevice(appContext.getString(R.string.connection_model_changed))
                return
            }
            if (m.isNotBlank() && m != modelNumber) {
                val model = AirPodsModels.of(m)
                Log.i(TAG, "INFORMATION model=$m → ${model.name}")
                bindDeviceSettings(airPodsDevice?.address.orEmpty().uppercase())
            }
            if (modelNumber.isEmpty()) traceConnection("identity_received")
            modelNumber = m
            transport.cancelIdentityDeadline()
            val address = airPodsDevice?.address.orEmpty().uppercase()
            val reportedName = deviceInformation.name.trim()
            if (reportedName.isNotEmpty()) {
                // RENAME acceptance only confirms a write. Current-session INFORMATION
                // owns the reported name, including subsequent changes on an Apple device.
                deviceName = reportedName
            }
            prefs.edit().putString(KEY_DEVICE_MAC, address).putString(KEY_VERIFIED_MODEL, m)
                .putString("$KEY_VERIFIED_MODEL:$address", m)
                .putString(KEY_DEVICE_NAME, deviceName).putString("$KEY_DEVICE_NAME:$address", deviceName).apply()
            DeviceSupportChannel.publish(appContext, address, m, controlSessionId, active = controlReady)
            val reportedFirmware = AppleFirmwareVersion.select(
                deviceInformation.version1,
                deviceInformation.version2,
                deviceInformation.version3
            )
            // A partial INFORMATION update does not erase this session's known metadata.
            // Closing the session already clears it, so another target cannot inherit it.
            if (reportedFirmware != null) firmwareVersion = reportedFirmware
            if (deviceInformation.serialNumber.isNotBlank()) {
                serialNumber = deviceInformation.serialNumber
            }
            prefs.edit().putString("cached_model", modelNumber)
                .putString("cached_firmware", firmwareVersion)
                .putString("cached_serial", serialNumber).apply()
            // When called from onPacket (under pendingControls), onPacket invokes admission right
            // after releasing the monitor so physical I/O never holds it. Direct PacketCallback
            // callers do not hold pendingControls and trigger admission here once unlocked.
            if (!Thread.holdsLock(pendingControls)) {
                val (activeSocket, activeSessionId) = synchronized(pendingControls) {
                    socket to controlSessionId
                }
                if (activeSocket != null) tryControlAdmission(activeSocket, activeSessionId)
            }
            // 序列号本身不写日志（可识别个人的设备标识），只记长度/是否拿到，够定位问题。
            Log.i(
                TAG,
                "INFORMATION fw=${deviceInformation.version1}/${deviceInformation.version2}" +
                    "/${deviceInformation.version3} serialLen=${deviceInformation.serialNumber.length}"
            )
            // Tell the UI: it injected every row while the model was still unknown,
            // and now it can finally withdraw the ones this pair cannot honour.
            notifyState()
        } catch (t: Throwable) {
            Log.w(TAG, "onDeviceInformationReceived", t)
            // A deferred mandatory write failed after a late INFORMATION response.
            if (t !is InterruptedException) socket?.let { active ->
                failCurrentControlSession(active, controlSessionId,
                    LinkDropReason.CONNECT_FAILED, appContext.getString(R.string.connection_handshake_failed))
            }
        }
    }

    private fun onProximityKeysReceived(proximityKeys: ByteArray) {
        val target = airPodsDevice?.address ?: return
        // The paired identity key is the only thing the Xiaomi host cannot learn on its
        // own; it owns the always-on Apple scan and the native lid dialog.
        val key = VerifiedLidState.identityKey(proximityKeys) ?: return
        LidIdentity.publish(appContext, target, key)
    }

    private fun onShowNearbyUI(sender: String) {
        Log.i(TAG, "show nearby UI requested (peer identity redacted)")
        statusMessage = appContext.getString(R.string.connection_nearby_request)
        notifyState()
    }

    private fun applyBatteryList(list: List<me.hyperpods.bridge.protocol.data.Battery>, packet: ByteArray) {
        val model = currentModel()
        val normalized = ModelBatteryTopology.normalize(model, list)
        val previousBattery = appBatterySnapshot
        val previousLeftCharging = previousBattery.left.charging
        val previousRightCharging = previousBattery.right.charging
        val previousLeftKnown = previousBattery.left.level in 0..100
        val previousRightKnown = previousBattery.right.level in 0..100
        // Normalize once: unknown, absent and disconnected slots must not inherit old readings.
        val report = me.hyperpods.bridge.backend.AppBatterySnapshot.fromReport(
            controlSessionId, appBatteryReport.sequence + 1, normalized)
        batteryLeft = report.left.level
        batteryRight = report.right.level
        batteryCase = report.case.level
        batteryLeftCharging = report.left.charging
        batteryRightCharging = report.right.charging
        batteryCaseCharging = report.case.charging
        appBatteryReport = report
        val leftKnown = batteryLeft in 0..100
        val rightKnown = batteryRight in 0..100
        // Case presence is a link fact, independent of whether its level is known.
        val caseConnected = normalized.any {
            it.component == BatteryComponent.CASE && it.status != BatteryStatus.DISCONNECTED
        }
        if (caseConnected != isCaseConnected) Log.i(TAG, "case connected=" + caseConnected + " level=" + batteryCase)
        isCaseConnected = caseConnected
        val chargingChanged = previousLeftCharging != batteryLeftCharging || previousRightCharging != batteryRightCharging ||
            previousLeftKnown != leftKnown || previousRightKnown != rightKnown
        mediaCoordinator.onWearBattery(packet, chargingChanged)
    }

    private fun publishBatteryFeed() {
        if (!controlReady || !AirPodsModels.isKnown(modelNumber)) return
        val address = connectedDeviceAddress
        if (address.isEmpty()) return
        // 桌面小组件用「读数租约」供数：30 秒的控制租约只决定写入面，探针让出后仍要能显示。
        val publicationSessionId = controlSessionId
        val support = DeviceSupportChannel.token(address)?.takeIf { it.session == publicationSessionId }
        // 换地址：只清旧地址那一格，别用 clearBatteryFeed()（它会把刚读到的时刻清零）。
        if (batteryFeedAddress.isNotEmpty() && batteryFeedAddress != address) {
            SecurityCenterBatteryFeed.clear(appContext, batteryFeedAddress, batteryFeedSupport,
                sessionId = batteryFeedSessionId)
        }
        batteryFeedAddress = address
        batteryFeedSupport = support
        batteryFeedSessionId = publicationSessionId
        SecurityCenterBatteryFeed.publish(appContext, address, batteryLeft, batteryRight, batteryCase,
            readingAtMs = lastBatteryReadingAtMs, model = modelNumber, support = support,
            sessionId = publicationSessionId)
        // Send the real sample before noteBatteryReceived can retire this read-only session.
        support?.let {
            FastConnectBattery.publish(appContext, address, batteryLeft, batteryRight, batteryCase,
                batteryLeftCharging, batteryRightCharging, batteryCaseCharging,
                modelNumber = modelNumber, readingAtMs = lastBatteryReadingAtMs, support = it)
        }
    }

    private fun clearBatteryFeed() {
        // 断连/会话结束：读数时刻一起清掉，别让下一会话继承旧读数的新鲜度。
        lastBatteryReadingAtMs = 0L
        state.batteryRefreshMisses = 0
        val address = batteryFeedAddress
        val support = batteryFeedSupport
        val publicationSessionId = batteryFeedSessionId
        batteryFeedAddress = ""
        batteryFeedSupport = null
        batteryFeedSessionId = -1L
        if (address.isNotEmpty()) SecurityCenterBatteryFeed.clear(appContext, address, support,
            sessionId = publicationSessionId)
    }

    /** Called by the connect loop after revalidating its session under pendingControls. */
    private fun applyDiscoveredSystemLink(device: BluetoothDevice?, reading: Boolean?) {
        val targetChanged = device != null && !device.address.equals(airPodsDevice?.address, true)
        if (device != null && targetChanged) {
            // Publish B's address before notifying any reader about B's link.
            clearBatteryFeed()
            mediaCoordinator.selectTarget(device.address)
            airPodsDevice = device
        }
        updateSystemLink(reading, targetChanged)
    }

    /** Uses the existing connect-loop observation; no extra polling or device wakeup. */
    private fun updateSystemLink(up: Boolean?) = updateSystemLink(up, targetChanged = false)

    private fun updateSystemLink(up: Boolean?, targetChanged: Boolean = false, preserveEarlyCloseHold: Boolean = false) = synchronized(pendingControls) {
        // Retain a same-target observation on an unreadable sample; a new target inherits nothing.
        if (up == null && !targetChanged) return@synchronized
        val now = android.os.SystemClock.elapsedRealtime()
        if (targetChanged || (up == false && !preserveEarlyCloseHold)) clearEarlyLidClosed()
        if (up == true && earlyLidClosedActive(now)) return@synchronized
        val linkUsable = up == true
        if (!linkUsable && systemLinkUp) openingProbes.disconnect(now)
        connectionPolicy.observeSystemLink(linkUsable, now)
        val changed = state.systemLinkObservation != up || targetChanged
        state.systemLinkObservation = up
        if (!linkUsable) clearBatteryFeed()
        if (changed) {
            traceConnection("system_link=$up")
            notifyState()
        }
    }

    /** Require case link for case-only features (Apple: no case connection →no case features). */
    private fun requireCaseConnected(): Int {
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!confirmedControlReady) return AirPodsResult.ERR_NOT_READY
        if (!isCaseConnected) {
            statusMessage = "充电盒未连接，暂无法使用充电盒设置"
            notifyState()
            return AirPodsResult.ERR_CASE_NOT_CONNECTED
        }
        return AirPodsResult.OK
    }

    private fun observeEnhancementPreference() {
        if (enhancementPreferenceListener != null) return
        fun invalidateEvidence(preserveEarPlayback: Boolean = false) = synchronized(pendingControls) {
            if (enhancementsPaused) releaseConnectionReservation()
            invalidateRuntimeEnvironment(preserveEarPlayback)
        }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY ||
                key == me.hyperpods.bridge.service.LidPopupPreferences.FEATURE_ID ||
                key == me.hyperpods.bridge.service.LidIslandPreferences.FEATURE_ID) synchronized(pendingControls) {
                openingProbes.disconnect(android.os.SystemClock.elapsedRealtime())
                if (connectionPolicy.isOpeningProbe()) connectionWake.signal(state.connectLoopGeneration)
            }
            if (key == SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN)
                mediaCoordinator.refreshAutomaticAudioReturnPreference()
            if (key == null || key == me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY) {
                invalidateEvidence(preserveEarPlayback = true)
                if (running.get()) thread(name = "HyperPods-runtime-resume", isDaemon = true) {
                    refreshRuntimeEnvironment()
                }
            }
        }
        enhancementPreferenceListener = listener
        prefs.registerOnSharedPreferenceChangeListener(listener)
        // An import can finish after construction read the old choice but before start
        // registered this listener. Subscribe first, then reconcile the latest saved policy.
        mediaCoordinator.refreshAutomaticAudioReturnPreference()
        invalidateEvidence()
    }

    fun start() {
        TransparencyTuningEndpoint.attach(this) { transparencyTuning.open() }
        observeEnhancementPreference()
        synchronized(pendingControls) { state.retiredCaseSession = 0L }
        observePairingChanges()
        // 外部重启（服务 onStart / 用户重连 / 抢占）意味着上一轮故障已被用户动作打断，计数归零。
        desiredRunning = true
        watchdogRestarts = 0
        startLoop()
    }

    /** 看门狗内部重启入口：不重置 [watchdogRestarts]，否则同一故障会被无限重启。 */
    private fun startLoop(expectedSessionId: Long? = null) {
        val loopGeneration = synchronized(pendingControls) {
            if (expectedSessionId != null && (!desiredRunning || controlSessionId != expectedSessionId)) null
            else if (!running.compareAndSet(false, true)) null
            else {
                state.retiredCaseSession = 0L
                connectInProgress = false
                val generation = ++state.connectLoopGeneration
                connectionWake.start(generation)
                localUiWakeObserver?.close()
                localUiWakeObserver = UiSessionRegistry.observeVisibility {
                    connectionWake.signalChanged(generation, "local-ui", UiSessionRegistry.isAnySurfaceVisible())
                }
                mediaActions.onPlaybackActivityChanged = { active ->
                    val wake = if (active) synchronized(pendingControls) {
                        clearEarlyLidClosed()
                        clearCaseSleepHidden()
                    } else false
                    if (wake) notifyState()
                    if (!(active && !connected && multiDeviceDesired && !systemLinkUp)) {
                        connectionWake.signalChanged(generation, "playback", active)
                    }
                }
                generation
            }
        } ?: return
        statusMessage = state.rejectionMessage.ifEmpty {
            if (state.selectedAddress.isNotEmpty()) appContext.getString(R.string.connection_checking_selected_model)
            else if (multiDeviceEnabled) appContext.getString(R.string.connection_control_standby) else appContext.getString(R.string.connection_searching)
        }
        notifyState()
        // Ear-pause ownership also needs playback edges in single-device mode.
        mediaActions.start()
        transport.startConnectLoop {
            try {
                refreshRuntimeEnvironment()
                tryConnectLoop(loopGeneration)
            } catch (t: Throwable) {
                // 循环里的 `findAirPodsDevice()` 在**旧 try 之外**，它内部调 `adapter.isEnabled` /
                // `bondedDevices` 时若蓝牙服务重启或 BLUETOOTH_CONNECT 被撤销会抛异常 —— 线程直接死掉，
                // 而 running 还是 true，`start()` 的 CAS 从此恒为 no-op、也没有看门狗重建：
                // 控制通道永久停摆，只有新建会话才恢复。这里必须复位。
                android.util.Log.e(TAG, "connect loop crashed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                synchronized(pendingControls) {
                    // stop/start can replace this worker while an old platform call unwinds.
                    if (state.connectLoopGeneration != loopGeneration) return@synchronized
                    stopConnectionWakeups(loopGeneration)
                    running.set(false)
                    // A reader is no longer current once running clears. Retire its physical
                    // session before the watchdog can restart around a live-looking socket.
                    closeSocket()
                    // L5 看门狗：循环意外结束后按次数有界重启；正常 stop() 时 desiredRunning=false，什么都不做。
                    when (val decision = ConnectionWatchdogPolicy.next(desiredRunning, watchdogRestarts)) {
                        null -> Unit
                        is ConnectionWatchdogPolicy.Decision.Restart -> {
                            watchdogRestarts = decision.attempt
                            Log.e(
                                TAG,
                                "connect loop ended unexpectedly — restart #" + decision.attempt +
                                    "/${ConnectionWatchdogPolicy.MAX_RESTARTS} in " +
                                    "${ConnectionWatchdogPolicy.RESTART_DELAY_MS}ms"
                            )
                            statusMessage = appContext.getString(R.string.connection_recovering_attempt, decision.attempt)
                            notifyState()
                            val expectedSessionId = controlSessionId
                            transport.scheduleWatchdog(ConnectionWatchdogPolicy.RESTART_DELAY_MS,
                                stillAuthorized = { desiredRunning && controlSessionId == expectedSessionId },
                                restart = { startLoop(expectedSessionId) })
                        }
                        ConnectionWatchdogPolicy.Decision.GiveUp -> {
                            desiredRunning = false
                            Log.e(TAG, "connect loop crashed repeatedly — auto-restart stopped")
                            statusMessage = appContext.getString(R.string.connection_recovery_stopped)
                            notifyState()
                        }
                    }
                }
            }
        }
    }

    /** Caller owns pendingControls and has established this worker still owns the lifecycle. */
    private fun stopConnectionWakeups(loopGeneration: Long) {
        traceConnection("loop_stopped")
        connectionWake.stop(loopGeneration)
        localUiWakeObserver?.close()
        localUiWakeObserver = null
        mediaActions.onPlaybackActivityChanged = null
    }

    fun stop() {
        TransparencyTuningEndpoint.detach(this)
        transparencyTuning.close()
        enhancementPreferenceListener?.let(prefs::unregisterOnSharedPreferenceChangeListener)
        enhancementPreferenceListener = null
        pairingReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        pairingReceiver = null
        desiredRunning = false
        watchdogRestarts = 0
        // 会话结束：connected / controlReady / 代次 / 清队列 全在**同一把 pendingControls 锁**里更新 ——
        // 任何上一会话残留的排队动作都不得再出队执行（与 submitControl、出队对账共用同一把锁）。
        synchronized(pendingControls) {
            clearEarlyLidClosed()
            openingProbes.disconnect(android.os.SystemClock.elapsedRealtime())
            stopConnectionWakeups(state.connectLoopGeneration)
            state.connectLoopGeneration++
            running.set(false)
            invalidateRuntimeEnvironment()
            connectInProgress = false
            mediaCoordinator.cancelEarPause()
            clearBatteryFeed()
            invalidateControlAdmission()
            connected = false
        }
        // **先关 socket，再 cancel**：closeSocket() 会把 socket 置 null 并让 reader 尾块不再记"控制通道掉线"。
        // 原来 cancel 在前、closeSocket 在后，中间那段（含 FindMyCaseSound 的真实清理）里若耳机刚好拆链，
        // reader 会再走一遍 noteControlDropped(CONTROL_EOF)，把"用户主动停"覆盖成"刚掉线"，
        // 诊断与 300s 恢复预算跟着错位。
        closeSocket()
        connectionPolicy.cancel(LinkDropReason.NONE)
        modeState.releasePending()
        pendingAudioTakeover = null
        mediaActions.stop()
        isCaseConnected = false
        batteryCase = -1
        statusMessage = appContext.getString(R.string.connection_stopped)
        notifyState()
    }

    /** Check identity under the same monitor held through the actual protocol write. */
    fun setNoiseModeForSession(mode: Int, expectedSession: Long, expectedAddress: String): Int =
        synchronized(pendingControls) {
            // Keep submitControl's synchronous admission and the identity check atomic,
            // but promote a probe only after setNoiseMode accepts the physical write.
            when (ControlSubmitPolicy.decideSubmit(connected, controlReady, queueWhileHandshaking = false)) {
                ControlSubmitPolicy.SubmitDecision.RUN_NOW -> Unit
                ControlSubmitPolicy.SubmitDecision.REJECT_NOT_CONNECTED ->
                    return@synchronized AirPodsResult.ERR_NOT_CONNECTED
                ControlSubmitPolicy.SubmitDecision.REJECT_NOT_READY,
                ControlSubmitPolicy.SubmitDecision.QUEUE -> return@synchronized AirPodsResult.ERR_NOT_READY
            }
            if (expectedSession != controlSessionId || expectedAddress.isBlank() ||
                !expectedAddress.equals(connectedDeviceAddress, ignoreCase = true)) AirPodsResult.ERR_NOT_READY
            else setNoiseMode(mode)
        }

    /** An explicit Off click may restore permission only on its accepting physical session. */
    fun ensureOffModeForSession(expectedSession: Long, expectedAddress: String): Int =
        submitControl("setBoolFeature:allow_off", queueWhileHandshaking = false) {
            if (expectedSession != controlSessionId || expectedAddress.isBlank() ||
                !expectedAddress.equals(connectedDeviceAddress, ignoreCase = true)) AirPodsResult.ERR_NOT_READY
            else OffModePermission.ensure(offModePermittedInSession(),
                { setBoolFeature(BoolFeature.ALLOW_OFF.id, true) },
                { connected && controlReady && expectedSession == controlSessionId &&
                    expectedAddress.equals(connectedDeviceAddress, ignoreCase = true) })
        }

    private fun offModePermittedInSession(): Boolean? =
        if (!supportsFeature(BoolFeature.ALLOW_OFF.id)) true else SharedSettingPermission.booleanValue(
            settingsController.settingStatusFields(), BoolFeature.ALLOW_OFF.id)

    fun setNoiseMode(mode: Int): Int = synchronized(pendingControls) {
        if (mode !in NoiseMode.OFF..NoiseMode.ADAPTIVE) return AirPodsResult.ERR_INVALID_ARG
        if (connected && !currentModel().supportsNoiseMode(mode)) {
            return AirPodsResult.ERR_UNSUPPORTED
        }
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        val allowOff = offModePermittedInSession()
        val code = modeWriter.request(mode, connected, allowOff, android.os.SystemClock.elapsedRealtime())
        Log.i(TAG, "setNoiseMode mode=$mode aacpValue=${mode + 1} allowOff=$allowOff result=$code controlOnly=true")
        if (code != AirPodsResult.OK) return code
        // Only an accepted physical control promotes the read-only battery probe.
        connectionPolicy.noteControlRequested(android.os.SystemClock.elapsedRealtime())
        statusMessage = "Set mode=${mode + 1} (sent)"
        notifyState()
        return AirPodsResult.OK
    }

    /** Page-open refresh is read-only: a stored choice is never device confirmation. */
    fun settleUiNoiseMode() {
        modeState.expirePending(android.os.SystemClock.elapsedRealtime())
        notifyState()
    }

    private fun persistPreferred(mode: Int) {
        preferredNoiseMode = mode
        settingsPrefs.edit()
            .putInt(KEY_PREFERRED_MODE, mode)
            .putBoolean(KEY_USER_CHOSE_TRANSPARENCY, mode == NoiseMode.TRANSPARENCY)
            .apply()
    }

    private fun persistBeforeTransparency(mode: Int) {
        if (mode == NoiseMode.TRANSPARENCY) return
        modeBeforeLastTransparency = mode
        settingsPrefs.edit().putInt(KEY_BEFORE_TRANSPARENCY, mode).apply()
    }

    fun setEarDetection(enabled: Boolean): Int = settingsController.setEarDetection(enabled)

    fun setConversational(enabled: Boolean): Int = settingsController.setConversational(enabled)

    fun setAdaptiveVolume(enabled: Boolean): Int = settingsController.setAdaptiveVolume(enabled)

    fun applyScopedBooleanEdit(edit: me.hyperpods.bridge.backend.ScopedBooleanEdit): Int =
        when (edit.id) {
            "multi_device", SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN -> synchronized(pendingControls) {
                if (!confirmedControlReady || edit.sessionId != controlSessionId ||
                    !connectedDeviceAddress.equals(edit.address, true)) AirPodsResult.ERR_SUPERSEDED
                else if (edit.id == "multi_device") setMultiDeviceEnabled(edit.target)
                else setBoolFeature(edit.id, edit.target)
            }
            else -> settingsController.applyScopedBooleanEdit(edit)
        }

    private val findRouteOwner = me.hyperpods.bridge.backend.FindRouteOwner()

    private fun headsetCall() = state.peerAudio.occupancy == "remote_call" ||
        aacp.audioSource?.type == AACPManager.Companion.AudioSourceType.CALL

    fun applyFindRouteLease(lease: me.hyperpods.bridge.backend.FindRouteLease): Int = synchronized(pendingControls) {
        if (lease.sessionId <= 0 || lease.address.isBlank()) return AirPodsResult.ERR_INVALID_ARG
        if (lease.action != me.hyperpods.bridge.backend.FindRouteLease.Action.RELEASE) {
            if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
            if (!confirmedControlReady || controlSessionId != lease.sessionId ||
                !connectedDeviceAddress.equals(lease.address, true) || headsetCall() ||
                me.hyperpods.bridge.utils.CommunicationAudio.active(
                    appContext.getSystemService(android.media.AudioManager::class.java)) != false)
                return AirPodsResult.ERR_NOT_READY
        }
        val accepted = findRouteOwner.apply(lease) { WearRouteState.publishFindRoute(appContext, lease) }
        if (accepted) AirPodsResult.OK else AirPodsResult.ERR_NOT_READY
    }

    /**
     * Adaptive Audio strength (AUTO_ANC_STRENGTH 0x2E).
     * [strength] is UI scale 0..100 (0=更多环境声, 100=更强自适应降噪).
     */
    fun setAdaptiveAncStrength(strength: Int): Int = settingsController.setAdaptiveAncStrength(strength)

    /** Scope, physical mode report and the write are protected by the control-session monitor. */
    fun setAdaptiveAncStrengthScoped(strength: Int, sessionId: Long, address: String): Int =
        setAdaptiveAncStrengthForSession(strength, sessionId, address, requireAdaptiveMode = true)

    /** App/native editors keep their existing accepted-mode behavior; notifications need readback. */
    fun setAdaptiveAncStrengthForSession(strength: Int, sessionId: Long, address: String,
        requireAdaptiveMode: Boolean): Int =
        submitControl("setAdaptiveAncStrengthScoped", queueWhileHandshaking = false) {
            ScopedAdaptiveStrengthControl.write(strength, sessionId, address,
                controlSessionId, connectedDeviceAddress, confirmedControlReady,
                supportsFeature("adaptive_strength"), listeningModeReadback,
                requireAdaptiveMode,
                settingsController::setAdaptiveAncStrength)
        }

    fun setCustomEqEnabled(enabled: Boolean): Int = settingsController.setCustomEqEnabled(enabled)

    fun setCustomEq(low: Int, mid: Int, high: Int): Int = settingsController.setCustomEq(low, mid, high)

    fun applySharedEqEdit(edit: me.hyperpods.bridge.backend.SharedEqEdit): Int =
        settingsController.applySharedEqEdit(edit)

    /**
     * Mic mode: 0 automatic, 1 always right, 2 always left (AACP MIC_MODE 0x01).
     */
    fun setMicMode(mode: Int): Int = settingsController.setMicMode(mode)

    /**
     * In-case docking chime (AACP 0x31). Requires charging case to be reporting
     * (same gate as Apple: no case link →cannot change case-related features).
     */
    fun setInCaseToneEnabled(enabled: Boolean): Int = settingsController.setInCaseToneEnabled(enabled)

    /**
     * 充电盒提示音量 0..100,只发 AACP IN_CASE_TONE_VOLUME 0x40。
     *
     * 旧实现同时发 0x40 + 0x1F 并用 `okId || okChime` 判成功 —— 两种设置混淆,且只要有一条
     * 成功就算成功。现在只碰 0x40,失败不落盘,断连 / 握手未完成由 [ToneVolumeWriter] 拒发
     * (不因一次设置去拉起链路)。
     */
    fun setInCaseToneVolume(volume: Int): Int = settingsController.setInCaseToneVolume(volume)

    /**
     * 提示声音量写入:成功才落盘,断连拒发(不自动重连)。见 [ToneVolumeWriter]。
     * 与 [setInCaseToneVolume] 各发各的 opcode(0x1F / 0x40),互不夹带。
     */
    fun setToneVolume(volume: Int): Int = settingsController.setToneVolume(volume)

    fun applyScopedToneEdit(edit: me.hyperpods.bridge.backend.ScopedToneEdit): Int =
        settingsController.applyScopedToneEdit(edit)

    /** Current value of one of the table-driven on/off settings. */
    fun boolFeature(id: String): Boolean = if (id == SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN)
        state.automaticAudioReturn else settingsController.boolFeature(id)

    /**
     * Shared settings need a live connection. Save only a successful explicit write;
     * ordinary host-owned settings retain offline persistence. Device reports stay read-only.
     */
    fun setBoolFeature(id: String, enabled: Boolean): Int =
        if (id == SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN) {
            if (enabled && enhancementAccess.operationResult != AirPodsResult.OK) enhancementAccess.operationResult
            else mediaCoordinator.setAutomaticAudioReturnEnabled(enabled)
        } else settingsController.setBoolFeature(id, enabled)

    /** Hearing Aid (AACP 0x2C) — [enrolled, enabled], two bytes, toggled together. */
    /**
     * Apple's accessibility feature. 0x2C takes two bytes: enrolled, then enabled
     * (LibrePods control_commands.md). We drive them together — enrolling without enabling (or
     * the reverse) is not a state the settings UI ever offers.
     */
    fun setHearingAidEnabled(enabled: Boolean): Int = settingsController.setHearingAidEnabled(enabled)

    /**
     * Send one control command addressed by name or raw id, for the settings whose value range is
     * not documented well enough to ship a UI for yet.
     *
     * @param name either the enum name (`PPE_CAP_LEVEL_CONFIG`) or a hex id (`0x38`); case-insensitive
     * @return [AirPodsResult.OK] when the packet went out, negative on bad input / link down
     */
    fun probeCommand(name: String, value: Int): Int = synchronized(pendingControls) {
        val trimmed = name.trim()
        val cmd = AACPManager.Companion.ControlCommandIdentifiers.entries.firstOrNull {
            it.name.equals(trimmed, ignoreCase = true)
        } ?: run {
            val hex = trimmed.removePrefix("0x").removePrefix("0X")
            val parsed = hex.toIntOrNull(16)
            if (parsed == null || parsed !in 0x00..0xFF) {
                Log.w(TAG, "probe: 认不出命令名 $name")
                return AirPodsResult.ERR_INVALID_ARG
            }
            AACPManager.Companion.ControlCommandIdentifiers.fromByte(parsed.toByte())
        } ?: run {
            Log.w(TAG, "probe: $trimmed 不在已知命令枚举里")
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (!connected) {
            Log.w(TAG, "probe ${cmd.name}: 未连接")
            return AirPodsResult.ERR_NOT_CONNECTED
        }
        if (!AirPodsModels.isKnown(modelNumber)) return AirPodsResult.ERR_UNSUPPORTED
        if (!controlReady) return AirPodsResult.ERR_NOT_READY
        if (cmd == AACPManager.Companion.ControlCommandIdentifiers.CROWN_ROTATION_DIRECTION) return AirPodsResult.ERR_UNSUPPORTED
        // Range check: value is a byte on the wire, so 256 / -1 would silently become 0x00 / 0xFF.
        if (value !in 0..0xFF) {
            Log.w(TAG, "probe ${cmd.name}: 值 $value 不在 0..255")
            return AirPodsResult.ERR_INVALID_ARG
        }
        // These change who owns the audio or what the stem does — not something a blanket
        // "try a few values" probe should be able to set.
        if (cmd in PROBE_FORBIDDEN) {
            Log.w(TAG, "probe: ${cmd.name} 会改变音频所有权/手势归属，拒绝盲发")
            return AirPodsResult.ERR_INVALID_ARG
        }
        val ok = runCatching { aacp.sendControlCommand(cmd.value, value) }.getOrDefault(false)
        Log.i(TAG, "probe ${cmd.name}(0x%02X)=$value sent=$ok".format(cmd.value.toInt() and 0xFF))
        notifyState()
        return if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL
    }

    /** Currently selected index of a table-driven value-list setting. */
    fun choiceFeature(id: String): Int = settingsController.choiceFeature(id)

    /** Select one of the values of a table-driven setting; an out-of-range index is rejected. */
    fun setChoiceFeature(id: String, index: Int): Int = settingsController.setChoiceFeature(id, index)

    /**
     * Configure which listening modes the stem long-press cycles through.
     * AACP LISTENING_MODE_CONFIGS (0x1A) bitmask; at least 2 modes required.
     */
    fun setLongPressNoiseModes(mask: Int): Int = settingsController.setLongPressNoiseModes(mask)

    fun applySharedListeningMaskEdit(edit: me.hyperpods.bridge.backend.SharedListeningMaskEdit): Int =
        settingsController.applySharedListeningMaskEdit(edit)

    fun applyScopedGestureEdit(edit: me.hyperpods.bridge.backend.ScopedGestureEdit): Int =
        settingsController.applyScopedGestureEdit(edit)

    private fun supportedListeningMask(): Int = settingsController.supportedListeningMask()

    /**
     * @param action 0 = 聆听模式, 1 = 手机助理（小爱等）
     *
     * Critical: LibrePods uses STEM_CONFIG (0x39) longPressCustomized so the host
     * receives STEM_PRESS instead of firmware auto-cycling listening modes.
     */
    fun setPressHoldLeft(action: Int): Int = settingsController.setPressHoldLeft(action)

    /** Right-bud action uses the same 0=listening / 1=phone-assistant mapping. */
    fun setPressHoldRight(action: Int): Int = settingsController.setPressHoldRight(action)

    /** Restore only the current host event subscription. */
    private fun applyHoldAndStemToHeadset(): Boolean = settingsController.applyHoldAndStemToHeadset()

    /** pressType 0/1/2 →action code 0..4 */
    fun stemPressAction(pressType: Int): Int = settingsController.stemPressAction(pressType)

    fun setStemPressAction(pressType: Int, action: Int): Int = settingsController.setStemPressAction(pressType, action)

    fun setMultiDeviceEnabled(enabled: Boolean): Int = mediaCoordinator.setMultiDeviceEnabled(enabled)

    // The last verified profile survives disconnect and pending selection for imports.
    // Only an explicit edit must also match the current selection, even while offline.
    internal fun applyScopedChoice(edit: me.hyperpods.bridge.backend.ScopedChoiceEdit): Int =
        synchronized(pendingControls) {
            if (edit.sessionId != controlSessionId || edit.address.isBlank()) return AirPodsResult.ERR_SUPERSEDED
            val press = edit.pressType
            if (edit.offline) {
                if (press == null || connected || !edit.address.equals(preferenceTarget(), true))
                    return AirPodsResult.ERR_SUPERSEDED
            } else if (!confirmedControlReady || !edit.address.equals(connectedDeviceAddress, true)) {
                return AirPodsResult.ERR_SUPERSEDED
            }
            if (press != null) {
                if (edit.index !in 0..STEM_CYCLE) return AirPodsResult.ERR_INVALID_ARG
                return setStemPressAction(press, edit.index)
            }
            submitControl("applyScopedChoice", queueWhileHandshaking = false) {
                if (edit.id == "mic_mode") setMicMode(edit.index) else setChoiceFeature(edit.id, edit.index)
            }
        }

    private fun preferenceTarget() = state.selectedAddress.ifEmpty {
        airPodsDevice?.address ?: boundSettingsAddress.orEmpty()
    }

    internal fun applyConnectionPreference(edit: me.hyperpods.bridge.backend.ScopedBooleanEdit): Int =
        synchronized(pendingControls) {
            if (edit.sessionId != controlSessionId || !edit.address.equals(preferenceTarget(), true))
                return AirPodsResult.ERR_SUPERSEDED
            setAutomaticConnectionEnabled(edit.target)
        }

    fun setAutomaticConnectionEnabled(enabled: Boolean): Int = synchronized(pendingControls) {
        if (boundSettingsAddress == null || !preferenceTarget().equals(boundSettingsAddress, true))
            return AirPodsResult.ERR_NOT_READY
        settingsController.setAutomaticConnectionEnabled(enabled)
    }

    /** Import updates local event mappings only; it cannot acquire a connection or write the buds. */
    internal fun refreshImportedLocalPreferences(address: String?) = synchronized(pendingControls) {
        if (address == null || !address.equals(boundSettingsAddress, true)) return@synchronized
        val target = boundSettingsPrefs ?: return@synchronized
        stemPressActions[0] = target.getInt(KEY_STEM_SINGLE, STEM_PLAY_PAUSE).coerceIn(0, STEM_CYCLE)
        stemPressActions[1] = target.getInt(KEY_STEM_DOUBLE, STEM_NEXT).coerceIn(0, STEM_CYCLE)
        stemPressActions[2] = target.getInt(KEY_STEM_TRIPLE, STEM_PREV).coerceIn(0, STEM_CYCLE)
        // Disabling takes effect now; enabling waits for an explicit connect or normal reload.
        if (!target.getBoolean(KEY_AUTO_CONNECT, true)) automaticConnectionEnabled = false
        notifyState()
    }

    /** Called by explicit connect entry points, never by an import or automatic takeover. */
    internal fun applySavedConnectionPreferences(address: String? = boundSettingsAddress) =
        synchronized(pendingControls) {
            val pending = me.hyperpods.bridge.preferences.LocalPreferenceStore.CONNECTION_PENDING
            address?.let {
                val target = devicePreferences(it)
                if (target.getBoolean(pending, false)) {
                    if (it.equals(boundSettingsAddress, true)) automaticConnectionEnabled = target.getBoolean(KEY_AUTO_CONNECT, true)
                    target.edit().remove(pending).apply()
                }
            }
            if (prefs.getBoolean(pending, false)) {
                val multi = prefs.getBoolean("multi_device", true)
                if (multi != multiDeviceDesired) mediaCoordinator.setMultiDeviceEnabled(multi)
                prefs.edit().remove(pending).apply()
            }
        }

    internal fun renameForSession(edit: me.hyperpods.bridge.backend.ScopedRenameEdit): Int = synchronized(pendingControls) {
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!ControlSubmitPolicy.isSameSession(edit.sessionId, edit.address, controlSessionId, connectedDeviceAddress))
            return AirPodsResult.ERR_NOT_READY
        submitControl("setDeviceName", queueWhileHandshaking = false) { setDeviceName(edit.name) }
    }

    /**
     * LibrePods setName: AACP RENAME (0x1A) + Bluetooth alias + prefs.
     * Name is stored on the buds (syncs to other Apple hosts) and local BT alias.
     */
    fun setDeviceName(name: String): Int = synchronized(pendingControls) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) {
            return AirPodsResult.ERR_INVALID_ARG
        }
        // UTF-8 length limit for AACP rename packet (size is one byte)
        val utf8 = try {
            trimmed.toByteArray(Charsets.UTF_8)
        } catch (_: Throwable) {
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (utf8.isEmpty() || utf8.size > 64) return AirPodsResult.ERR_INVALID_ARG
        if (!AirPodsModels.isKnown(modelNumber)) return AirPodsResult.ERR_UNSUPPORTED
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!controlReady) return AirPodsResult.ERR_NOT_READY

        run {
            val ok = try {
                aacp.sendRename(trimmed)
            } catch (t: Throwable) {
                Log.w(TAG, "sendRename", t)
                false
            }
            if (!ok) {
                Log.w(TAG, "sendRename failed")
                return AirPodsResult.ERR_PROTOCOL
            }
        }

        deviceName = trimmed
        prefs.edit().putString(KEY_DEVICE_NAME, trimmed)
            .putString("$KEY_DEVICE_NAME:${connectedDeviceAddress.uppercase()}", trimmed).apply()
        applyBluetoothAlias(trimmed)
        statusMessage = RenameOfflineNotice.message(connected, multiDeviceEnabled, trimmed)
        notifyState()
        Log.i(TAG, "setDeviceName: length=${trimmed.length} connected=$connected")
        return AirPodsResult.OK
    }

    @SuppressLint("MissingPermission")
    private fun applyBluetoothAlias(name: String) {
        val device = airPodsDevice ?: return
        try {
            // Public API on API 31+; reflection fallback for older / OEM
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                device.alias = name
            } else {
                val m = BluetoothDevice::class.java.getMethod("setAlias", String::class.java)
                m.invoke(device, name)
            }
            Log.i(TAG, "BT alias updated (name redacted)")
        } catch (t: Throwable) {
            Log.d(TAG, "setAlias: ${t.message}")
        }
    }

    /**
     * AirPods Pro 2 / AirPods 4 charging-case speaker via Find My BLE (AirGuard protocol).
     * Nearby only —does not use iCloud Find My network.
     */
    fun playCaseFindSound(): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("in_case_tone")) return AirPodsResult.ERR_UNSUPPORTED
        val gate = requireCaseConnected()
        if (gate != AirPodsResult.OK) {
            return gate
        }
        if (findMyCaseSound.isBusy()) {
            statusMessage = "查找充电盒进行中…"
            notifyState()
            return AirPodsResult.OK
        }
        val mac = airPodsDevice?.address
        val sessionId = controlSessionId
        val started = findMyCaseSound.play(bondedAddress = mac) { msg ->
            synchronized(pendingControls) {
                if (confirmedControlReady && controlSessionId == sessionId &&
                    airPodsDevice?.address.equals(mac, true)) {
                    statusMessage = msg
                    notifyState()
                    Log.i(TAG, "findCase: $msg")
                }
            }
        }
        if (!started) {
            // play() 已经把失败原因交给回调。这里若再写「正在查找」并返回 OK，
            // 设置页和 App 都会把没启动的扫描显示成已开始。
            Log.w(TAG, "playCaseFindSound did not start")
            return AirPodsResult.ERR_NOT_READY
        }
        statusMessage = "正在查找充电盒…"
        notifyState()
        return AirPodsResult.OK
    }

    fun stopCaseFindSound(): Int = synchronized(pendingControls) {
        findMyCaseSound.stop()
        statusMessage = "已停止查找充电盒"
        notifyState()
        return AirPodsResult.OK
    }

    /**
     * LibrePods takeOver("music"):
     * If already own →skip (do NOT reconnect —that caused intermittent 重新连接).
     * Else OWNS=1 + mediaInfo + smartRouting + hijack + connectAudio + delayed play.
     */
    /**
     * Claim the audio back from the other host.
     *
     * @param userInitiated true for explicit selection; automatic media uses false and must
     *   respect calls. Each accepted intent has bounded retries, revoked by pause or a newer
     *   peer handoff; an ownership notification never extends it.
     */
    fun takeOverAudio(userInitiated: Boolean = true): Int = mediaCoordinator.takeOverAudio(userInitiated)
    fun returnAudio(address: String, sessionId: Long, generation: Long): Int = mediaCoordinator.returnAudio(address, sessionId, generation)
    fun refreshPeerCallState() = mediaCoordinator.refreshPeerCallState()

    /**
     * 一行状态快照（`adb logcat -s HyperPods/State`）：出问题时先看这一行，
     * 不用再靠离线回放去猜"模块自己以为处于什么状态"。只读，不改变任何判定。
     */
    private fun logState(reason: String) {
        runCatching { Log.i(STATE_TAG, digestLine(reason)) }
    }

    /**
     * 状态快照字符串（只读）。除了 [logState]，服务 dump 也用它：
     * `adb shell dumpsys activity service me.hyperpods.bridge.debug/.service.AirPodsControlService`
     * —— 不用等状态转换，随时能看当前内部状态。
     */
    internal fun digestLine(reason: String): String = runCatching {
        val ear = "L=" + (if (leftStablyWorn) "in" else "out") +
            " R=" + (if (rightStablyWorn) "in" else "out")
        StateDigest(
            reason = reason,
            connected = connected,
            controlReady = controlReady,
            multiDevice = multiDeviceEnabled,
            peerHoldsAudio = peerHoldsAudio,
            listeningMode = uiNoiseMode,
            earWorn = ear,
            media = mediaActions.mediaState(),
        ).format()
    }.getOrElse { "reason=" + reason + " unavailable (" + it.javaClass.simpleName + ")" }

    internal fun connectionTrace(): List<String> = state.connectionTrace.snapshot()

    private fun traceConnection(event: String, loopGeneration: Long = state.connectLoopGeneration,
        sessionId: Long = controlSessionId) {
        state.connectionTrace.recordEvent(android.os.SystemClock.elapsedRealtime(),
            loopGeneration, sessionId, event)
    }

    /**
     * While now < this, losing ownership again is treated as the headset bouncing back to the
     * other host (it keeps playing) and is answered with another claim instead of a yield.
     */
    private var holdOwnershipUntilMs: Long by state::holdOwnershipUntilMs
    private fun macEquals(a: String, b: String): Boolean =
        a.replace("-", ":").equals(b.replace("-", ":"), ignoreCase = true)

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun resolveLocalMac(): String {
        if (enhancementsPaused) return ""
        try {
            val bm = appContext.getSystemService(BluetoothManager::class.java)
            val addr = bm?.adapter?.address.orEmpty()
            if (RuntimeCapabilities.validLocalAddress(addr)) return addr.uppercase()
        } catch (_: Throwable) {
        }
        return runtimeHost.localAddress.takeIf(RuntimeCapabilities::validLocalAddress).orEmpty()
    }

    /** Session event subscriptions are local; shared hold actions follow headset reports. */
    private fun reapplyHoldAndStemConfig() {
        if (!connected || !controlReady || !supportsFeature("stem_single")) return
        val ok = settingsController.applyHoldAndStemToHeadset()
        Log.i(TAG, "restored host stem subscription ok=$ok")
    }

    private fun onControlCommandReceived(packet: ByteArray) {
        settingsController.onControlCommandReceived(packet)
        val holdReport = runCatching { AACPManager.ControlCommand.fromByteArray(packet) }
            .getOrNull()?.identifier == AACPManager.Companion.ControlCommandIdentifiers.CLICK_HOLD_MODE.value
        if (holdReport && !multiDeviceDesired && settingsController.isSettingReported("press_hold_left") &&
            settingsController.isSettingReported("press_hold_right")) reapplyHoldAndStemConfig()
    }

    /**
     * Stem press (opcode 0x19). Host owns single/double/triple via STEM_CONFIG;
     * long-press is host-owned only when 手机助理 is selected for that bud.
     */
    private fun handleStemPress(packet: ByteArray) {
        if (!controlReady || !supportsFeature("stem_single")) return
        Log.i(TAG, "STEM_PRESS len=${packet.size} ${packet.joinToString(" ") { "%02X".format(it) }}")
        val parsed = try {
            aacp.parseStemPressResponse(packet)
        } catch (t: Throwable) {
            Log.w(TAG, "stem parse fail: ${t.message}")
            return
        }
        val (type, bud) = parsed
        val isLeft = bud == AACPManager.Companion.StemPressBudType.LEFT
        Log.i(
            TAG,
            "stem type=$type bud=$bud holdL=$pressHoldLeft holdR=$pressHoldRight " +
                "stem=[${stemPressActions.joinToString()}]"
        )

        when (type) {
            AACPManager.Companion.StemPressType.LONG_PRESS -> {
                val hold = if (isLeft) pressHoldLeft else pressHoldRight
                if (hold == 1) {
                    Log.i(TAG, "long-press →phone assistant")
                    // 「已唤醒」是结果，不是意图：只报"发起了"，且连发时如实说明。
                    statusMessage = if (VoiceAssistantLauncher.launch(appContext)) {
                        "已请求手机助理"
                    } else {
                        "未能再次发起手机助理，请稍后重试"
                    }
                    notifyState()
                } else {
                    cycleListeningModeFromMask()
                }
            }
            AACPManager.Companion.StemPressType.SINGLE_PRESS ->
                dispatchStemAction(stemPressActions[0], "单击")
            AACPManager.Companion.StemPressType.DOUBLE_PRESS ->
                dispatchStemAction(stemPressActions[1], "双击")
            AACPManager.Companion.StemPressType.TRIPLE_PRESS ->
                dispatchStemAction(stemPressActions[2], "三击")
        }
    }

    private fun dispatchStemAction(action: Int, label: String) {
        Log.i(TAG, "dispatch $label →${stemActionLabel(action)} ($action)")
        when (action) {
            STEM_PLAY_PAUSE -> mediaActions.playPause()
            STEM_NEXT -> mediaActions.nextTrack()
            STEM_PREV -> mediaActions.previousTrack()
            STEM_ASSISTANT -> {
                statusMessage = if (VoiceAssistantLauncher.launch(appContext)) {
                    "已请求手机助理"
                } else {
                    "未能再次发起手机助理，请稍后重试"
                }
                notifyState()
            }
            STEM_CYCLE -> cycleListeningModeFromMask()
            else -> mediaActions.playPause()
        }
    }

    /** Cycle to next enabled mode in [longPressNoiseModes] bitmask. */
    private fun cycleListeningModeFromMask() {
        val order = listOf(
            NoiseMode.OFF to 0x01,
            NoiseMode.NOISE_CANCELLATION to 0x02,
            NoiseMode.TRANSPARENCY to 0x04,
            NoiseMode.ADAPTIVE to 0x08
        )
        // allow_off=false 时「关闭」位被排除;不足两种就停止循环,不做任何自动切换。
        val mask = LongPressMaskPolicy.gate(longPressNoiseModes, boolFeature(BoolFeature.ALLOW_OFF.id), supportedListeningMask())
        val enabled = order.filter { (mask and it.second) != 0 }.map { it.first }
        if (enabled.size < 2) {
            Log.w(TAG, "cycleListening: need ≥2 modes mask=0x${mask.toString(16)}")
            return
        }
        val cur = uiNoiseMode
        val idx = enabled.indexOf(cur).let { if (it < 0) 0 else (it + 1) % enabled.size }
        val next = enabled[idx]
        Log.i(TAG, "software cycle ${modeName(cur)} →${modeName(next)}")
        setNoiseMode(next)
    }

    @SuppressLint("MissingPermission")
    private fun tryConnectLoop(loopGeneration: Long) {
        var loggedIdleStop = false
        while (running.get() && state.connectLoopGeneration == loopGeneration) {
            // Capture before platform reads: an event racing the following observation is retained.
            val iterationWake = connectionWake.checkpoint(loopGeneration) ?: return
            refreshRuntimeEnvironment()
            var attemptMs = 0L
            var systemLinkUp = false
            var noCandidateBackoff = false
            // Link state as it stood when this iteration tried to connect. Distinct from the
            // later reading: the platform may bring an ACL up while the attempt is blocking.
            var attemptSystemLinkUp = false
            var iterationSessionId = synchronized(pendingControls) { controlSessionId }
            // 「在用」= 正在放本地音频，或本模块自己的界面在前台。两者都代表"用户可以立刻
            // 看到结果"，所以控制通道应该马上拉回来，而不是等他手动点重连。
            // 只为读电量打开的通道：读到 / 窗口超时就关掉，别常驻唤醒盒里的耳机。
            // 界面在用、正在播放、或有排队中的控制时都不关（那是用户的会话，不是探针的）。
            var observedInUse = synchronized(pendingControls) {
                if (state.connectLoopGeneration != loopGeneration) return
                if (controlReady && AirPodsModels.isKnown(modelNumber) &&
                    android.os.SystemClock.elapsedRealtime() - state.lastSupportPublishMs >= 10_000L) {
                    publishSupportLease()
                }
                val inUse = isSurfaceInUse()
                connectionPolicy.observeInUse(inUse, android.os.SystemClock.elapsedRealtime())
                // Expire the budget even if every connect attempt failed. Otherwise a
                // disconnected probe never starts its cooldown and each event reopens it.
                retireFinishedBatteryProbe(android.os.SystemClock.elapsedRealtime())
                // 已准入的会话不会因为 10 分钟 TTL 自己变空：到期前在同一会话里补一次 0x0F。
                refreshBatteryIfStale(android.os.SystemClock.elapsedRealtime())
                inUse
            }
            try {
                if (!connected || socket?.isConnected != true || aclLooksGone()) {
                    val observationCurrent = synchronized(pendingControls) {
                        // The ACL read can return after stop/start or a reader replacement.
                        if (state.connectLoopGeneration != loopGeneration) return
                        if (controlSessionId != iterationSessionId) return@synchronized false
                        // Reader/handshake may already have retired this generation.
                        if (connected) {
                            val dropped = socket
                            if (dropped != null) {
                                failCurrentControlSession(dropped, controlSessionId,
                                    LinkDropReason.SYSTEM_LINK_LOST, "AACP disconnected")
                            } else closeSocket()
                        }
                        iterationSessionId = controlSessionId
                        true
                    }
                    if (!observationCurrent) continue
                    val discovery = observeAirPodsDevice()
                    val device = discovery.device
                    if (synchronized(pendingControls) { controlSessionId != iterationSessionId }) continue
                    val systemReading = if (device != null) queryDeviceConnected(device)
                        else if (discovery.readable) false else null
                    val systemObservationCurrent = synchronized(pendingControls) {
                        if (controlSessionId != iterationSessionId) false else {
                            applyDiscoveredSystemLink(device, systemReading)
                            true
                        }
                    }
                    if (!systemObservationCurrent) continue
                    // Same-target unknown observations preserve the last known truth in both the UI
                    // and policy; reflection failure is not a new ACL-down event.
                    val systemConnected = this.systemLinkUp
                    systemLinkUp = systemConnected
                    observedInUse = synchronized(pendingControls) {
                        val inUse = isSurfaceInUse()
                        connectionPolicy.observeInUse(inUse, android.os.SystemClock.elapsedRealtime())
                        if (controlSessionId == iterationSessionId) checkOpeningProbe(device, systemReading)
                        inUse
                    }
                    val automatic = synchronized(pendingControls) {
                        automaticFor(device?.address ?: preferenceTarget())
                    }
                    val canOpenNow = !earlyLidClosedActive(android.os.SystemClock.elapsedRealtime()) &&
                        connectionPolicy.canOpen(
                            multiDeviceDesired, mediaCoordinator.playbackRequestsControl(),
                            android.os.SystemClock.elapsedRealtime(), automatic
                        )
                    if (!canOpenNow) {
                        // 刚为读电量让出通道 ≠ 控制通道坏了，文案别吓人。
                        val passiveStatus = when {
                            state.rejectionMessage.isNotEmpty() -> state.rejectionMessage
                            !automatic -> appContext.getString(R.string.connection_automatic_disabled)
                            connectionPolicy.probeRecentlyFinished(android.os.SystemClock.elapsedRealtime()) ->
                                appContext.getString(R.string.connection_battery_synced)
                            systemConnected -> appContext.getString(R.string.connection_control_unavailable)
                            else -> appContext.getString(R.string.connection_waiting_bluetooth)
                        }
                        synchronized(pendingControls) {
                            if (controlSessionId == iterationSessionId && statusMessage != passiveStatus) {
                                statusMessage = passiveStatus
                                Log.i(TAG, "passive: skip new AACP connection (no local playback or user request)")
                                mediaCoordinator.syncPeerHoldsAudioToBridge()
                                notifyState()
                            }
                        }
                        if (connectionPolicy.isRecoveryStopped() && !loggedIdleStop) {
                            loggedIdleStop = true
                            Log.i(
                                TAG,
                                "idle recovery stop (attempts=${connectionPolicy.recoveryAttempts()}) " +
                                    "— 等用户戴上/打开界面/播放再试"
                            )
                        }
                        // No timer slices while passive. Bluetooth, UI, playback and explicit
                        // requests wake this worker; the bounded fallback covers missed events.
                        if (!awaitIdleConnectionEvent(iterationWake)) return
                        continue
                    }
                    loggedIdleStop = false
                    // The bounded recovery permission above opens only the control channel.
                    if (device != null) {
                        Log.i(TAG, "AACP connect attempt -> ${device.address} systemLink=$systemConnected controlOnly=$multiDeviceEnabled")
                        val attemptStart = android.os.SystemClock.elapsedRealtime()
                        attemptSystemLinkUp = systemConnected
                        val attempt = synchronized(pendingControls) {
                            ConnectionAttempt(iterationSessionId, device.address.uppercase()).takeIf {
                                isCurrentAttempt(it)
                            }?.also {
                                state.retiredCaseSession = 0L
                                connectInProgress = true
                            }
                        }
                        if (attempt == null) continue
                        traceConnection("attempt_start systemLink=$systemConnected", loopGeneration, attempt.sessionId)
                        try {
                            connectDevice(device, attempt)
                        } finally {
                            synchronized(pendingControls) {
                                if (state.connectLoopGeneration != loopGeneration) return@synchronized
                                connectInProgress = false
                                // A published socket belongs to its reader/handshake generation.
                                // Only an unadmitted synchronous failure is settled by this loop.
                                if (isCurrentAttempt(attempt) && !connected &&
                                    connectionPolicy.probeConnectBudgetMs(
                                        android.os.SystemClock.elapsedRealtime(), automaticFor(attempt.address)) != 0L
                                ) {
                                    connectionPolicy.noteAttemptFailed(android.os.SystemClock.elapsedRealtime())
                                    failedConnectAttempts++
                                }
                            }
                        }
                        val attemptEnd = android.os.SystemClock.elapsedRealtime()
                        attemptMs = attemptEnd - attemptStart
                        // A blocking attempt may return after its loop/session was replaced.
                        // Record its origin and duration without borrowing replacement state.
                        traceConnection("attempt_end durationMs=$attemptMs", loopGeneration, attempt.sessionId)
                    } else {
                        val nextStatus = state.rejectionMessage.ifEmpty {
                            appContext.getString(if (discovery.readable) R.string.connection_no_candidate
                                else R.string.connection_service_title)
                        }
                        val statusChanged = synchronized(pendingControls) {
                            if (controlSessionId == iterationSessionId) {
                                val changed = statusMessage != nextStatus
                                statusMessage = nextStatus
                                notifyState()
                                changed
                            } else false
                        }
                        if (statusChanged) {
                            Log.w(TAG, if (discovery.readable) "findAirPodsDevice=null bonded empty or no match"
                                else "findAirPodsDevice unavailable: platform discovery unreadable")
                        }
                        if (discovery.bluetoothOff) {
                            if (!awaitBluetoothEnabledEvent(iterationWake)) return
                            continue
                        }
                        if (discovery.readable) noCandidateBackoff = true
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "connect loop error", t)
                synchronized(pendingControls) {
                    if (running.get() && controlSessionId == iterationSessionId) {
                        closeSocket()
                        statusMessage = state.rejectionMessage.ifEmpty { connectionError(R.string.connection_service_error, t) }
                        notifyState()
                    }
                }
            }
            if (state.connectLoopGeneration != loopGeneration) return
            // Keep the established retry schedule. Connected sessions retain their short
            // liveness/probe check; disconnected waits use events and a low-frequency fallback.
            val wasConnected = connected
            var idleMs = connectRetryPolicy.nextDelay(
                attempted = attemptMs > 0L,
                connectedNow = connected,
                attemptMs = attemptMs,
                recoveryDelayMs = if (!connected) connectionPolicy.nextDelayMs() else 0L,
                // Attempts that blocked while the stack had no ACL cannot have spent a page
                // timeout on the headset; they must not earn the 250ms short retry.
                systemLinkUp = attemptSystemLinkUp,
            )
            // Success/failure counts follow control readiness, not raw L2CAP admission.
            // 空闲退避：最后一次稳定佩戴是「一只都没戴上」（在盒里、拿在手里，或还没确认戴上）。
            // 且连续几次都连不上 → 放慢重试，别每几秒把耳机唤醒一次。
            val idleNoBudInEar = idleWearBackoffAllowed()
            if (!connected && noCandidateBackoff) {
                // Bluetooth is on but no paired AirPods candidate exists: wait at idle fallback pace
                // (still woken immediately by bond/UI/playback/explicit events) instead of 2.5s retries.
                idleMs = maxOf(idleMs, ConnectionWaitPolicy.IDLE_FALLBACK_MS)
            }
            if (!connected && idleNoBudInEar && failedConnectAttempts >= IDLE_AFTER_FAILS) {
                idleMs = maxOf(idleMs, IDLE_RETRY_MS)
                if (failedConnectAttempts == IDLE_AFTER_FAILS) {
                    Log.i(
                        TAG,
                        "耳机都不在耳内且连续 $failedConnectAttempts 次连不上 → 空闲退避：" +
                            "${IDLE_RETRY_MS / 1000}s 试一次（戴上/打开设置页会立刻重试）"
                    )
                }
            }
            if (!connected && attemptMs > 0L) {
                Log.i(
                    TAG,
                    "connect attempt returned after ${attemptMs}ms -> next attempt in ${idleMs}ms"
                )
                traceConnection("retry_wait plannedMs=$idleMs attemptMs=$attemptMs fastStreak=${connectRetryPolicy.fastStreak}",
                    loopGeneration, iterationSessionId)
            }
            val waitStarted = android.os.SystemClock.elapsedRealtime()
            var wakeCheckpoint = iterationWake
            while (running.get() && state.connectLoopGeneration == loopGeneration) {
                val slept = android.os.SystemClock.elapsedRealtime() - waitStarted
                if (slept >= idleMs) break
                // An explicit request might have arrived during connect(), before we could wait.
                if (immediateAttempt) {
                    immediateAttempt = false
                    Log.i(TAG, "立刻重试（页面/用户请求），跳过剩余等待 ${idleMs - slept}ms")
                    break
                }
                // A retained observer cannot start another probe, but still needs a bounded wait.
                val probeBudget = connectionPolicy.probeWaitBudgetMs(android.os.SystemClock.elapsedRealtime(),
                    retainedObservation = connected && keepProbeObservation())
                if (probeBudget == 0L) break
                val waitMs = ConnectionWaitPolicy.nextWaitMs(idleMs - slept, connected, probeBudget)
                try {
                    if (connectionWake.awaitChange(wakeCheckpoint, waitMs) == ConnectionWakeSignal.Result.STOPPED)
                        return
                } catch (_: InterruptedException) {
                    return
                }
                // Capture before the state reads below, preserving another event racing those reads.
                wakeCheckpoint = connectionWake.checkpoint(loopGeneration) ?: return
                synchronized(pendingControls) {
                    if (state.connectLoopGeneration != loopGeneration) return
                    if (controlReady && AirPodsModels.isKnown(modelNumber) &&
                        android.os.SystemClock.elapsedRealtime() - state.lastSupportPublishMs >= 10_000L) {
                        publishSupportLease()
                    }
                }
                // Probe expiry remains a deadline even during a long disconnected backoff.
                if (connectionPolicy.probeConnectBudgetMs(android.os.SystemClock.elapsedRealtime()) == 0L) break
                // Only wake early when the link we believed in just died; while already
                // disconnected keep the full retry delay so we never hammer the headset.
                if (wasConnected && (!connected || socket?.isConnected != true)) break
                val pendingAclDisconnect = synchronized(pendingControls) {
                    val currentTarget = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
                    if (state.pendingAclDisconnectSession == controlSessionId &&
                        state.pendingAclDisconnectAddress.isNotEmpty() &&
                        (currentTarget.isEmpty() || state.pendingAclDisconnectAddress.equals(currentTarget, true))
                    ) {
                        val device = airPodsDevice
                        val session = controlSessionId
                        val sock = socket
                        state.pendingAclDisconnectSession = -1L
                        state.pendingAclDisconnectAddress = ""
                        Triple(device, session, sock)
                    } else null
                }
                if (pendingAclDisconnect != null) {
                    val (device, session, sock) = pendingAclDisconnect
                    val stillConnected = device?.let { queryDeviceConnected(it) }
                    if (stillConnected == false) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        synchronized(pendingControls) {
                            if (state.connectLoopGeneration != loopGeneration) return
                            if (controlSessionId == session) {
                                openingProbes.disconnect(now)
                                clearEarlyLidClosed()
                                if (connected && sock != null) {
                                    failCurrentControlSession(sock, session,
                                        LinkDropReason.SYSTEM_LINK_LOST,
                                        appContext.getString(R.string.connection_control_disconnected))
                                } else if (connected) {
                                    closeSocket()
                                }
                                updateSystemLink(false)
                            }
                        }
                        Log.i(TAG, "ACL disconnected -> immediate session teardown")
                        break
                    }
                }
                // Explicit requests do not wait for another timer after waking.
                if (immediateAttempt) {
                    immediateAttempt = false
                    break
                }
                // UI/playback observers only signal; the worker reads the current condition.
                // Continuous foreground/playback therefore retains normal retry pacing.
                val becameInUse = !connected && synchronized(pendingControls) {
                    val inUse = isSurfaceInUse()
                    val becameActive = inUse && !observedInUse
                    if (inUse != observedInUse) {
                        connectionPolicy.observeInUse(inUse, android.os.SystemClock.elapsedRealtime())
                    }
                    observedInUse = inUse
                    becameActive
                }
                if (becameInUse) break
                // ACL/A2DP events normally reach this check immediately. Recheck every
                // fallback interval as well, because some ROMs can omit a broadcast.
                if (!wasConnected && !connected) {
                    val observation = synchronized(pendingControls) {
                        controlSessionId to state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
                    }
                    val device = findAirPodsDevice()
                    val reading = device?.let { queryDeviceConnected(it) }
                    val linkReturned = synchronized(pendingControls) {
                        val target = state.selectedAddress.ifEmpty { airPodsDevice?.address.orEmpty() }
                        if (state.connectLoopGeneration != loopGeneration ||
                            controlSessionId != observation.first || target != observation.second ||
                            (device != null && target.isNotEmpty() && !device.address.equals(target, true))
                        ) false else {
                            // Observe both edges, including when ACL was up before connect blocked.
                            // Unknown readings and repeated CONNECTED events cannot reset pacing.
                            val cameUp = reading == true && !systemLinkUp
                            updateSystemLink(reading)
                            cameUp || (reading == true && openingProbes.matched(android.os.SystemClock.elapsedRealtime()))
                        }
                    }
                    if (linkReturned) {
                        Log.i(TAG, "系统链路恢复，跳过剩余空闲等待")
                        traceConnection("retry_wake acl_return", loopGeneration, observation.first)
                        break
                    }
                }
            }
            if (!wasConnected && attemptMs > 0L) {
                traceConnection("retry_wait_end actualMs=${android.os.SystemClock.elapsedRealtime() - waitStarted}",
                    loopGeneration, iterationSessionId)
            }
        }
    }

    private fun awaitIdleConnectionEvent(checkpoint: ConnectionWakeSignal.Checkpoint): Boolean = try {
        connectionWake.awaitChange(checkpoint, ConnectionWaitPolicy.IDLE_FALLBACK_MS) !=
            ConnectionWakeSignal.Result.STOPPED
    } catch (_: InterruptedException) {
        false
    }

    private fun awaitBluetoothEnabledEvent(checkpoint: ConnectionWakeSignal.Checkpoint): Boolean = try {
        // Adapter is off: wait for ACTION_STATE_CHANGED or explicit request rather than spinning.
        connectionWake.awaitChange(checkpoint, BT_OFF_FALLBACK_MS) !=
            ConnectionWakeSignal.Result.STOPPED
    } catch (_: InterruptedException) {
        false
    }

    /**
     * Cross-check a socket that claims to be connected against the real ACL state.
     * Tolerates [ACL_MISS_LIMIT] false readings so a single blip cannot thrash the link.
     */
    private fun aclLooksGone(): Boolean {
        val observation = synchronized(pendingControls) {
            if (!connected) return false
            Triple(airPodsDevice ?: return false, controlSessionId, state.connectLoopGeneration)
        }
        val systemConnected = isDeviceConnected(observation.first)
        return synchronized(pendingControls) {
            // A delayed platform read cannot contribute a miss to a replacement session.
            if (!connected || controlSessionId != observation.second ||
                state.connectLoopGeneration != observation.third) return@synchronized false
            if (systemConnected) {
                aclMissStreak = 0
                return@synchronized false
            }
            aclMissStreak++
            if (aclMissStreak < ACL_MISS_LIMIT) return@synchronized false
            Log.w(TAG, "ACL down ${aclMissStreak}x while socket claims connected -> forcing reconnect")
            aclMissStreak = 0
            true
        }
    }

    /** A failed platform query cannot become proof that this target's system link went down. */
    private data class DeviceDiscovery(
        val device: BluetoothDevice? = null,
        val readable: Boolean = true,
        val bluetoothOff: Boolean = false,
    )

    private fun findAirPodsDevice(): BluetoothDevice? = observeAirPodsDevice().device

    @SuppressLint("MissingPermission")
    private fun observeAirPodsDevice(): DeviceDiscovery {
        val bm = appContext.getSystemService(BluetoothManager::class.java) ?: return DeviceDiscovery()
        val adapter = bm.adapter ?: return DeviceDiscovery()
        val savedMac = prefs.getString(KEY_DEVICE_MAC, "").orEmpty().uppercase()
        val enabled = runCatching { adapter.isEnabled }.getOrNull()
            ?: return DeviceDiscovery(readable = false)
        if (!enabled) return DeviceDiscovery(bluetoothOff = true)
        val bonded = runCatching { adapter.bondedDevices }.getOrNull()
            ?: return DeviceDiscovery(readable = false)
        val device = synchronized(pendingControls) {
            // The protected bond receiver also runs when the service is stopped. Failed reads
            // and a transient empty paired list must never erase a rejection.
            state.rejectedAddresses.clear()
            state.rejectedAddresses.addAll(prefs.getStringSet(KEY_REJECTED_ADDRESSES, emptySet()).orEmpty())
            val eligible = bonded.filter { it.address.uppercase() !in state.rejectedAddresses }
            // An explicit target never falls through to another paired device.
            if (state.selectedAddress.isNotEmpty()) return@synchronized eligible.firstOrNull {
                it.address.equals(state.selectedAddress, true)
            }
            // Old saved addresses are migration candidates only; INFORMATION is always required.
            eligible.firstOrNull { it.address.equals(savedMac, true) }
                ?: eligible.firstOrNull { isAirPodsName(deviceNameOrNull(it)) && queryDeviceConnected(it) == true }
                ?: eligible.firstOrNull { isAirPodsName(deviceNameOrNull(it)) }
        }
        return DeviceDiscovery(device)
    }

    /** 权限被撤销期间只报一次名字读不到（否则每轮发现最多刷 6 行）。 */
    private val deviceNameDeniedOnce by state::deviceNameDeniedOnce

    /**
     * D-Q1：BLUETOOTH_CONNECT 被撤销时 [BluetoothDevice.getName] 会抛 SecurityException。
     * 发现路径只需要名字做匹配 / 日志，不能因为一次权限抖动就把整轮发现打断 —— 读不到返回 null，
     * 调用方字符串模板的渲染结果与「名字本来就是 null」一致，正常路径的日志与匹配行为一字不变。
     */
    private fun deviceNameOrNull(device: BluetoothDevice): String? = try {
        device.name
    } catch (t: SecurityException) {
        if (deviceNameDeniedOnce.compareAndSet(false, true)) {
            Log.w(TAG, "device.name unavailable (BLUETOOTH_CONNECT revoked?): ${t.message}")
        }
        null
    }

    private fun isDeviceConnected(device: BluetoothDevice): Boolean {
        // Unknown is tolerated for stale-socket detection, never used to authorize a new link.
        return queryDeviceConnected(device) ?: true
    }

    private fun queryDeviceConnected(device: BluetoothDevice): Boolean? {
        return try {
            val clazz = device.javaClass
            val m = if (cachedConnectedClass === clazz) {
                cachedConnectedMethod
            } else {
                runCatching { clazz.getMethod("isConnected") }.getOrNull().also {
                    cachedConnectedMethod = it
                    cachedConnectedClass = clazz
                }
            } ?: return null
            m.invoke(device) as? Boolean
        } catch (_: Throwable) {
            null
        }
    }

    private fun isAirPodsName(name: String?): Boolean {
        val n = name.orEmpty()
        // A discovery hint only: capability and product identity still wait for INFORMATION.
        return n.contains("AirPods", ignoreCase = true) || n.contains("AirPod", ignoreCase = true)
    }

    /** Refresh foreground ownership at each blocking boundary, including a late connect result. */
    private fun probeConnectBudgetMs(): Long? = synchronized(pendingControls) {
        val now = android.os.SystemClock.elapsedRealtime()
        connectionPolicy.observeInUse(isSurfaceInUse(), now)
        if (!multiDeviceDesired) connectionPolicy.noteControlRequested(now)
        connectionPolicy.probeConnectBudgetMs(now, automaticFor(preferenceTarget()))
    }

    @SuppressLint("MissingPermission")
    private fun idleWearBackoffAllowed(): Boolean =
        lastWearWasOut && lastWearAddress.isNotEmpty() &&
            lastWearAddress == airPodsDevice?.address && !isSurfaceInUse() &&
            !mediaActions.isMusicActive() &&
            !connectionPolicy.hasControlRequest(android.os.SystemClock.elapsedRealtime())

    /** An active interaction also keeps its existing sensor channel until the owner stops it. */
    private fun keepWearObservation(): Boolean = (earDetection && systemLinkUp) || headTracking.isActive

    /** Held under pendingControls; this protects I/O only and never grants control admission. */
    private var connectionReservation: DeviceSupportChannel.ConnectionReservationToken? = null

    private fun releaseConnectionReservation(
        token: DeviceSupportChannel.ConnectionReservationToken? = connectionReservation
    ) = synchronized(pendingControls) {
        if (token == null || connectionReservation != token) return@synchronized
        connectionReservation = null
        runCatching { DeviceSupportChannel.releaseConnection(appContext, token) }
            .onFailure { Log.w(TAG, "connection reservation withdrawal failed", it) }
        traceConnection("aacp_reservation_released attempt=${token.attempt}")
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(device: BluetoothDevice, attempt: ConnectionAttempt) {
        refreshRuntimeEnvironment()
        synchronized(pendingControls) {
            if (!isCurrentAttempt(attempt)) return
            state.retiredCaseSession = 0L
        }
        if (localMac.isEmpty()) {
            val resolved = resolveLocalMac()
            synchronized(pendingControls) {
                if (!isCurrentAttempt(attempt)) return
                localMac = resolved
                if (localMac.isNotEmpty()) prefs.edit().putString(KEY_LOCAL_MAC, localMac).apply()
            }
        }
        synchronized(pendingControls) {
            if (!isCurrentAttempt(attempt)) return
            if (airPodsDevice?.address != device.address) clearBatteryFeed()
            mediaCoordinator.selectTarget(attempt.address)
            airPodsDevice = device
            statusMessage = appContext.getString(R.string.connection_checking_named_model,
                deviceNameOrNull(device) ?: device.address)
            val savedName = prefs.getString("$KEY_DEVICE_NAME:${attempt.address}", null)
                ?: if (device.address.equals(prefs.getString(KEY_DEVICE_MAC, ""), true))
                    prefs.getString(KEY_DEVICE_NAME, null).orEmpty() else ""
            state.sessionRename = savedName
            deviceName = savedName.ifEmpty { deviceNameOrNull(device).orEmpty() }
            notifyState()
        }

        // Adapter lookup keeps its original outer-loop failure/absence semantics; only
        // physical socket creation belongs to the L2CAP-create error boundary below.
        val bm = appContext.getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bm.adapter ?: return
        val sock = try {
            transport.createSocket(adapter, device)
        } catch (e: Exception) {
            Log.e(TAG, "createBluetoothSocket failed", e)
            reportAttemptStatus(attempt, connectionError(R.string.connection_channel_failed, e))
            return
        }
        // Pairing can change while Binder is reading it. The attempt check below therefore
        // follows this fresh observation; a failed read leaves native handling available.
        val bonded = !enhancementsPaused &&
            runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val reservation = synchronized(pendingControls) {
            if (!isCurrentAttempt(attempt)) {
                transport.discard(sock)
                return
            }
            if (connectionPolicy.isOpeningProbe() && (!bonded || !openingProbes.owns(attempt.address) ||
                    !openingProbeAllowed(attempt.address) || queryDeviceConnected(device) != true)) {
                connectionPolicy.cancelOpeningProbe(android.os.SystemClock.elapsedRealtime())
                transport.discard(sock)
                return
            }
            if (enhancementsPaused) null else
                runCatching { DeviceSupportChannel.reserveConnection(appContext, attempt.address, bonded) }
                    .onFailure { Log.w(TAG, "connection reservation unavailable; continuing connection", it) }
                    .getOrNull()
                    .also {
                        connectionReservation = it
                        if (it != null) traceConnection("aacp_reserved attempt=${it.attempt}")
                    }
        }

        val connectStartedAt = android.os.SystemClock.elapsedRealtime()
        var admitted = false
        try {
            try {
                // 有界阻塞：`BluetoothSocket.connect()` 在蓝牙服务重启 / 厂商占着通道时可能
                // 长时间不返回（历史实测 116 s），会把唯一的重连循环整条卡死 —— 那时用户点
                // 「重连」也不会被处理。超时后关 socket 让它退出，循环继续。
                transport.connect(sock) {
                    synchronized(pendingControls) {
                        if (!isCurrentAttempt(attempt)) 0L else probeConnectBudgetMs()
                    }
                }.takeIf { it } ?: run {
                    Log.w(
                        TAG,
                        "AACP connect timeout after ${android.os.SystemClock.elapsedRealtime() - connectStartedAt}ms " +
                            "(socket closed, retrying per policy)"
                    )
                    // transport.connect already closed this unadmitted socket on timeout/cancel.
                    reportAttemptStatus(attempt, appContext.getString(R.string.connection_control_timeout))
                    return
                }
            } catch (e: IOException) {
                Log.e(TAG, "socket.connect failed", e)
                // OI-K37：一行摘要，能把"第几次尝试 / 这次花了多久 / 什么错"直接和宿主侧日志对齐
                Log.w(
                    TAG,
                    ConnectFailureReport.describe(
                        failedConnectAttempts,
                        android.os.SystemClock.elapsedRealtime() - connectStartedAt,
                        e
                    )
                )
                // transport.connect already closed this unadmitted socket before rethrowing.
                reportAttemptStatus(attempt, connectionError(R.string.connection_control_failed, e))
                return
            }

            // 会话开始：connected / controlReady / 代次 必须在**同一把 pendingControls 锁**里更新 ——
            // 与 submitControl 的「判定 + 捕获 + 入队」共用一把锁，代次才真正成为一个原子边界。
            synchronized(pendingControls) {
                if (!isCurrentAttempt(attempt)) {
                    transport.discard(sock)
                    Log.i(TAG, "discard connected socket from superseded attempt")
                    return
                }
                if (connectionPolicy.isOpeningProbe() && !openingProbeAllowed(attempt.address)) {
                    connectionPolicy.cancelOpeningProbe(android.os.SystemClock.elapsedRealtime())
                }
                if (probeConnectBudgetMs() == 0L) {
                    transport.discard(sock)
                    Log.i(TAG, "discard connected socket after battery probe deadline")
                    return
                }
                transport.admit(sock)
                openingEarAttempt = reservation
                admitted = true
                connected = true
                controlReady = false
                state.identityResult = null
                state.identityHandshakeComplete = false
                state.earlyReadbacks.clear()
                modelNumber = ""
                modelReplaySessionId = -1L
                transparencyTuning.invalidate()
                state.advanceControlSession()
                traceConnection("socket_connected awaiting_identity")
                ensureRuntimeWatch()
                mediaCoordinator.resetEarSessionWear()
                val id = controlSessionId
                val dropAt = lastDropAtMs
                Log.i(TAG, if (dropAt > 0L) "AACP socket up (recovered in ${android.os.SystemClock.elapsedRealtime() - dropAt}ms)"
                    else "AACP socket up")
                lastDropAtMs = 0L
                statusMessage = appContext.getString(R.string.connection_channel_ready_checking_model)
                notifyState()
                if (!isCurrentControlSession(sock, id)) return
                startIdentityDeadline(sock, id)
                startReader(sock)
                startHandshake(sock)
            }
        } finally {
            if (!admitted) releaseConnectionReservation(reservation)
        }
    }

    private fun isCurrentAttempt(attempt: ConnectionAttempt): Boolean = running.get() &&
        attempt.matches(controlSessionId, state.selectedAddress, state.rejectedAddresses)

    private fun startIdentityDeadline(sock: BluetoothSocket, sessionId: Long) {
        transport.startIdentityDeadline(sock, sessionId) {
            if (!AirPodsModels.isKnown(modelNumber)) failCurrentIdentity(sock, sessionId)
        }
    }

    /** Missing identity is a failed attempt, never evidence that the hardware is unsupported. */
    private fun failCurrentIdentity(sock: BluetoothSocket, sessionId: Long) {
        failCurrentControlSession(sock, sessionId, LinkDropReason.CONNECT_FAILED,
            appContext.getString(R.string.connection_model_unconfirmed), identityResult = AirPodsResult.ERR_NOT_READY)
    }

    private fun connectionError(summaryRes: Int, failure: Throwable): String {
        val summary = appContext.getString(summaryRes)
        val detail = failure.message?.takeIf { it.isNotBlank() } ?: return summary
        return appContext.getString(R.string.connection_error_detail, summary, detail)
    }

    private fun reportAttemptStatus(attempt: ConnectionAttempt, message: String) = synchronized(pendingControls) {
        if (isCurrentAttempt(attempt)) {
            statusMessage = message
            notifyState()
        }
    }

    /** Fast generation check; decisions and mutation also hold pendingControls. */
    private fun isCurrentControlSession(sock: BluetoothSocket, sessionId: Long): Boolean =
        running.get() && connected && socket === sock && controlSessionId == sessionId

    /**
     * Failure ownership is the current socket generation. Retiring it under the same lock makes
     * a racing reader EOF / handshake error a no-op, without another settlement flag.
     */
    private fun failCurrentControlSession(
        sock: BluetoothSocket,
        sessionId: Long,
        reason: LinkDropReason,
        message: String,
        identityResult: Int? = null,
    ) = synchronized(pendingControls) {
        if (!isCurrentControlSession(sock, sessionId)) return@synchronized
        val now = android.os.SystemClock.elapsedRealtime()
        // A satisfied/expired probe owns no ordinary recovery grace or failed attempt.
        // Preserve its policy state so the next close tick settles cooldown/success normally.
        if (connectionPolicy.probeConnectBudgetMs(now) != 0L) {
            lastDropAtMs = now
            connectionPolicy.noteControlDropped(reason, now)
            if (!controlReady) {
                connectionPolicy.noteAttemptFailed(now)
                failedConnectAttempts++
            }
        }
        closeSocket()
        state.identityResult = identityResult
        statusMessage = message
        notifyState()
    }

    // Guarded by pendingControls, like the reader and handshake. A late INFORMATION report
    // must not lose supported saved controls or replay them into a subsequent socket.
    private var modelReplaySessionId by state::modelReplaySessionId

    private fun replayModelSettingsIfReady() = synchronized(pendingControls) {
        if (!connected || !controlReady || modelReplaySessionId != controlSessionId ||
            !AirPodsModels.isKnown(modelNumber)) return@synchronized
        modelReplaySessionId = -1L
        if (multiDeviceDesired) return@synchronized
        settingsController.replaySavedSettings()
        reapplyHoldAndStemConfig()
    }

    /** Transport has checked the generation; recheck under the owner monitor before mutation. */
    private fun onTransportReady(sock: BluetoothSocket, handshakeSessionId: Long) {
        synchronized(pendingControls) {
            if (!isCurrentControlSession(sock, handshakeSessionId)) return
            state.identityHandshakeComplete = true
            traceConnection("handshake_sent")
        }
        tryControlAdmission(sock, handshakeSessionId)
    }

    private fun publishSupportLease() {
        val address = airPodsDevice?.address ?: return
        DeviceSupportChannel.publish(appContext, address, modelNumber, controlSessionId, active = controlReady)
        state.lastSupportPublishMs = android.os.SystemClock.elapsedRealtime()
        mediaCoordinator.onSupportLeaseRenewed()
    }


    private fun tryControlAdmission(sock: BluetoothSocket, handshakeSessionId: Long) {
        synchronized(pendingControls) {
            if (!isCurrentControlSession(sock, handshakeSessionId) || controlReady ||
                !state.identityHandshakeComplete || !AirPodsModels.isKnown(modelNumber)) return
            if (admissionInFlight?.let { it.first === sock && it.second == handshakeSessionId } == true) return
            admissionInFlight = sock to handshakeSessionId
        }
        try {
            transport.completeAdmission(sock, handshakeSessionId) {
                synchronized(pendingControls) {
                    state.earlyReadbacks.lastOrNull { it.size > 4 && (it[4].toInt() and 0xFF) == 0x0E }?.let {
                        runCatching { aacp.cacheAudioSourceResponse(it) }
                    }
                }
            }
        } catch (t: Throwable) {
            synchronized(pendingControls) {
                if (admissionInFlight?.let { it.first === sock && it.second == handshakeSessionId } == true)
                    admissionInFlight = null
                if (isCurrentControlSession(sock, handshakeSessionId)) {
                    failCurrentControlSession(sock, handshakeSessionId, LinkDropReason.CONNECT_FAILED,
                        appContext.getString(R.string.connection_handshake_failed))
                }
            }
            return
        }
        synchronized(pendingControls) {
            if (admissionInFlight?.let { it.first === sock && it.second == handshakeSessionId } == true)
                admissionInFlight = null
            if (!isCurrentControlSession(sock, handshakeSessionId) || controlReady) return
            controlReady = true
            state.controlSessionStartedAtMs = android.os.SystemClock.elapsedRealtime()
            state.lastBatteryRefreshRequestAtMs = state.controlSessionStartedAtMs
            state.batteryRefreshMisses = 0
            traceConnection("control_ready")
            state.identityResult = AirPodsResult.OK
            state.rejectionMessage = ""
            publishSupportLease()
            releaseConnectionReservation()
            val early = state.earlyReadbacks.toList(); state.earlyReadbacks.clear()
            for (packet in early) { if (!isCurrentControlSession(sock, handshakeSessionId)) return; handleIncoming(packet) }
            modelReplaySessionId = controlSessionId; replayModelSettingsIfReady()
            if (mayAttachCurrentAudio()) { airPodsDevice?.let { AudioProfileControl.connectAudio(appContext, it) } }
            mediaCoordinator.syncPeerHoldsAudioToBridge()
            watchdogRestarts = 0; connectionPolicy.noteAttemptSucceeded(android.os.SystemClock.elapsedRealtime())
            failedConnectAttempts = 0; statusMessage = appContext.getString(R.string.connection_control_ready)
            notifyState(); logState("controlReady")
            val sessionId = controlSessionId; val target = airPodsDevice?.address
            val queued = pendingControls.values.toList(); pendingControls.clear()
            for (pending in queued) {
                if (!isCurrentControlSession(sock, handshakeSessionId)) break
                if (!ControlSubmitPolicy.isSameSession(pending.sessionId, pending.target, sessionId, target)) continue
                runCatching { pending.action() }
                    .onSuccess { code ->
                        if (code != AirPodsResult.OK) {
                            Log.w(TAG, "queued control failed after handshake: code=$code")
                        }
                    }
                    .onFailure { Log.w(TAG, "queued control threw", it) }
            }
            val takeover = pendingAudioTakeover; pendingAudioTakeover = null
            if (takeover != null && takeover.isValid(android.os.SystemClock.elapsedRealtime(), airPodsDevice?.address.orEmpty(), controlSessionId) &&
                (takeover.userInitiated || takeover.playbackEpoch?.let(mediaActions::isTakeoverPlaybackCurrent) == true)) takeOverAudio(takeover.userInitiated)
        }
    }

    /** Bind worker callbacks to the owner's current physical identity, never to cached truth. */
    private fun startHandshake(sock: BluetoothSocket) {
        val id = synchronized(pendingControls) {
            if (!running.get() || !connected || socket !== sock) return
            controlSessionId
        }
        transport.startHandshake(sock, id)
    }

    private fun startReader(sock: BluetoothSocket) {
        val id = synchronized(pendingControls) {
            if (!running.get() || !connected || socket !== sock) return
            controlSessionId
        }
        transport.startReader(sock, id)
    }

    private fun handleIncoming(packet: ByteArray) {
        // 2026-11-12 审查：0x1D（INFORMATION）与 0x31（proximity identity）的载荷本身就是
        // 身份材料 —— 前者是 ASCII 的设备名/型号/厂商/序列号/固件串，后者是 IRK/ENC_KEY。
        // release 故意不开 R8，Log.d 在正式包里照常输出，所以这两个 opcode 一律只留标记；
        // 其余 opcode 保持现有整包 hex 诊断，不做全系统日志改造。
        val opcode = packet.getOrNull(4)
        try {
            when (opcode) {
                0x31.toByte() -> Log.d(TAG, "RX proximity identity (redacted)")
                0x1D.toByte() -> Log.d(TAG, "RX device information (redacted) len=${packet.size}")
                0x17.toByte() -> Unit // High-rate IMU stream; avoid per-frame hex formatting and logd spam.
                else -> Log.d(TAG, "RX ${PacketPrivacy.diagnostic(packet)}")
            }
            val prevMode = noiseMode
            // Single path: AACPManager hands a real 0x0D control packet to
            // onControlCommandReceived, which is the only place a LISTENING_MODE report is
            // applied. The old "re-read the latest from the status table" safety net observed
            // every packet twice and let a locally cached value masquerade as headset
            // confirmation — removed on 2026-10-11 so a rejected report can no longer spawn a
            // second observation or a write.
            aacp.receivePacket(packet)
            if (opcode == 0x06.toByte() || opcode == 0x04.toByte()) {
                evaluateCaseSleepDisconnect()
            }
            // Also expire on traffic; the read-only state getters handle silent periods.
            modeState.expirePending(android.os.SystemClock.elapsedRealtime())
            // Mode-mask configuration has one update path: the real control callback above.
            if (noiseMode != prevMode) {
                statusMessage = "模式已同步：${modeName(noiseMode)}"
                notifyState()
            }
        } catch (t: Throwable) {
            // 异常路径同样只留「可定位」信息：opcode + 长度 + 异常类名。
            // 不打整包 hex（会把上面刚脱敏掉的身份材料原样写回来），也不打 t.message
            // —— 回调抛出的消息由调用方构造，可能夹带设备名/序列号。
            val opcodeLabel = opcode?.let { "0x%02X".format(it.toInt() and 0xFF) } ?: "none"
            Log.d(
                TAG,
                if (opcode == 0x31.toByte()) "proximity identity rejected (${t.javaClass.simpleName})"
                else "packet handle: opcode=$opcodeLabel len=${packet.size} " +
                    "rejected (${t.javaClass.simpleName})"
            )
        }
    }

    /** Readbacks remain attached to this socket generation until model and handshake agree. */
    private fun admitIncoming(packet: ByteArray, receivedAt: Long) {
        val opcode = packet.getOrNull(4)?.toInt()?.and(0xff)
        if (opcode == 0x1D || controlReady) {
            handleIncoming(packet)
        } else if (opcode in EARLY_READBACK_OPCODES) {
            if (state.earlyReadbacks.size == 64) state.earlyReadbacks.removeFirst()
            state.earlyReadbacks.addLast(packet.copyOf())
            if (opcode == 0x04 && openingEarAttempt != null) {
                runCatching { postOpeningEars(packet, receivedAt) }
                    .onFailure { Log.w(TAG, "Opening ear report unavailable", it) }
            }
        }
    }

    // Guarded by pendingControls. Only physical socket admission gives us another attempt.
    private var openingEarAttempt: DeviceSupportChannel.ConnectionReservationToken? = null

    @SuppressLint("MissingPermission")
    private fun postOpeningEars(packet: ByteArray, receivedAt: Long) {
        val token = openingEarAttempt ?: return
        val sock = socket ?: return
        val device = airPodsDevice ?: return
        val sessionId = controlSessionId
        fun current() = isCurrentControlSession(sock, sessionId) && !controlReady &&
            connectionReservation == token && airPodsDevice === device &&
            device.address.equals(token.address, true) && token.address !in state.rejectedAddresses &&
            (state.selectedAddress.isEmpty() || state.selectedAddress.equals(token.address, true))

        if (!current() || enhancementsPaused) return
        val reading = OpeningEarReport.fromPacket(packet, token, receivedAt) ?: return
        openingEarAttempt = null
        traceConnection("opening_ears_received", sessionId = sessionId)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                val intent = OpeningEarReport.intent(reading)
                if (me.hyperpods.bridge.SystemHostIdentity.uid(appContext, OpeningEarReport.HOST) < 0 ||
                    device.bondState != BluetoothDevice.BOND_BONDED || enhancementsPaused) return@runCatching
                val allowed = synchronized(pendingControls) {
                    current() && DeviceSupportChannel.allowsOpeningReport(token, receivedAt, modelNumber)
                }
                if (allowed) {
                    appContext.sendBroadcast(intent)
                    traceConnection("opening_ears_sent", sessionId = sessionId)
                }
            }.onFailure { Log.w(TAG, "Opening ear report delivery failed", it) }
        }
    }

    private fun rejectCurrentDevice(message: String, result: Int = AirPodsResult.ERR_UNSUPPORTED) {
        val address = airPodsDevice?.address.orEmpty().uppercase()
        if (address.isNotEmpty()) {
            state.rejectedAddresses.add(address)
            updateRejectedPairing(appContext, address, rejected = true)
        }
        closeSocket()
        clearBatteryFeed()
        if (address.isNotEmpty()) DeviceSupportChannel.invalidate(appContext, address)
        state.rejectionMessage = message
        state.identityResult = result
        statusMessage = message
        notifyState()
    }

    /**
     * CA data packet (opcode 0x4B): status at byte[9].
     * 1/2 = speaking started (firmware may flip to Transparency);
     * 3/6/7/8/9 = speech ended / normal volume — clear detection, never restore by writing.
     */
    private fun handleConversationAwareness(packet: ByteArray) {
        if (packet.size < 10) return
        val status = packet[9].toInt() and 0xFF
        Log.i(
            TAG,
            "CA event status=$status speakingWas=$conversationSpeaking " +
                "preferred=${modeName(preferredNoiseMode)} beforeT=${modeName(modeBeforeLastTransparency)}"
        )
        when (status) {
            0x01, 0x02 -> {
                conversationSpeaking = true
                modeState.onConversationDetection(true)
                notifyState()
            }
            0x03, 0x06, 0x07, 0x08, 0x09 -> {
                // Speech ended / normal volume (LibrePods treats 6/8/9; docs also use 03)
                restorePreferredAfterConversation(status)
            }
            else -> {
                // Intermediate volume steps during CA —leave mode alone
                Log.d(TAG, "CA intermediate status=$status")
            }
        }
    }

    /**
     * Conversation Awareness ended (status 3/6/7/8/9).
     *
     * This is a **detection** event only. The firmware restores its own acoustic mode on its own
     * schedule and re-announces it as a real LISTENING_MODE packet, so we deliberately do not
     * write here, do not touch [NoiseModeStateMachine.confirmedMode], and do not claim the buds
     * already restored. Re-sending the preferred mode from this event was one of the three loops
     * behind the 2026-10-11 mode ping-pong (see docs/mode-loop-evidence).
     */
    private fun restorePreferredAfterConversation(status: Int) {
        val wasSpeaking = conversationSpeaking
        conversationSpeaking = false
        modeState.onConversationDetection(false)
        Log.i(
            TAG,
            "CA end status=" + status + "; detection cleared, awaiting headset readback " +
                "(preferred=" + modeName(preferredNoiseMode) +
                " physical=" + modeName(modeState.confirmedMode) + ")"
        )
        if (wasSpeaking) notifyState()
    }

    /**
     * Apply a LISTENING_MODE report from the headset.
     *
     * Single entry point for a mode report (the real 0x0D control packet). It never writes to the
     * headset: a report only updates what we observe. Only [setNoiseMode] — an explicit user action
     * — sends a write, and the service coalesces those (bounded, latest-wins).
     *
     * A real CA detection may make Transparency temporary. Without that detection, a stem/peer
     * selecting Transparency is an ordinary mode report and is not disguised as speech.
     */
    private fun applyListeningModeFromHeadset(mapped: Int, raw: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = listeningReports.snapshot(controlSessionId)
        val observed = listeningReports.record(controlSessionId, raw, now)
        val beforeDisplay = modeState.displayMode()
        val adoptIntent = NoiseModeSyncPolicy.shouldAdoptHeadsetMode(
            mapped = mapped,
            currentMode = noiseMode,
            preferredMode = preferredNoiseMode,
            // The state machine itself confirms matching pending requests, including
            // those explicitly sent while the buds are out. The wear gate cannot veto them.
            matchedOwnRequest = false,
            earStateKnown = earStateInitialized,
            leftInEar = leftStablyWorn,
            rightInEar = rightStablyWorn,
        )
        val report = modeState.onReport(mapped, now, adoptIntent)
        if (previous.rawValue != raw || previous.sessionId != observed.sessionId) {
            Log.i(TAG, "LISTENING_MODE readback session=${observed.sessionId} seq=${observed.sequence} " +
                "at=$now raw=$raw api=$mapped")
        }
        if (report == NoiseModeStateMachine.Report.STALE) {
            // A mismatching report has no transaction ID: retain the observation without
            // claiming it is an old packet, extending the deadline, or writing again.
            if (beforeDisplay != modeState.displayMode()) notifyState()
            return
        }
        when (report) {
            NoiseModeStateMachine.Report.TEMPORARY_TRANSPARENCY -> {
                // Display-only: the row keeps the user's preference. Never mark Conversation
                // Awareness as speaking just because the buds flipped to Transparency, and never
                // re-send the preferred mode from a report.
                noiseMode = mapped
                statusMessage = "临时通透（" + modeName(modeState.desiredMode) + " 保持不变）"
                notifyState()
                Log.i(
                    TAG,
                    "LISTENING_MODE temp transparency aacp=" + raw +
                        " (preferred=" + modeName(modeState.desiredMode) + " kept, display-only)"
                )
                return
            }
            NoiseModeStateMachine.Report.CONFIRMED -> {
                persistPreferred(mapped)
                if (mapped != NoiseMode.TRANSPARENCY) persistBeforeTransparency(mapped)
                Log.i(TAG, "LISTENING_MODE confirmed aacp=" + raw + " noise=" + mapped)
            }
            NoiseModeStateMachine.Report.ADOPTED -> {
                Log.i(TAG, "LISTENING_MODE from headset aacp=" + raw + " noise=" + mapped)
            }
            NoiseModeStateMachine.Report.STALE -> return
        }
        if (noiseMode == mapped) {
            if (report == NoiseModeStateMachine.Report.ADOPTED) persistPreferred(mapped)
            return
        }
        // Snapshot mode before flipping into Transparency (CA recovery / settle)
        if (mapped == NoiseMode.TRANSPARENCY && noiseMode != NoiseMode.TRANSPARENCY) {
            val snap = if (noiseMode != NoiseMode.OFF) noiseMode else preferredNoiseMode
            if (snap in NoiseMode.OFF..NoiseMode.ADAPTIVE && snap != NoiseMode.TRANSPARENCY) persistBeforeTransparency(snap)
        }
        noiseMode = mapped
        // The temporary CA branch returned above; this is a real selection or readback.
        persistPreferred(mapped)
        if (mapped != NoiseMode.TRANSPARENCY) {
            persistBeforeTransparency(mapped)
        }
        statusMessage = "模式已同步：" + modeName(mapped)
        notifyState()
    }

    private fun mapListeningMode(aacp: Int): Int? = when (aacp) {
        1 -> NoiseMode.OFF
        2 -> NoiseMode.NOISE_CANCELLATION
        3 -> NoiseMode.TRANSPARENCY
        4 -> NoiseMode.ADAPTIVE
        else -> null
    }

    private fun modeName(noise: Int): String = when (noise) {
        NoiseMode.OFF -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_off")
        NoiseMode.NOISE_CANCELLATION -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_anc")
        NoiseMode.TRANSPARENCY -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_transparency")
        NoiseMode.ADAPTIVE -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_adaptive")
        else -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_mode_unknown")
    }

    private fun describeLongPressMask(mask: Int): String {
        val parts = mutableListOf<String>()
        if (mask and 0x01 != 0) parts += me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_off")
        if (mask and 0x02 != 0) parts += me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_anc")
        if (mask and 0x04 != 0) parts += me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_transparency")
        if (mask and 0x08 != 0) parts += me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mode_adaptive")
        return parts.joinToString(" / ").ifEmpty {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_mask_none")
        }
    }

    private fun keepProbeObservation(): Boolean =
        keepWearObservation() && (!connectionPolicy.isOpeningProbe() || headTracking.isActive)

    /** Only this production probe-close path may preserve a captured case reminder's origin. */
    private fun retireFinishedBatteryProbe(now: Long): Boolean = synchronized(pendingControls) {
        val keepObservation = keepProbeObservation()
        val finished = connectionPolicy.shouldCloseProbeSession(now, preservePending = keepObservation)
        // A peek must neither consume retirement nor close the still-needed observer. Once
        // wear/head observation ends, the next loop consumes this same token exactly once.
        if (!finished || keepObservation || !connected) return@synchronized false
        val received = connectionPolicy.probeRecentlyFinished(now)
        val retiredSession = if (received && confirmedControlReady &&
            caseBatteryObservation?.let { it.sessionId == controlSessionId &&
                it.deviceAddress.equals(connectedDeviceAddress, true) } == true) controlSessionId else 0L
        Log.i(TAG, "battery probe finished — releasing control channel")
        statusMessage = if (received) appContext.getString(R.string.connection_battery_synced)
            else appContext.getString(R.string.connection_battery_unread)
        // 通道让出 ≠ 设备断开：刚读到的读数与读数时刻留给桌面，由 10 分钟 TTL 与真实断连收尾。
        closeSocket(preserveBatteryReading = true)
        // This is retirement evidence only. All live values and the control lease stay cleared.
        state.retiredCaseSession = retiredSession
        notifyState()
        true
    }

    /**
     * 连接期间按 [BatteryRefreshPolicy] 续读一次电量。调用方持有 pendingControls。
     * 只复用当前会话（0x0F），不开新通道、不动探针预算、不常驻轮询。
     */
    private fun refreshBatteryIfStale(now: Long): Boolean {
        if (!connected || !controlReady || socket?.isConnected != true) return false
        if (!BatteryRefreshPolicy.shouldRefresh(
                lastBatteryReadingAtMs, state.lastBatteryRefreshRequestAtMs, now,
                state.batteryRefreshMisses)) return false
        val age = if (lastBatteryReadingAtMs > 0L) now - lastBatteryReadingAtMs else -1L
        val sent = runCatching { aacp.sendNotificationRequest() }.getOrDefault(false)
        state.lastBatteryRefreshRequestAtMs = now
        // 没写出去的那次不算「没回包」，否则写失败也会吃掉退避预算。
        if (sent) state.batteryRefreshMisses++
        Log.i(TAG, "battery refresh requested age=${age}ms sent=$sent")
        return sent
    }

    /** Both callers hold pendingControls. This revokes writes, not the system Bluetooth link.
     * Close also withdraws module presentation, including a completed read-only probe.
     * Each invalidation advances the same physical-session generation once.
     */
    private fun invalidateControlAdmission() {
        releaseConnectionReservation()
        transparencyTuning.invalidate()
        state.retiredCaseSession = 0L
        headTracking.invalidate()
        mediaCoordinator.resetPeerAudio()
        controlReady = false
        pendingControls.clear()
        state.advanceControlSession()
        // Withdraw the old receiver immediately, including while the next worker is idle.
        runtimeWatch?.close()
        runtimeWatch = null
        runtimeWatchSession = -1L
    }

    private fun closeSocket(preserveBatteryReading: Boolean) = synchronized(pendingControls) {
        if (AirPodsModels.isKnown(modelNumber)) {
            // Publication failure must not prevent local revocation and physical release.
            runCatching {
                airPodsDevice?.address?.let {
                    DeviceSupportChannel.publish(appContext, it, modelNumber, controlSessionId, active = false)
                }
            }.onFailure { Log.w(TAG, "support withdrawal failed while closing control session", it) }
        }
        mediaCoordinator.resetEarSessionWear()
        // 探针让出通道时保留读数、读数时刻与目标地址：桌面由读数租约与 TTL 继续显示。
        // 真实断连 / 换目标 / 用户停止仍走 clearBatteryFeed()。
        if (preserveBatteryReading) {
            state.lastBatteryRefreshRequestAtMs = 0L
            state.batteryRefreshMisses = 0
        } else {
            clearBatteryFeed()
        }
        connected = false
        clearCaseSleepHidden()
        aclMissStreak = 0
        invalidateControlAdmission()
        runCatching { findMyCaseSound.stop() }
        lastOpeningRefresh = null
        pendingAudioTakeover = null
        takeoverGeneration++
        holdOwnershipUntilMs = 0L
        mediaActions.cancelTakeoverReplay()
        transport.interruptHandshake()
        modeState.disconnect()
        reportedBooleanFeatures.clear()
        noiseMode = -1
        conversationSpeaking = false
        state.identityHandshakeComplete = false
        state.identityResult = null
        state.earlyReadbacks.clear()
        state.sessionRename = ""
        modelNumber = ""
        firmwareVersion = ""
        serialNumber = ""
        batteryLeft = -1
        batteryRight = -1
        batteryLeftCharging = false
        batteryRightCharging = false
        appBatteryReport = me.hyperpods.bridge.backend.AppBatterySnapshot()
        caseBatteryObservation = null
        // 保留路径不清读数时刻：那是桌面唯一的新鲜度依据（10 分钟 TTL）。
        if (!preserveBatteryReading) lastBatteryReadingAtMs = 0L

        transport.close()
        // AACP down ←case link unknown / unavailable
        isCaseConnected = false
        batteryCase = -1
        batteryCaseCharging = false
        // Module presentation ends with its admission; system pairing/audio is untouched.
        connectionWake.signal(state.connectLoopGeneration)
    }

    private fun closeSocket() = closeSocket(preserveBatteryReading = false)

    private fun notifyState() {
        // Wear/audio changes revoke tracking before service callbacks can act on a queued sample.
        headTrackingState()
        try {
            onStateChanged?.invoke()
        } catch (_: Throwable) {
        }
    }

    companion object {
        @Suppress("DEPRECATION")
        internal fun pairingChangeAddress(intent: android.content.Intent?): String? {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return null
            val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
            val current = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
            if (!PairingChange.isRelevant(previous, current)) return null
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return null
            val address = device.address.uppercase()
            return address.takeIf(android.bluetooth.BluetoothAdapter::checkBluetoothAddress)
        }

        // Permission rejection is captured as an unreadable state by runCatching below.
        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        internal fun pairingStateStillCurrent(intent: android.content.Intent?): Boolean {
            val current = intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) ?: return false
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return false
            // Broadcast delivery can lag behind a worker's newly paired/verified session.
            // A readable newer bond state outranks the old event; an unreadable platform
            // state still permits a protected unpair to revoke support, but cannot prove
            // that a new pairing attempt supersedes a current identity rejection.
            val observedBondState = runCatching { device.bondState }.getOrNull()
            return observedBondState == current ||
                (observedBondState == null && current == BluetoothDevice.BOND_NONE)
        }

        internal fun clearRejectedPairing(context: Context, address: String) =
            updateRejectedPairing(context, address, rejected = false)

        private val rejectionStoreLock = Any()
        private val rejectionGenerations = mutableMapOf<String, Long>()

        internal fun rejectedPairingGeneration(address: String): Long =
            synchronized(rejectionStoreLock) { rejectionGenerations[address] ?: 0L }

        /** A slow platform read must not clear an identity rejection written after it began. */
        internal fun clearRejectedPairing(context: Context, address: String, observedGeneration: Long): Boolean =
            synchronized(rejectionStoreLock) {
                if ((rejectionGenerations[address] ?: 0L) != observedGeneration) return@synchronized false
                updateRejectedPairing(context, address, rejected = false)
                true
            }

        /** The manifest receiver and live session mutate one address in the latest history. */
        private fun updateRejectedPairing(context: Context, address: String, rejected: Boolean) {
            synchronized(rejectionStoreLock) {
                val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val addresses = preferences.getStringSet(KEY_REJECTED_ADDRESSES, emptySet()).orEmpty().toMutableSet()
                val changed = if (rejected) addresses.add(address) else addresses.remove(address)
                // A repeated live rejection is new evidence even if the persisted set is unchanged.
                if (rejected || changed) rejectionGenerations[address] = (rejectionGenerations[address] ?: 0L) + 1L
                if (changed) preferences.edit().putStringSet(KEY_REJECTED_ADDRESSES, addresses).apply()
            }
        }
        private const val TAG = "HyperPods/Protocol"
        /** 一行状态快照的 log tag：`adb logcat -s HyperPods/State`。 */
        private const val STATE_TAG = "HyperPods/State"
        /** The wire values every BoolFeature uses: on / off. */
        const val AACP_ON: Int = 0x01
        const val AACP_OFF: Int = 0x02

        /** Never sent by [probeCommand]: these move audio ownership or the stem's meaning. */
        private val PROBE_FORBIDDEN = setOf(
            AACPManager.Companion.ControlCommandIdentifiers.OWNS_CONNECTION,
            AACPManager.Companion.ControlCommandIdentifiers.STEM_CONFIG,
            AACPManager.Companion.ControlCommandIdentifiers.LISTENING_MODE_CONFIGS
        )
        private const val PREFS_NAME = "hyperpods_session"
        private const val KEY_DEVICE_NAME = "device_name"
        internal const val KEY_DEVICE_MAC = "device_mac"
        private const val KEY_VERIFIED_MODEL = "verified_device_model"
        // The legacy set mixed actual unsupported identities with transient timeouts. It has no
        // reason/model metadata, so re-identify those targets and retain the old key for rollback.
        // Only a fresh explicit unsupported/changed identity enters this set; caches never admit.
        private const val KEY_REJECTED_ADDRESSES = "unsupported_device_addresses_v2"
        private val EARLY_READBACK_OPCODES = setOf(0x04, 0x06, 0x09, 0x0E, 0x2E, 0x31, 0x4B, 0x63)
        internal const val KEY_MIC_MODE = "mic_mode"
        internal const val KEY_IN_CASE_TONE = "in_case_tone"
        internal const val KEY_IN_CASE_TONE_VOLUME = "in_case_tone_volume"
        internal const val KEY_TONE_VOLUME = "tone_volume"
        internal const val KEY_HEARING_AID = "hearing_aid"

        /** 提示声音量(AACP 0x1F)默认值,取自 LibrePods。 */
        internal const val DEFAULT_TONE_VOLUME = ToneVolumeChannels.DEFAULT_TONE

        /** 盒提示音量(AACP 0x40)默认值:沿用旧硬编码 0x50(80)。 */
        internal const val DEFAULT_CASE_VOLUME = ToneVolumeChannels.DEFAULT_CASE
        private const val KEY_PREFERRED_MODE = "preferred_noise_mode"
        private const val KEY_BEFORE_TRANSPARENCY = "mode_before_transparency"
        private const val KEY_USER_CHOSE_TRANSPARENCY = "user_chose_transparency"
        internal const val KEY_LONG_PRESS_MODES = "long_press_noise_modes"
        internal const val KEY_PRESS_HOLD_LEFT = "press_hold_left"
        internal const val KEY_PRESS_HOLD_RIGHT = "press_hold_right"
        internal const val KEY_STEM_SINGLE = "stem_single"
        internal const val KEY_STEM_DOUBLE = "stem_double"
        internal const val KEY_STEM_TRIPLE = "stem_triple"

        /** Stem action codes (AIDL / UI). */
        const val STEM_PLAY_PAUSE = 0
        const val STEM_NEXT = 1
        const val STEM_PREV = 2
        const val STEM_ASSISTANT = 3
        const val STEM_CYCLE = 4

        /** ACL readings that must disagree before a socket claiming "connected" is torn down. */
        private const val ACL_MISS_LIMIT = 3

        fun pressTypeLabel(pressType: Int): String = when (pressType) {
            0 -> "单击"
            1 -> "双击"
            2 -> "三击"
            else -> "按压"
        }

        fun pressTypeLabel(ctx: android.content.Context?, pressType: Int): String = when (pressType) {
            0 -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_press_single")
            1 -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_press_double")
            2 -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_press_triple")
            else -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_press_generic")
        }

        fun stemActionLabel(action: Int): String = when (action) {
            STEM_PLAY_PAUSE -> "播放/暂停"
            STEM_NEXT -> "下一曲"
            STEM_PREV -> "上一曲"
            STEM_ASSISTANT -> "手机助理"
            STEM_CYCLE -> "聆听模式"
            else -> "播放/暂停"
        }

        fun stemActionLabel(ctx: android.content.Context?, action: Int): String = when (action) {
            STEM_PLAY_PAUSE -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_stem_play_pause")
            STEM_NEXT -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_stem_next")
            STEM_PREV -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_stem_prev")
            STEM_ASSISTANT -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_stem_assistant")
            STEM_CYCLE -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "mode_listening")
            else -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(ctx, "inject_stem_play_pause")
        }

        internal const val KEY_MULTI_DEVICE = "multi_device"
        internal const val KEY_AUTO_CONNECT = "automatic_connection"
        /** OI-C12：上一次会话是否观察到"音频在对端"（跨会话记住，握手时才不会第一下就抢）。 */
        internal const val KEY_PEER_HOLDS_AUDIO = "peer_holds_audio"
        internal const val KEY_PEER_HOLDS_AT = "peer_holds_audio_at_ms"
        internal const val KEY_VENDOR_SPOOF = "vendor_id_spoof"
        private const val KEY_LOCAL_MAC = "self_mac_address"
        internal const val KEY_ADAPTIVE_ANC = "adaptive_anc_strength"
        internal const val KEY_CUSTOM_EQ_ON = "custom_eq_enabled"
        internal const val KEY_CUSTOM_EQ_LOW = "custom_eq_low"
        internal const val KEY_CUSTOM_EQ_MID = "custom_eq_mid"
        internal const val KEY_CUSTOM_EQ_HIGH = "custom_eq_high"

        /** LibrePods AACP L2CAP PSM */
        const val AACP_PSM = 4097

        /** Idle wait while connected: keeps the loop cheap but still responsive. */
        internal const val CONNECT_IDLE_MS = 8000L
        /** Delay before retrying while disconnected (fast/refused attempts). */
        internal const val CONNECT_RETRY_MS = 2500L
        /** Safety-net timeout while Bluetooth adapter is off; ACTION_STATE_CHANGED wakes immediately. */
        internal const val BT_OFF_FALLBACK_MS = 3_600_000L
        @Volatile private var cachedConnectedClass: Class<*>? = null
        @Volatile private var cachedConnectedMethod: java.lang.reflect.Method? = null
        /** LibrePods AirPodsService UUID for AACP socket */
        const val AACP_UUID = "74ec2172-0bad-4d01-8f77-997b2be0722a"
    }
}

/** Manifest receiver handles re-pairing while the control service/process is stopped. */
class AirPodsPairingReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent?) {
        val address = ProtocolSession.pairingChangeAddress(intent) ?: return
        if (!PairingChange.resetsRejection(
                intent?.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1) ?: -1,
                intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) ?: -1)) return
        val observedRejection = ProtocolSession.rejectedPairingGeneration(address)
        val observedSupport = DeviceSupportChannel.observeSession(address) ?: return
        if (!ProtocolSession.pairingStateStillCurrent(intent)) return
        if (intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) == BluetoothDevice.BOND_NONE) {
            if (!DeviceSupportChannel.invalidate(context, observedSupport)) return
        }
        ProtocolSession.clearRejectedPairing(context, address, observedRejection)
    }
}

/**
 * 「断连禁发」的判定策略（纯 Kotlin，不引用 android.*，可脱 Android 单测）。
 *
 * 背景（2026-10-11 父代理口径）：[ProtocolSession.submitControl] 原来在**未连接**时会把设置动作
 * 排进队列、顺手 `requestImmediateAttempt()` 拉起链路，然后返回 OK —— 于是「蓝牙已经断了」这条
 * 状态被一次普通设置悄悄绕过：开关看起来生效，实际是把上一会话的动作塞进了队列并重连。
 * 这里把「该不该发 / 该不该出队」抽成纯函数，单独可测：
 *   · 未连接      → [SubmitDecision.REJECT_NOT_CONNECTED]（立即失败，不排队、不重连）；
 *   · 已连未握手  → [SubmitDecision.QUEUE]（握手完成后再按会话校验出队）；
 *   · 其余        → [SubmitDecision.RUN_NOW]。
 * 只有**显式 requestConnect / 接管连接**才允许自行发起连接，设置动作一律不再触发。
 */
internal object ControlSubmitPolicy {

    /** 一次设置写入该走哪条路。 */
    enum class SubmitDecision {
        /** 会话已就绪：直接执行。 */
        RUN_NOW,

        /** 已连接但握手未完成：排队，等握手完成后按会话/目标校验出队。 */
        QUEUE,

        /** 未连接：立即以 ERR_NOT_CONNECTED 失败，不排队、不重连。 */
        REJECT_NOT_CONNECTED,
        /** A synchronous switch rejects handshakes instead of accepting an invisible future write. */
        REJECT_NOT_READY
    }

    fun decideSubmit(connected: Boolean, controlReady: Boolean, queueWhileHandshaking: Boolean = true): SubmitDecision = when {
        !connected -> SubmitDecision.REJECT_NOT_CONNECTED
        controlReady -> SubmitDecision.RUN_NOW
        !queueWhileHandshaking -> SubmitDecision.REJECT_NOT_READY
        else -> SubmitDecision.QUEUE
    }

    /**
     * 出队校验：排队动作只有在「同一会话代次 + 同一目标设备」时才允许执行。
     *
     * 会话代次（[ProtocolSession] 的 controlSessionId）在每次新 socket 会话建立时自增；
     * 于是「断开又重连」之后，上一会话残留的动作会被丢弃 —— 不会串到当前会话，
     * 也不会误改到另一台设备。地址缺失（null/空）也一律判为不同会话。
     */
    fun isSameSession(
        queuedSessionId: Long,
        queuedTarget: String?,
        currentSessionId: Long,
        currentTarget: String?
    ): Boolean {
        if (queuedSessionId != currentSessionId) return false
        val queued = queuedTarget?.trim().orEmpty()
        val current = currentTarget?.trim().orEmpty()
        // 地址缺失（null / 空 / 空白）一律判为「不同会话」：设备地址不是可选项。
        if (queued.isEmpty() || current.isEmpty()) return false
        return queued.equals(current, ignoreCase = true)
    }
}

