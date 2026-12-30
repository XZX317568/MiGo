/* Media coordination extracted from LibrePods-derived ProtocolSession (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 */
package me.hyperpods.bridge.protocol

import android.content.SharedPreferences
import android.util.Log
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.data.AirPodsNotifications
import me.hyperpods.bridge.protocol.routing.TakeoverDecision
import me.hyperpods.bridge.protocol.routing.decideTakeover
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_DEVICE_MAC
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_MULTI_DEVICE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_PEER_HOLDS_AUDIO
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_PEER_HOLDS_AT
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_VENDOR_SPOOF

/** Owner lifecycle/identity only. No callback exposes an all-purpose session object. */
internal interface SessionMediaHost {
    val socketIdentity: Any?
    val deviceAddress: String?
    val multipointAvailable: Boolean
    val preciseRoutingAvailable: Boolean
    val earPlaybackAvailable: Boolean get() = false
    fun enhancementAccessAvailable(): Boolean = true
    fun enhancementAccessResult(): Int = if (enhancementAccessAvailable()) AirPodsResult.OK
        else AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED
    fun notifyState()
    fun logState(reason: String)
    fun requestImmediateAttempt()
    fun startIfStopped()
}

/** Media coordination over the owner's ONE state and original monitor. No connection truth,
 * target, physical generation or command queue is copied. Construction has no platform effects;
 * callback binding and tasks have explicit entry points. Existing policies/MediaActions stay put.
 */
internal class SessionMediaCoordinator(
    private val state: SessionState,
    private val preferences: () -> SharedPreferences,
    private val aacp: SessionMediaWire,
    private val mediaActions: SessionMediaPlayback,
    private val routes: SessionMediaRoutes,
    private val host: SessionMediaHost,
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val launch: (String, () -> Unit) -> Thread = { name, action ->
        kotlin.concurrent.thread(name = name, isDaemon = true, block = action)
    },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : SessionMediaCallbacks {
    override fun earPlaybackTarget(): String? = synchronized(pendingControls) {
        host.deviceAddress?.takeIf { running.get() && admitted() && earDetection &&
            host.earPlaybackAvailable && !isCallAudioActive() }.also {
            if (it == null) Log.d(TAG, "ear=blocked reason=no_eligible_target")
        }
    }
    private var pendingAudioTakeover by state::pendingAudioTakeover
    private var takeoverGeneration by state::takeoverGeneration
    private var otherDeviceTookOver by state::otherDeviceTookOver
    private var peerHoldsAudio by state::peerHoldsAudio
    private var peerHoldsAudioAtMs by state::peerHoldsAudioAtMs
    private var leftInEar by state::leftInEar
    private var rightInEar by state::rightInEar
    private var leftStablyWorn by state::leftStablyWorn
    private var rightStablyWorn by state::rightStablyWorn
    private var earStateInitialized by state::earStateInitialized
    private var leftBud by state::leftBud
    private var rightBud by state::rightBud
    private var earDwellDeadlineMs by state::earDwellDeadlineMs
    private var earPauseHeldByUser by state::earPauseHeldByUser
    private var lastWearAddress by state::lastWearAddress
    private var lastWearWasOut by state::lastWearWasOut
    private var lastYieldAtMs by state::lastYieldAtMs
    private var lastTakeOverAtMs by state::lastTakeOverAtMs
    private var holdOwnershipUntilMs by state::holdOwnershipUntilMs
    private var multiDeviceEnabled: Boolean
        get() = state.multiDeviceEnabled
        set(value) {
            state.multiDeviceEnabled = value
            // Off/on may happen entirely between two device reports.
            if (!value) {
                streamingRevision.incrementAndGet()
                registeredPeers.clear()
            }
        }
    private var multiDeviceDesired by state::multiDeviceDesired
    private var automaticAudioReturn by state::automaticAudioReturn
    private var statusMessage by state::statusMessage
    private var earDetection: Boolean
        get() = state.settings.earDetection
        set(value) { state.settings.earDetection = value }
    private val pendingControls get() = state.pendingControls
    private val running get() = state.running
    private val connected get() = state.connected
    private val controlReady get() = state.controlReady
    private val controlSessionId get() = state.controlSessionId
    private val localMac get() = state.localMac
    private val modelNumber get() = state.modelNumber
    private val connectionPolicy get() = state.connectionPolicy
    private val modeState get() = state.modeState
    private val batteryLeftCharging get() = state.batteryLeftCharging
    private val batteryRightCharging get() = state.batteryRightCharging
    private val earPauseGeneration get() = state.earPauseGeneration
    private val earDwellGeneration get() = state.earDwellGeneration
    private val appBatterySnapshot get() = state.appBatteryReport.forSession(controlSessionId)
    private val socket get() = host.socketIdentity
    private val prefs get() = preferences()
    private val earDetectionParser = AirPodsNotifications.EarDetection()
    private var lastSingleBudTransitionAtMs: Long? = null
    private var firstSlotIsRight: Boolean? = null
    private var pendingWearSwap: WearSlots? = null
    private var firstWearWithoutOrder: WearSlots? = null
    private val peerAudio get() = state.peerAudio
    private var lastYieldSessionId = -1L
    private var nextGuardRefreshMs = Long.MAX_VALUE
    // A second link is not playback evidence. Scope it to the physical session, never prefs.
    private var peerLinkSession = -1L
    private val peerLinked get() = multiDeviceDesired && peerLinkSession == controlSessionId
    private data class ActiveRouteReturn(val request: AudioReturnRouteRequest, val current: () -> Boolean)
    private var activeRouteReturn: ActiveRouteReturn? = null
    private var passiveRoutePending: (() -> Boolean)? = null

    private fun cancelRouteReturn() {
        val active = activeRouteReturn ?: return
        activeRouteReturn = null
        routes.cancelAudioReturn(active.request)
    }

    private fun cancelInvalidRouteReturn() {
        if (activeRouteReturn?.current?.invoke() == false) cancelRouteReturn()
    }

    private fun revokePeerResume() {
        peerAudio.interruption?.let(routes::cancelPeerResume)
        peerAudio.interruption = null
    }

    fun resetPeerAudio() {
        passiveRoutePending = null
        cancelRouteReturn()
        mediaActions.cancelPauseObservation()
        mediaActions.resetPlayerObservation()
        revokePeerResume()
        peerAudio.reset()
    }

    fun refreshPeerCallState() = synchronized(pendingControls) {
        if (!admitted()) return@synchronized
        val call = mediaActions.communicationActiveOrNull()
        if (peerAudio.localCall != (call == true) || peerAudio.localAudioUnavailable != (call == null)) {
            if (call == null && !peerAudio.localAudioUnavailable) peerAudio.invalidateLocalAudio()
            peerAudio.localCall = call == true
            peerAudio.localAudioUnavailable = call == null
            if (call != false) {
                passiveRoutePending = null
                revokeAutomaticEarPlayback()
                mediaActions.cancelTakeoverReplay()
                revokePeerResume()
                if (peerAudio.phase == "requesting") peerAudio.cancel()
                holdOwnershipUntilMs = 0L
            }
            notifyState()
        }
    }

    /** Scoped entry: OK means admitted, never completed. Legacy callers use the same engine. */
    fun returnAudio(address: String, sessionId: Long, generation: Long): Int = synchronized(pendingControls) {
        val accessResult = host.enhancementAccessResult()
        if (accessResult != AirPodsResult.OK) return@synchronized accessResult
        if (!running.get() || !admitted()) return@synchronized AirPodsResult.ERR_NOT_CONNECTED
        if (!macEquals(address, host.deviceAddress.orEmpty()) || sessionId != controlSessionId ||
            generation != peerAudio.generation) return@synchronized AirPodsResult.ERR_INVALID_ARG
        refreshPeerCallState()
        if (generation != peerAudio.generation) return@synchronized AirPodsResult.ERR_NOT_READY
        if (!host.multipointAvailable || localMac.isEmpty() || isCallAudioActive())
            return@synchronized AirPodsResult.ERR_NOT_READY
        beginAudioReturn(address, userInitiated = true, requireRemote = true, claimImmediately = false)
    }

    /** The only completion path, shared by App, native surfaces and automatic reclaim. */
    private fun beginAudioReturn(address: String, userInitiated: Boolean, requireRemote: Boolean,
        claimImmediately: Boolean): Int {
        if (peerAudio.phase == "requesting" || peerAudio.phase == "confirmed") return AirPodsResult.ERR_BUSY
        val startedAt = now()
        if (startedAt - lastTakeOverAtMs < TAKEOVER_COOLDOWN_MS) return AirPodsResult.ERR_BUSY
        val id = peerAudio.begin(startedAt, requireRemote, userInitiated) ?: return AirPodsResult.ERR_NOT_READY
        val sessionId = controlSessionId
        val generation = peerAudio.generation
        val capturedSocket = socket
        pendingAudioTakeover = null
        val intentGeneration = ++takeoverGeneration
        // Automatic return follows a new local playback intent. That PLAY may already have
        // revoked the host's old exact-player pause while this App still holds its receipt.
        // Consume that receipt so a later PAUSE cancels this return through the live epoch.
        if (!userInitiated) revokePeerResume()
        // Manual return can still restore our exact interruption. Its late PAUSED
        // acknowledgement must not look like a new user cancellation.
        val playbackIntent = if (userInitiated) {
            mediaActions.cancelTakeoverReplay()
            if (peerAudio.interruption == null) mediaActions.beginTakeoverPlayback() else null
        } else mediaActions.beginAutomaticTakeoverPlayback()
        val connectOnlyInitially = claimImmediately && decideTakeover(aacp.owns,
            aacp.audioSource?.let { it.type == AACPManager.Companion.AudioSourceType.NONE ||
                macEquals(it.mac, localMac) } ?: true, otherDeviceTookOver) == TakeoverDecision.CONNECT_AUDIO_ONLY
        var attempts = 0
        var queriedEvidence = 0L
        var lastRouteResult: Boolean? = null
        var routeQueryInFlight = false

        fun sameRequest() = peerAudio.requestId == id && peerAudio.phase == "requesting"
        fun current() = sameRequest() && running.get() && admitted() && host.enhancementAccessAvailable() &&
            host.multipointAvailable && socket === capturedSocket &&
            macEquals(address, host.deviceAddress.orEmpty()) && controlSessionId == sessionId &&
            peerAudio.generation == generation && takeoverGeneration == intentGeneration &&
            (userInitiated || (multiDeviceEnabled && automaticAudioReturn)) &&
            (playbackIntent == null || mediaActions.isTakeoverPlaybackCurrent(playbackIntent))
        fun endUnconfirmed(message: String, cancelled: Boolean = false) {
            if (!sameRequest()) return
            if (cancelled) peerAudio.cancel() else peerAudio.fail()
            holdOwnershipUntilMs = 0L
            mediaActions.cancelTakeoverReplay()
            revokePeerResume()
            statusMessage = message
            // A fresh report may have arrived before the target route became active. One
            // final passive read can retire stale failure state; it cannot revive this request
            // or its exact-player resume. Publish the result only after that read is scheduled.
            if (!cancelled) reconcileObservedLocalAudio(recoverEndedRequest = true)
            notifyState()
        }
        val routeRequest = AudioReturnRouteRequest.create(address, sessionId, generation, startedAt, peerAudio.deadline)
        cancelRouteReturn()
        activeRouteReturn = ActiveRouteReturn(routeRequest) {
            current() && !isCallAudioActive() && now() < routeRequest.deadline
        }
        routes.beginAudioReturn(routeRequest)
        fun claim(): Boolean = try {
            // A new headset report can precede the Android route by several seconds.
            // Retry the route, not the ownership fight. A contrary report clears localEvidence.
            val waitingForRoute = peerAudio.localEvidence > peerAudio.requestSequence
            val connectOnly = waitingForRoute || (connectOnlyInitially && attempts == 0)
            attempts++
            if (!connectOnly && !aacp.sendControlCommand(
                    AACPManager.Companion.ControlCommandIdentifiers.OWNS_CONNECTION.value, 1)) false
            else {
                // Report actual playback only. Claiming a route does not authorize starting a player.
                if (!waitingForRoute) aacp.sendMediaInformataion(localMac, streamingState = mediaActions.isMusicActive())
                if (!connectOnly) {
                    aacp.sendSmartRoutingShowUI(localMac)
                    aacp.sendHijackRequest(localMac)
                }
                routes.connectAudioReturn(routeRequest,
                    select = host.preciseRoutingAvailable,
                    enabled = earDetection,
                    worn = connected && (leftStablyWorn || rightStablyWorn),
                    inCase = connected && earStateInitialized &&
                        appBatterySnapshot.left.charging && appBatterySnapshot.right.charging,
                    bothOut = confirmedNoWear())
                if (attempts == 1) {
                    lastTakeOverAtMs = startedAt
                    if (userInitiated) holdOwnershipUntilMs = startedAt + HOLD_OWNERSHIP_MS
                }
                true
            }
        } catch (t: Exception) {
            Log.w(TAG, "peer return claim", t)
            false
        }

        statusMessage = "正在切回手机…"
        Log.i(TAG, "peer return admitted id=$id session=$sessionId generation=$generation manual=$userInitiated")
        notifyState()
        // Preserve the legacy synchronous write-error result; scoped callers remain asynchronous.
        if (claimImmediately && !claim()) {
            endUnconfirmed("切回手机失败：控制写入失败")
            return AirPodsResult.ERR_PROTOCOL
        }
        launchTask(if (claimImmediately) "HyperPods-takeover" else "HyperPods-peer-return") {
            try {
                while (true) {
                    val proceed = synchronized(pendingControls) {
                        val localMode = mediaActions.communicationActiveOrNull()
                        val call = localMode == true ||
                            aacp.audioSource?.type == AACPManager.Companion.AudioSourceType.CALL
                        if (!current()) {
                            endUnconfirmed("切回已取消，请重新操作", cancelled = true)
                            false
                        } else if (call || localMode == null || now() >= peerAudio.deadline) {
                            val reason = if (call) "call" else if (localMode == null) "audio-unavailable" else "timeout"
                            Log.i(TAG, "peer return ended id=$id reason=$reason " +
                                "evidence=${peerAudio.localEvidence} after=${peerAudio.requestSequence} route=$lastRouteResult")
                            endUnconfirmed(if (call) "通话中，已取消切回"
                                else if (localMode == null) "无法确认手机音频状态，已取消切回"
                                else "切回尚未确认，请重试", cancelled = call || localMode == null)
                            false
                        } else if (attempts < 4 && now() >= startedAt + attempts * 1_500L) {
                            if (!claim()) {
                                endUnconfirmed("切回手机失败：控制写入失败")
                                false
                            } else true
                        } else true
                    }
                    if (!proceed) break
                    val evidence = synchronized(pendingControls) {
                        peerAudio.localEvidence.takeIf { current() && !routeQueryInFlight &&
                            it > peerAudio.requestSequence }?.also {
                            routeQueryInFlight = true
                            if (it != queriedEvidence) {
                                queriedEvidence = it
                                lastRouteResult = null
                                Log.i(TAG, "peer return evidence id=$id sequence=$it elapsed=${now() - startedAt}ms")
                            }
                        }
                    }
                    if (evidence != null) routes.queryActiveRoute(address) { active ->
                        synchronized(pendingControls) {
                            routeQueryInFlight = false
                            if (current() && evidence == peerAudio.localEvidence && lastRouteResult != active) {
                                lastRouteResult = active
                                Log.i(TAG, "peer return route id=$id active=$active elapsed=${now() - startedAt}ms")
                            }
                            if (current() && evidence == peerAudio.localEvidence && !isCallAudioActive() &&
                                peerAudio.confirm(id, active, now())) {
                                Log.i(TAG, "peer return confirmed id=$id elapsed=${now() - startedAt}ms")
                                otherDeviceTookOver = false
                                setPeerHoldsAudio(false, "return confirmed")
                                statusMessage = "已切回手机"
                                if (earStateInitialized && (leftStablyWorn || rightStablyWorn))
                                    peerAudio.interruption?.let(routes::resumePeer)
                                else revokePeerResume()
                                peerAudio.interruption = null
                                mediaActions.cancelTakeoverReplay()
                                notifyState()
                                launchTask("HyperPods-peer-confirmed") {
                                    sleep(1_500)
                                    synchronized(pendingControls) {
                                        peerAudio.finish(id)
                                        notifyState()
                                    }
                                }
                            }
                        }
                    }
                    sleep(500)
                }
            } catch (t: Exception) {
                synchronized(pendingControls) { endUnconfirmed("切回手机失败，请重试") }
                Log.w(TAG, "peer return worker", t)
            }
        }
        return AirPodsResult.OK
    }
    private fun admitted() = connected && controlReady && AirPodsModels.isKnown(modelNumber)
    private fun currentModel() = AirPodsModels.of(modelNumber)
    private fun supportsFeature(id: String) = ModelFeaturePolicy.supports(modelNumber, id)
    private fun notifyState() {
        synchronized(pendingControls) { cancelInvalidRouteReturn() }
        host.notifyState()
    }
    private fun logState(reason: String) = host.logState(reason)
    private fun requestImmediateAttempt() = host.requestImmediateAttempt()
    private fun start() = host.startIfStopped()
    // The production launcher keeps the original named daemon threads; tests control their time.
    private fun launchTask(name: String, block: () -> Unit): Thread = launch(name, block)

    fun bindCallbacks() = mediaActions.bind(this)

    override fun wearAllowsReclaim() = !earDetection || leftStablyWorn || rightStablyWorn

    private val streamingRevision = java.util.concurrent.atomic.AtomicLong()

    // A framework playback callback is not a route choice. In manual mode, wait for
    // headset evidence that the phone is the source. For either mode, only the return
    // request itself may announce a new stream over a peer.
    private fun mayReportLocalPlayback(): Boolean =
        !peerAudio.remote && !peerHoldsAudio && peerAudio.phase != "requesting" &&
            (automaticAudioReturn || peerAudio.occupancy == "local")

    private fun passiveControl(at: Long): Boolean =
        (multiDeviceEnabled || peerLinked) && pendingAudioTakeover == null &&
            peerAudio.phase != "requesting" && at >= holdOwnershipUntilMs &&
            (!multiDeviceEnabled || !mayReportLocalPlayback() || !mediaActions.isMusicActive())

    /** Neither the foreground shortcut nor canOpen may undo a manual-mode yield on a media hint. */
    fun playbackRequestsControl(): Boolean = synchronized(pendingControls) {
        (!multiDeviceDesired || automaticAudioReturn ||
            (!peerLinked && !peerAudio.remote && !peerHoldsAudio && !otherDeviceTookOver && !connectionPolicy.isCancelled())) &&
            mediaActions.isMusicActive()
    }

    override fun onMediaStreamingChanged(streaming: Boolean) {
        val session = controlSessionId
        val revision = streamingRevision.incrementAndGet()
        if (!connected || !controlReady) return
        streamingWorker.execute {
            synchronized(pendingControls) {
                if (session != controlSessionId || revision != streamingRevision.get() ||
                    !running.get() || !admitted()) return@execute
                refreshPeerCallState()
                syncPeerHoldsAudioToBridge()
                if (host.enhancementAccessAvailable() && multiDeviceEnabled && localMac.isNotEmpty() &&
                    !isCallAudioActive() && (!streaming || (mayReportLocalPlayback() && mediaActions.isMusicActive())) &&
                    revision == streamingRevision.get()) {
                    runCatching { aacp.sendMediaInformataion(localMac, streamingState = streaming) }
                }
            }
        }
    }

    override fun peerOwnsAudio(): Boolean = try {
        if (!multiDeviceEnabled || !connected || !controlReady || !AirPodsModels.isKnown(modelNumber)) false else {
            val src = aacp.audioSource
            val sourceIsOther = src != null && src.type != AACPManager.Companion.AudioSourceType.NONE &&
                localMac.isNotEmpty() && !macEquals(src.mac, localMac)
            !aacp.owns || otherDeviceTookOver || sourceIsOther
        }
    } catch (_: Throwable) { false }

    /**
     * Headset-reported occupancy only. [peerOwnsAudio] deliberately stays as-is (it also feeds
     * pause/yield decisions and carries a `!aacp.owns` fallback), but that fallback goes true
     * while this phone is playing normally, so it cannot answer "does the peer hold the audio".
     */
    override fun peerOccupiesAudio(): Boolean = peerAudio.remote

    // A Play observed during a headset-reported call must not wait out the quiet window
    // and turn into an unsolicited return when the peer goes back to media.
    override fun autoReclaimEnabled() = multiDeviceEnabled && automaticAudioReturn &&
        aacp.audioSource?.type != AACPManager.Companion.AudioSourceType.CALL && host.enhancementAccessAvailable()

    override fun autoReclaimAllowed() = autoReclaimEnabled() && now() - lastYieldAtMs > YIELD_SETTLE_MS

    override fun reclaimCooldownMs() = (TAKEOVER_COOLDOWN_MS - (now() - lastTakeOverAtMs))
        .coerceIn(0L, TAKEOVER_COOLDOWN_MS)

    override fun onUserResumedAfterOurPause() {
        synchronized(pendingControls) {
            val worn = stableWornCount(now())
            earPauseHeldByUser = EarWearPolicy.nextHold(
                earPauseHeldByUser, woreAgain = false, userResumed = true)
            cancelEarPause()
            Log.i(TAG, "user resumed playback; ear pause held=" + earPauseHeldByUser + " worn=" + worn)
        }
    }

    /** A deferred playback edge belongs to the device/session that observed it, not its replacement. */
    override fun onMusicReclaimRequested(playbackEpoch: Long) {
        synchronized(pendingControls) {
            // 进入锁之前做的media预检到这里可能已经过期：预检与这把锁的交接期间，
            // 可能已有新的报告（peer 侧状态或占用变化）落地，故在锁内重新确认 peer 仍占用音频。
            // Ordinary playback must still have live remote occupancy. Only an explicit
            // self-play edge may use non-ownership before the source report arrives.
            val explicitSelfPlay = mediaActions.isSelfPlayMusicReclaimCurrent(playbackEpoch)
            if (!peerAudio.remote && !(explicitSelfPlay && peerOwnsAudio())) return
            if (peerAudio.phase == "requesting" || peerAudio.phase == "confirmed") return
            if (automaticAudioReturn && host.enhancementAccessAvailable() &&
                multiDeviceEnabled && (!earDetection || leftStablyWorn || rightStablyWorn) &&
                !isCallAudioActive() &&
                mediaActions.isMusicReclaimCurrent(playbackEpoch)) {
                takeOverAudio(userInitiated = false)
            }
        }
    }

    /** A conversation or unavailable local mode blocks automatic media on every entry. */
    private fun isCallAudioActive(): Boolean = mediaActions.communicationActiveOrNull() != false ||
        aacp.audioSource?.type == AACPManager.Companion.AudioSourceType.CALL

    private fun shouldProtectLocalCall(): Boolean = mediaActions.communicationActiveOrNull() != false ||
        (aacp.audioSource?.let { it.type == AACPManager.Companion.AudioSourceType.CALL &&
            localMac.isNotEmpty() && macEquals(it.mac, localMac) } == true)

    /** A user/player/ear pause owns the decision, even while a takeover thread is sleeping. */
    override fun onPlaybackPaused() = synchronized(pendingControls) {
        revokePeerResume()
        if (peerAudio.phase == "requesting") {
            peerAudio.cancel()
            statusMessage = "切回已取消，请重新操作"
            notifyState()
        }
        if (isCallAudioActive()) {
            revokeAutomaticEarPlayback()
            revokePeerResume()
        }
        pendingAudioTakeover = null
        takeoverGeneration++
        cancelInvalidRouteReturn()
        holdOwnershipUntilMs = 0L
        syncPeerHoldsAudioToBridge()
    }

    fun updateEarDetection(enabled: Boolean) = synchronized(pendingControls) {
        earDetection = enabled
        if (!enabled) cancelEarMediaHold()
        publishWearRoute()
    }

    /**
     * 只数减少就暂停，只数增加才恢复我们暂停的播放。
     * 第一包只播种。关掉佩戴检测时仍更新稳定戴上，供降噪回读和空闲重连用。
     */
    fun handleEarDetectionPacket(packet: ByteArray): Unit = synchronized(pendingControls) {
        if (!admitted() || !supportsFeature("ear_detection")) return@synchronized
        // Accept full 8-byte notification or trailing 2 status bytes
        val slots = when {
            earDetectionParser.isEarDetectionData(packet) -> {
                earDetectionParser.setStatus(packet)
                WearSlots(earDetectionParser.status[0], earDetectionParser.status[1])
            }
            packet.size == 2 -> WearSlots(packet[0], packet[1])
            else -> return
        }
        val nowMs = now()
        state.wearObservedAtMs = nowMs
        if (pendingWearSwap == slots) return
        pendingWearSwap = null
        firstWearWithoutOrder = if (modelNumber == "A3049" && firstSlotIsRight == null) slots else null
        val physical = slots.physical(firstSlotIsRight == true)
        val sinceRemoval = lastSingleBudTransitionAtMs?.let { nowMs - it }
        if (firstSlotIsRight != null && sinceRemoval != null && sinceRemoval in 0L..WearSlots.HANDOFF_MS &&
            physical.reversesSingle(leftBud, rightBud) && !batteryLeftCharging && !batteryRightCharging
        ) {
            // Do not let an ambiguous role change authorize Find sound on either side.
            state.wearReportLeft = true
            state.wearReportRight = true
            pendingWearSwap = slots
            // Keep the single listener, even when the next 0x04 is late or missing.
            // A different wear notification or session reset supersedes this sample.
            return
        }
        applyWear(physical, nowMs)
    }

    /** A battery-only update must never extend the lifetime of Find's physical observation. */
    fun onWearBattery(packet: ByteArray, chargingChanged: Boolean) = synchronized(pendingControls) {
        val order = if (modelNumber == "A3049" && admitted()) WearSlots.rightFirst(packet) else null
        if (order != null) {
            val initial = firstWearWithoutOrder
            val pending = pendingWearSwap
            firstSlotIsRight = order
            firstWearWithoutOrder = null
            if (pending != null) {
                pendingWearSwap = null
                val resolved = pending.physical(order)
                if (resolved.reversesSingle(leftBud, rightBud)) {
                    // A real one-ear swap is not permission to resume an old ear pause.
                    revokeAutomaticEarPlayback()
                }
                applyWear(resolved, now())
                return@synchronized
            }
            if (initial != null && initial.first != initial.second) {
                // The first wear report preceded this session's first complete battery report.
                applyWear(initial.physical(order), now())
                return@synchronized
            }
        }
        if (chargingChanged) onEarChargingChanged()
    }

    private fun applyWear(physical: WearSlots, nowMs: Long) {
        val (left, right) = physical
        // UI caches may belong to yesterday or the previous socket. Only this session's
        // battery report can rule out a charging bud when the ear packet arrives first.
        val battery = appBatterySnapshot
        val leftCharging = battery.left.charging
        val rightCharging = battery.right.charging
        // Conservative Find safety evidence: an actual in-ear report blocks sound immediately,
        // even before media dwell settles. Apply case exclusions only after the physical side is known.
        val protectBoth = firstWearWithoutOrder?.ambiguousForFind == true
        state.wearReportLeft = protectBoth || (EarWearPolicy.inEar(left, leftCharging) && !leftBud.caseLatched)
        state.wearReportRight = protectBoth || (EarWearPolicy.inEar(right, rightCharging) && !rightBud.caseLatched)
        if ((leftInEar && !EarWearPolicy.inEar(left, leftCharging)) ||
            (rightInEar && !EarWearPolicy.inEar(right, rightCharging))) revokePeerResume()
        leftInEar = EarWearPolicy.inEar(left, leftCharging)
        rightInEar = EarWearPolicy.inEar(right, rightCharging)
        val leftKnown = battery.left.level in 0..100
        val rightKnown = battery.right.level in 0..100
        if (!earStateInitialized) {
            // 第一包只播种，不发播放/暂停。连上时已经戴着也不会自动开播。
            leftBud = EarWearPolicy.step(leftBud, left, leftCharging, leftKnown, nowMs)
            rightBud = EarWearPolicy.step(rightBud, right, rightCharging, rightKnown, nowMs)
            earStateInitialized = true
            publishStableWorn()
            syncEarDwell(nowMs)
            Log.i(
                TAG,
                "ear init L=${if (leftInEar) "in" else "out"} R=${if (rightInEar) "in" else "out"} " +
                    "(no media action) raw=${"%02X %02X".format(left, right)}"
            )
            notifyState()
            return
        }
        val endLeft = EarWearPolicy.streakEnding(leftBud, left, leftCharging)
        val endRight = EarWearPolicy.streakEnding(rightBud, right, rightCharging)
        val prevWorn = wornBit(leftBud, nowMs, endLeft || endRight) +
            wornBit(rightBud, nowMs, endLeft || endRight)
        leftBud = EarWearPolicy.step(leftBud, left, leftCharging, leftKnown, nowMs)
        rightBud = EarWearPolicy.step(rightBud, right, rightCharging, rightKnown, nowMs)
        val worn = wornCount(leftBud) + wornCount(rightBud)
        publishStableWorn()
        Log.i(
            TAG,
            "ear L=${if (leftInEar) "in" else "out"} R=${if (rightInEar) "in" else "out"} " +
                "stable=$prevWorn->$worn held=$earPauseHeldByUser " +
                "charging=${if (batteryLeftCharging) "L" else "-"}${if (batteryRightCharging) "R" else "-"} " +
                "raw=${"%02X %02X".format(left, right)}"
        )
        syncEarDwell(nowMs)
        if (!earDetection) return
        dispatchStableWear(prevWorn, worn)
    }

    /** 摘下暂停保留短防抖窗口；窗口内放回取消，留在耳朵里的另一只不取消。 */
    private fun scheduleEarPause() {
        val generation = earPauseGeneration.incrementAndGet()
        val sessionId = controlSessionId
        launchTask(name = "HyperPods-ear-pause") {
            sleep(EarWearPolicy.DEBOUNCE_MS)
            // Cancellation, state validation and dispatch share the session lock. A completed
            // disable/close/stop cannot race a checked-but-not-yet-dispatched old pause.
            synchronized(pendingControls) {
                if (earPauseGeneration.get() != generation || controlSessionId != sessionId ||
                    !running.get() || !admitted() || !earDetection ||
                    earPauseHeldByUser || pendingPauseCancelled()
                ) return@launchTask
                if (isCallAudioActive()) {
                    revokeAutomaticEarPlayback()
                    return@launchTask
                }
                val requested = mediaActions.pauseIfPlaying(resumeOnWear = !confirmedNoWear())
                Log.i(
                    TAG,
                    if (requested) "ear pause requested (a bud left, debounced ${EarWearPolicy.DEBOUNCE_MS}ms)"
                    else "ear pause skipped"
                )
            }
        }
    }

    fun cancelEarPause() {
        earPauseGeneration.incrementAndGet()
    }

    /** 充电位或电量是否已知变了就立刻重算。还没见过入耳包时，不用充电位猜戴没戴。 */
    fun onEarChargingChanged() = synchronized(pendingControls) {
        if (!admitted()) return@synchronized
        if (leftBud.raw == null && rightBud.raw == null) return
        val nowMs = now()
        val battery = appBatterySnapshot
        if ((leftInEar && battery.left.charging) || (rightInEar && battery.right.charging))
            revokePeerResume()
        val endLeft = leftBud.raw?.let {
            EarWearPolicy.streakEnding(leftBud, it, battery.left.charging)
        } ?: false
        val endRight = rightBud.raw?.let {
            EarWearPolicy.streakEnding(rightBud, it, battery.right.charging)
        } ?: false
        val prevWorn = wornBit(leftBud, nowMs, endLeft || endRight) +
            wornBit(rightBud, nowMs, endLeft || endRight)
        if (leftBud.raw != null) {
            leftBud = EarWearPolicy.onCharging(
                leftBud, battery.left.charging, battery.left.level in 0..100, nowMs,
            )
        }
        if (rightBud.raw != null) {
            rightBud = EarWearPolicy.onCharging(
                rightBud, battery.right.charging, battery.right.level in 0..100, nowMs,
            )
        }
        refreshInstantInEar()
        val worn = wornCount(leftBud) + wornCount(rightBud)
        publishStableWorn()
        Log.i(
            TAG,
            "ear charging changed stable=$prevWorn->$worn held=$earPauseHeldByUser " +
                "L=${if (leftInEar) "in" else "out"} R=${if (rightInEar) "in" else "out"}"
        )
        syncEarDwell(nowMs)
        if (!earDetection || !earStateInitialized) return
        dispatchStableWear(prevWorn, worn)
    }

    private fun wornCount(bud: EarWearPolicy.Bud): Int = if (bud.worn) 1 else 0

    private fun wornBit(bud: EarWearPolicy.Bud, nowMs: Long, countLatent: Boolean): Int =
        if (bud.raw != null && EarWearPolicy.wornForEdge(bud, nowMs, countLatent)) 1 else 0

    fun stableWornCount(nowMs: Long): Int =
        (if (EarWearPolicy.wornNow(leftBud, nowMs)) 1 else 0) +
            (if (EarWearPolicy.wornNow(rightBud, nowMs)) 1 else 0)

    private fun publishStableWorn() {
        if (leftStablyWorn && rightStablyWorn && (leftBud.worn xor rightBud.worn)) {
            lastSingleBudTransitionAtMs = now()
        } else if ((leftBud.worn && rightBud.worn) ||
            (leftBud.raw != null && rightBud.raw != null &&
                EarWearPolicy.confirmedOut(leftBud) && EarWearPolicy.confirmedOut(rightBud))) {
            lastSingleBudTransitionAtMs = null
        }
        leftStablyWorn = leftBud.worn
        rightStablyWorn = rightBud.worn
        // Output restoration is independent of playback. No listener means no old autoplay token.
        if (confirmedNoWear()) mediaActions.clearEarPause()
        publishWearRoute()
        if (earStateInitialized) {
            val address = host.deviceAddress.orEmpty()
            if (address.isNotEmpty()) {
                lastWearAddress = address
                lastWearWasOut = !leftStablyWorn && !rightStablyWorn
            }
        }
        if (leftStablyWorn || rightStablyWorn) mediaActions.resumeReclaimAfterWear()
    }

    private fun refreshInstantInEar() {
        val battery = appBatterySnapshot
        leftBud.raw?.let { leftInEar = EarWearPolicy.inEar(it, battery.left.charging) }
        rightBud.raw?.let { rightInEar = EarWearPolicy.inEar(it, battery.right.charging) }
    }

    /** Current session only: each bud is removed or charging, with no confirmed listener. */
    private fun confirmedNoWear(): Boolean {
        if (!connected || !earStateInitialized || leftStablyWorn || rightStablyWorn) return false
        val battery = appBatterySnapshot
        return EarWearPolicy.confirmedOut(leftBud, battery.left.charging) &&
            EarWearPolicy.confirmedOut(rightBud, battery.right.charging)
    }

    /** Stable wear uses this session's battery + dwell, never cached UI/raw 0x00 alone. */
    fun publishWearRoute(select: Boolean = false, address: String? = host.deviceAddress,
        peer: Boolean = peerHoldsAudio || (multiDeviceEnabled && peerAudio.remote) ||
            (peerLinked && passiveControl(now()))) {
        if (!admitted() || !host.preciseRoutingAvailable) return
        val target = address ?: return
        if (me.hyperpods.bridge.BuildConfig.DEBUG) {
            val battery = appBatterySnapshot
            fun bud(value: EarWearPolicy.Bud, known: Boolean, charging: Boolean, stable: Boolean) =
                "raw=${value.raw?.toInt()?.and(0xff)} known=$known charging=$charging latch=${value.caseLatched} stable=$stable"
            routes.traceWear("session=$controlSessionId enabled=$earDetection " +
                "left[${bud(leftBud, battery.left.level in 0..100, battery.left.charging, leftStablyWorn)}] " +
                "right[${bud(rightBud, battery.right.level in 0..100, battery.right.charging, rightStablyWorn)}] " +
                "bothOut=${confirmedNoWear()} peer=$peer select=$select")
        }
        routes.publishWear(target, earDetection,
            connected && (leftStablyWorn || rightStablyWorn), peer, select,
            inCase = connected && earStateInitialized &&
                appBatterySnapshot.left.charging && appBatterySnapshot.right.charging,
            bothOut = confirmedNoWear())
    }

    /**
     * 还没稳定戴上的瞬时在耳，是刚放回来，取消在途暂停。
     * 已经戴着的那只不算，否则摘下一只时暂停发不出去。
     * 电量还未知的 `0x00` 也取消：只收回还没发出的暂停，不会把耳机记成戴上。
     * 盒子里上了锁的 `0x00`，充电位灭一下不算放回来。
     */
    private fun pendingPauseCancelled(): Boolean =
        EarWearPolicy.cancelsPendingPause(leftInEar, leftBud) ||
            EarWearPolicy.cancelsPendingPause(rightInEar, rightBud)

    private fun dispatchStableWear(prevWorn: Int, worn: Int) {
        if (confirmedNoWear()) mediaActions.clearEarPause()
        if (pendingPauseCancelled()) cancelEarPause()
        if (isCallAudioActive()) revokeAutomaticEarPlayback()
        else when (EarWearPolicy.mediaAction(prevWorn, worn, earPauseHeldByUser)) {
            EarWearPolicy.Action.PAUSE -> scheduleEarPause()
            EarWearPolicy.Action.RESUME -> {
                cancelEarPause()
                mediaActions.playIfWePaused()
            }
            EarWearPolicy.Action.NONE -> Unit
        }
        earPauseHeldByUser = EarWearPolicy.nextHold(
            earPauseHeldByUser, woreAgain = worn > prevWorn, userResumed = false,
        )
    }

    private fun pendingDwellAt(bud: EarWearPolicy.Bud): Long? {
        if (bud.worn || bud.caseLatched || bud.raw != 0x00.toByte()) return null
        val since = bud.candidateSinceMs ?: return null
        return since + EarWearPolicy.WORN_DWELL_MS
    }

    /** 入耳包往往只在变化时来。到点收成稳定戴上，放回耳机不必再等下一包。 */
    private fun syncEarDwell(nowMs: Long) {
        val next = listOfNotNull(pendingDwellAt(leftBud), pendingDwellAt(rightBud)).minOrNull()
        if (next == earDwellDeadlineMs) return
        earDwellDeadlineMs = next
        val generation = earDwellGeneration.incrementAndGet()
        if (next == null) return
        val delay = (next - nowMs).coerceAtLeast(0L)
        val sessionId = controlSessionId
        launchTask(name = "HyperPods-ear-dwell") {
            try {
                if (delay > 0L) sleep(delay)
            } catch (_: InterruptedException) {
                return@launchTask
            }
            synchronized(pendingControls) {
                if (earDwellGeneration.get() != generation || controlSessionId != sessionId ||
                    earDwellDeadlineMs != next || !running.get() || !admitted()
                ) return@synchronized
                onEarDwellElapsed(now())
            }
        }
    }

    private fun onEarDwellElapsed(nowMs: Long) {
        val pending = listOfNotNull(pendingDwellAt(leftBud), pendingDwellAt(rightBud)).minOrNull()
        if (pending == null) {
            earDwellDeadlineMs = null
            return
        }
        if (pending > nowMs) {
            earDwellDeadlineMs = null
            syncEarDwell(nowMs)
            return
        }
        // 候补还没记成戴上，这一下才是只数增加，该恢复时才能恢复。
        val prevWorn = wornBit(leftBud, nowMs, countLatent = false) +
            wornBit(rightBud, nowMs, countLatent = false)
        leftBud = promoteBud(leftBud, nowMs)
        rightBud = promoteBud(rightBud, nowMs)
        val worn = wornCount(leftBud) + wornCount(rightBud)
        publishStableWorn()
        earDwellDeadlineMs = null
        Log.i(TAG, "ear dwell elapsed stable=$prevWorn->$worn")
        syncEarDwell(nowMs)
        if (!earDetection) return
        dispatchStableWear(prevWorn, worn)
    }

    private fun promoteBud(bud: EarWearPolicy.Bud, nowMs: Long): EarWearPolicy.Bud {
        if (bud.worn || !EarWearPolicy.wornNow(bud, nowMs)) return bud
        return bud.copy(worn = true)
    }

    /** A call revokes automatic intent without undoing the user's Continue suppression. */
    private fun revokeAutomaticEarPlayback() {
        cancelEarPause()
        mediaActions.clearEarPause()
    }

    /** 关掉佩戴检测时停掉暂停和抑制。稳定戴上留给降噪回读和空闲重连。 */
    private fun cancelEarMediaHold() {
        revokeAutomaticEarPlayback()
        earPauseHeldByUser = false
    }

    /** 新会话清掉抑制和稳定状态。 */
    private fun clearStableEarWear() {
        firstSlotIsRight = null
        pendingWearSwap = null
        firstWearWithoutOrder = null
        lastSingleBudTransitionAtMs = null
        cancelEarMediaHold()
        earDwellGeneration.incrementAndGet()
        earDwellDeadlineMs = null
        leftBud = EarWearPolicy.Bud()
        rightBud = EarWearPolicy.Bud()
        leftStablyWorn = false
        rightStablyWorn = false
    }

    fun resetEarSessionWear(): Unit = synchronized(pendingControls) {
        peerLinkSession = -1L
        nextGuardRefreshMs = Long.MAX_VALUE
        resetPeerAudio()
        clearStableEarWear()
        earStateInitialized = false
        leftInEar = false
        rightInEar = false
        state.wearObservedAtMs = 0L
        state.wearReportLeft = false
        state.wearReportRight = false
        publishWearRoute()
    }

    /** Keep peer memory across multipoint sessions, but migrate stale disabled-mode memory. */
    fun restoreMultipointPreferences() {
        // 2026-11-11 continuousfix1：这段「读旧值 → 写迁移默认值」必须与偏好导入互斥，
        // 否则升级迁移会用旧快照覆盖用户刚导入的策略。锁对象只取一次实例，
        // 避免 preferences() getter 在自定义 Context 下返回不同对象而锁错目标。
        val store = prefs
        synchronized(store) {
            multiDeviceDesired = store.getBoolean(KEY_MULTI_DEVICE, true)
            // Persist once before later initialization writes default multipoint preferences.
            // A saved device or explicit old toggle proves this is an upgrade, not a new install.
            automaticAudioReturn = if (store.contains(KEY_AUTOMATIC_AUDIO_RETURN))
                store.getBoolean(KEY_AUTOMATIC_AUDIO_RETURN, false)
            else {
                val existing = store.contains(KEY_MULTI_DEVICE) ||
                    !store.getString(KEY_DEVICE_MAC, "").isNullOrBlank()
                (existing && multiDeviceDesired).also {
                    store.edit().putBoolean(KEY_AUTOMATIC_AUDIO_RETURN, it).apply()
                }
            }
        }
        multiDeviceEnabled = multiDeviceDesired && host.multipointAvailable && host.enhancementAccessAvailable()
        val storedPeerHolds = prefs.getBoolean(KEY_PEER_HOLDS_AUDIO, false)
        val storedAtRaw = prefs.getLong(KEY_PEER_HOLDS_AT, 0L)
        // 旧版 prefs 只有布尔没有时间戳：迁移时以「现在」起算 TTL，不能把升级前的 true 当永久。
        val migrated = storedPeerHolds && storedAtRaw <= 0L
        val storedAt = if (migrated) PeerHoldPolicy.nowMs() else storedAtRaw
        val fresh = PeerHoldPolicy.active(storedPeerHolds, storedAt, PeerHoldPolicy.nowMs())
        peerHoldsAudio = multiDeviceDesired && fresh
        peerHoldsAudioAtMs = if (peerHoldsAudio) storedAt else 0L
        if (migrated && fresh) {
            prefs.edit().putLong(KEY_PEER_HOLDS_AT, storedAt).apply()
        }
        if (storedPeerHolds && !fresh) {
            // 过期记忆必须清掉：旧实现的布尔没有 TTL，会把 A2DP 看门狗的 10 分钟窗口反复续期。
            prefs.edit().putBoolean(KEY_PEER_HOLDS_AUDIO, false).putLong(KEY_PEER_HOLDS_AT, 0L).apply()
        }
        if (!multiDeviceDesired && storedPeerHolds) {
            prefs.edit().putBoolean(KEY_PEER_HOLDS_AUDIO, false).putLong(KEY_PEER_HOLDS_AT, 0L).apply()
        }
    }

    /** Recompute execution permission without changing the user's saved choice or peer memory. */
    fun refreshRuntimeCapabilities() = synchronized(pendingControls) {
        if (!host.earPlaybackAvailable) mediaActions.clearEarPause()
        val environment = host.multipointAvailable && host.enhancementAccessAvailable()
        val effective = multiDeviceDesired && environment
        // Runtime loss also revokes a manual request made with automatic switching disabled.
        if (multiDeviceEnabled == effective && environment) return@synchronized
        multiDeviceEnabled = effective
        if (!effective) {
            resetPeerAudio()
            pendingAudioTakeover = null
            takeoverGeneration++
            holdOwnershipUntilMs = 0L
            mediaActions.clearMultipointState()
        }
    }

    /** A peer remembered for another pair must not suppress or reclaim this pair's audio. */
    fun selectTarget(address: String) = synchronized(pendingControls) {
        val remembered = prefs.getString(KEY_PEER_ADDRESS, null)
            ?: prefs.getString(KEY_DEVICE_MAC, "").orEmpty()
        if (!remembered.equals(address, true)) {
            peerLinkSession = -1L
            peerHoldsAudio = false
            peerHoldsAudioAtMs = 0L
            otherDeviceTookOver = false
            resetPeerAudio()
            prefs.edit().putBoolean(KEY_PEER_HOLDS_AUDIO, false).putLong(KEY_PEER_HOLDS_AT, 0L).apply()
        }
        prefs.edit().putString(KEY_PEER_ADDRESS, address).apply()
    }

    /** 记录"音频是否在对端"并**跨会话持久化**（OI-C12）。关闭与迟到音源回调共用同一把锁。 */
    private fun setPeerHoldsAudio(holds: Boolean, reason: String) {
        synchronized(pendingControls) {
            val next = multiDeviceEnabled && holds
            // Only a new headset observation can renew expired cross-session memory.
            val observedAt = if (next) PeerHoldPolicy.nowMs() else 0L
            if (peerHoldsAudio != next || (next && !PeerHoldPolicy.active(true, peerHoldsAudioAtMs, observedAt))) {
                Log.i(TAG, "peerHoldsAudio=$next ($reason)")
                peerHoldsAudioAtMs = observedAt
                prefs.edit()
                    .putString(KEY_PEER_ADDRESS, host.deviceAddress.orEmpty())
                    .putBoolean(KEY_PEER_HOLDS_AUDIO, next)
                    .putLong(KEY_PEER_HOLDS_AT, peerHoldsAudioAtMs)
                    .apply()
            }
            peerHoldsAudio = next
            syncPeerHoldsAudioToBridge()
        }
    }

    /** Use the existing support heartbeat, not a second timer. A stopped session never renews. */
    fun onSupportLeaseRenewed() = synchronized(pendingControls) {
        if (running.get() && admitted() && now() >= nextGuardRefreshMs) syncPeerHoldsAudioToBridge()
    }

    /** 把当前记忆同步给蓝牙侧（进程重启后它自己记不住，见 [peerHoldsAudio]）。 */
    fun syncPeerHoldsAudioToBridge() {
        synchronized(pendingControls) {
            cancelInvalidRouteReturn()
            if (!admitted() || !host.enhancementAccessAvailable()) return
            // The Bluetooth owner can be late or unavailable. A confirmed second
            // link may still veto autonomous work, never authorize a profile write.
            if (!host.preciseRoutingAvailable && !peerLinked) return
            runCatching {
                val addr = host.deviceAddress?.takeIf { it.isNotBlank() } ?: return
                // A control-recovery window authorizes AACP, not the Bluetooth watchdog's A2DP
                // reconnects. Only actual playback or an explicit media takeover enables those.
                // Serialize broadcasts with disable, so an older true cannot follow its false.
                val remembered = multiDeviceEnabled &&
                    PeerHoldPolicy.active(peerHoldsAudio, peerHoldsAudioAtMs, PeerHoldPolicy.nowMs())
                if (multiDeviceEnabled && !remembered && peerHoldsAudio) {
                    // 记忆过期了：把内存与 prefs 一起清掉，别再给蓝牙侧续期。
                    peerHoldsAudio = false
                    peerHoldsAudioAtMs = 0L
                    prefs.edit().putBoolean(KEY_PEER_HOLDS_AUDIO, false).putLong(KEY_PEER_HOLDS_AT, 0L).apply()
                }
                // A long movie can outlast the persisted hint. Never let its expiry
                // override the source reported by this still-connected session.
                val holds = multiDeviceEnabled && (peerAudio.remote || remembered)
                val at = now()
                val passive = passiveControl(at)
                val sharedIdle = peerLinked && passive
                routes.announcePeerHoldsAudio(addr, holds, passive, sharedIdle)
                nextGuardRefreshMs = if (holds || passive) at + PeerHoldPolicy.TTL_MS / 2 else Long.MAX_VALUE
                // Playback/ownership sync must carry the same complete wear snapshot. Omitting
                // bothOut here cancels an already queued phone release on every pause callback.
                publishWearRoute(address = addr, peer = holds || sharedIdle)
            }
        }
    }

    fun setMultiDeviceEnabled(enabled: Boolean): Int {
        synchronized(pendingControls) {
            if (enabled) {
                val accessResult = host.enhancementAccessResult()
                if (accessResult != AirPodsResult.OK) return accessResult
            }
            multiDeviceDesired = enabled
            multiDeviceEnabled = enabled && host.multipointAvailable && host.enhancementAccessAvailable()
            val edit = prefs.edit()
                .putBoolean(KEY_MULTI_DEVICE, enabled)
                .putBoolean(KEY_VENDOR_SPOOF, enabled)
            if (!enabled) {
                peerLinkSession = -1L
                resetPeerAudio()
                connectionPolicy.noteControlRequested(now())
                pendingAudioTakeover = null
                takeoverGeneration++
                holdOwnershipUntilMs = 0L
                otherDeviceTookOver = false
                peerHoldsAudio = false
                peerHoldsAudioAtMs = 0L
                // Local suppression must end even when there is no admitted target to publish to.
                if (host.preciseRoutingAvailable) routes.announcePeerHoldsAudio(null, false, false)
                edit.putBoolean(KEY_PEER_HOLDS_AUDIO, false)
                edit.putLong(KEY_PEER_HOLDS_AT, 0L)
                mediaActions.clearMultipointState()
            }
            edit.apply()
            if (running.get()) mediaActions.start()
            logState(if (enabled) "multiOn" else "multiOff")
            syncPeerHoldsAudioToBridge()
        }
        statusMessage = if (enabled && !multiDeviceEnabled) "双设备偏好已保存；当前环境尚未确认可用"
            else routes.multiDeviceStatus(enabled)
        notifyState()
        // OK confirms the saved local preference; current host evidence separately enables use.
        Log.i(TAG, "setMultiDevice enabled=$enabled (VendorID spoof preference) ok=true")
        return AirPodsResult.OK
    }

    fun setAutomaticAudioReturnEnabled(enabled: Boolean): Int = synchronized(pendingControls) {
        if (enabled) {
            val accessResult = host.enhancementAccessResult()
            if (accessResult != AirPodsResult.OK) return@synchronized accessResult
        }
        prefs.edit().putBoolean(KEY_AUTOMATIC_AUDIO_RETURN, enabled).apply()
        applyAutomaticAudioReturn(enabled)
        AirPodsResult.OK
    }

    /** Imports preserve desired policy without granting access or starting a takeover. */
    fun refreshAutomaticAudioReturnPreference() = synchronized(pendingControls) {
        val desired = prefs.getBoolean(KEY_AUTOMATIC_AUDIO_RETURN, false)
        if (automaticAudioReturn != desired) applyAutomaticAudioReturn(desired)
    }

    private fun applyAutomaticAudioReturn(enabled: Boolean) {
        automaticAudioReturn = enabled
        if (!enabled) {
            val queuedAutomatic = pendingAudioTakeover?.userInitiated == false
            val returningAutomatically = peerAudio.phase == "requesting" && !peerAudio.requestWasUserInitiated
            if (queuedAutomatic) pendingAudioTakeover = null
            val returningManually = pendingAudioTakeover?.userInitiated == true ||
                (peerAudio.phase == "requesting" && peerAudio.requestWasUserInitiated)
            // Drop deferred playback-edge work too; its old epoch must not revive if the
            // user turns automatic return on again. An explicit return owns its own epoch.
            if (!returningManually) mediaActions.cancelTakeoverReplay()
            if (queuedAutomatic || returningAutomatically) {
                takeoverGeneration++
                holdOwnershipUntilMs = 0L
            }
            if (returningAutomatically) {
                peerAudio.cancel()
                revokePeerResume()
                statusMessage = "已改为仅手动切回"
            }
        }
        if (!enabled) syncPeerHoldsAudioToBridge()
        notifyState()
    }

    /** Compatibility entry: queues control recovery when needed, then uses the scoped engine. */
    fun takeOverAudio(userInitiated: Boolean = true): Int = synchronized(pendingControls) {
        val accessResult = host.enhancementAccessResult()
        if (accessResult != AirPodsResult.OK) return@synchronized accessResult
        if (!host.multipointAvailable || (!userInitiated && (!multiDeviceEnabled || !automaticAudioReturn)))
            return@synchronized AirPodsResult.ERR_NOT_READY
        if (!userInitiated && !connected && !state.settings.automaticConnectionEnabled)
            return@synchronized AirPodsResult.ERR_NOT_READY
        refreshPeerCallState()
        logState(if (userInitiated) "takeOver(user)" else "takeOver(auto)")
        if (isCallAudioActive()) {
            pendingAudioTakeover = null
            mediaActions.cancelTakeoverReplay()
            revokePeerResume()
            if (peerAudio.phase == "requesting") {
                peerAudio.cancel()
                holdOwnershipUntilMs = 0L
                notifyState()
            }
            return@synchronized AirPodsResult.ERR_BUSY
        }
        if (peerAudio.phase == "requesting" || peerAudio.phase == "confirmed")
            return@synchronized AirPodsResult.ERR_BUSY
        if (!userInitiated && !mediaActions.isMusicActive())
            return@synchronized AirPodsResult.ERR_NOT_READY
        val requestTarget = host.deviceAddress ?: prefs.getString(KEY_DEVICE_MAC, "").orEmpty()
        if (requestTarget.isBlank()) return@synchronized AirPodsResult.ERR_NOT_CONNECTED
        connectionPolicy.noteControlRequested(now())
        if (!connected || !controlReady) {
            val pending = pendingAudioTakeover
            if (pending != null && pending.isValid(now(), requestTarget, controlSessionId) &&
                (pending.userInitiated ||
                    pending.playbackEpoch?.let(mediaActions::isTakeoverPlaybackCurrent) == true))
                return@synchronized AirPodsResult.ERR_BUSY
            // Observe pause while waiting for control, before beginAudioReturn can run.
            val playbackEpoch = if (userInitiated) {
                mediaActions.cancelTakeoverReplay()
                null
            } else mediaActions.beginAutomaticTakeoverPlayback()
            pendingAudioTakeover = AudioTakeoverRequest(userInitiated, requestTarget, controlSessionId,
                now() + 20_000L, playbackEpoch)
            requestImmediateAttempt()
            if (!running.get()) start()
            statusMessage = "正在连接耳机，随后切回手机…"
            notifyState()
            return@synchronized AirPodsResult.OK
        }
        if (!AirPodsModels.isKnown(modelNumber)) return@synchronized AirPodsResult.ERR_UNSUPPORTED
        if (localMac.isEmpty()) {
            statusMessage = "蓝牙本机地址不可用，请重新连接控制服务"
            notifyState()
            return@synchronized AirPodsResult.ERR_NOT_READY
        }
        beginAudioReturn(requestTarget, userInitiated, requireRemote = false, claimImmediately = true)
    }

    /**
     * Ownership-lost / hijack yield (LibrePods pause path):
     * recentlyLostOwnership + sendPause + pausedForOtherDevice.
     *
     * The A2DP profile is deliberately **kept connected** (idle) instead of being torn down as
     * LibrePods does: measured on OS4, dropping A2DP made every reclaim start from
     * `STATE_DISCONNECTED -> STATE_CONNECTING` (~2-4s), and during that window the headset saw
     * no stream from this phone and handed the audio straight back to the iPad. An idle A2DP
     * renders nothing on Apple multipoint — the "audio source" decides — so keeping it costs
     * nothing and makes the reclaim instant.
     * HFP is always kept for 手机信号.
     */
    private fun yieldToPeerLibrePods(reason: String): Unit = synchronized(pendingControls) {
        if (!admitted() || !multiDeviceEnabled || !host.enhancementAccessAvailable()) return
        if (shouldProtectLocalCall()) {
            Log.i(TAG, "media yield ignored during local conversation ($reason)")
            return
        }
        // Hijack can arrive before an OWNS=false echo. Retire the old request before
        // this handoff records a new exact pause, so its sleeping worker/finish timer
        // cannot consume the new receipt or replace the new remote status.
        if (peerAudio.phase == "requesting" || peerAudio.phase == "confirmed") {
            peerAudio.cancel()
            mediaActions.cancelTakeoverReplay()
            revokePeerResume()
        }
        // 让出 = 主动放弃，控制通道不再自动拉回；等用户播放 / 打开界面 / 显式请求。
        // （控制-only 连接本身不抢音频，但"不背着用户动手"这条原则优先。）
        connectionPolicy.cancel(LinkDropReason.YIELDED)
        modeState.releasePending()
        pendingAudioTakeover = null
        takeoverGeneration++
        cancelInvalidRouteReturn()
        holdOwnershipUntilMs = 0L
        setPeerHoldsAudio(true, "yield=$reason")
        val now = now()
        if (alreadyYielded()) {
            // An unchanged ownership report is still fresh contradictory evidence, but is
            // not a new handoff. Revoke old playback/return intent and renew the quiet window
            // without another OWNS=0 that can itself elicit another ownership report.
            lastYieldAtMs = now
            mediaActions.onYieldedAgain()
            return
        }
        lastYieldAtMs = now
        lastYieldSessionId = controlSessionId
        otherDeviceTookOver = true
        Log.i(TAG, "yield →peer ($reason) [A2DP kept connected]")

        // 只有音频源明确指向对端才发暂停（connection-review M1）；未知/NONE/本机都只让出。
        val pauseForPeer = runCatching {
            val src = aacp.audioSource
            val peers = aacp.connectedDevices.map { it.mac }.toSet()
            YieldPausePolicy.shouldPause(
                audioSourceMac = src?.mac,
                audioSourceKnown = src != null &&
                    src.type != AACPManager.Companion.AudioSourceType.NONE,
                localMac = localMac,
                peerMacs = peers
            )
        }.getOrDefault(false)
        Log.i(TAG, "yield pause decision: pause=$pauseForPeer ($reason)")
        pauseForRemote(pauseForPeer)
        // Release ownership explicitly; keep the HFP phone connection available.
        try {
            aacp.sendControlCommand(AACPManager.Companion.ControlCommandIdentifiers.OWNS_CONNECTION.value, 0x00)
            if (localMac.isNotEmpty()) aacp.sendMediaInformataion(localMac, streamingState = false)
        } catch (t: Throwable) {
            Log.w(TAG, "yield release (OWNS=0/mediaInfo) failed: ${t.javaClass.simpleName} ${t.message}")
        }
        routes.ensurePhoneSignal()
        statusMessage = "音频在另一设备"
        notifyState()
        logState("yield")
    }

    private fun alreadyYielded() = otherDeviceTookOver && lastYieldSessionId == controlSessionId

    private fun pauseForRemote(pauseForPeer: Boolean) {
        if (pauseForPeer && peerAudio.remote && !peerAudio.interruptionAttempted && !isCallAudioActive()) {
            peerAudio.interruptionAttempted = true
            val token = java.util.UUID.randomUUID().toString()
            peerAudio.interruption = token
            mediaActions.onYieldedToPeer(false)
            mediaActions.observeRequestedPause()
            val capturedSession = controlSessionId
            routes.pauseForPeer(token) { handled ->
                synchronized(pendingControls) {
                    if (peerAudio.interruption != token || controlSessionId != capturedSession) {
                        routes.cancelPeerResume(token)
                    } else if (!handled) {
                        revokePeerResume()
                        // The host handles an immediate ordinary pause if observation is unavailable.
                        // A late reply or timeout must never pause playback the user has resumed.
                    }
                }
            }
        } else mediaActions.onYieldedToPeer(pauseForPeer && !peerAudio.interruptionAttempted)
    }

    fun onAudioSourceReceived(audioSource: ByteArray): Unit = synchronized(pendingControls) {
        // LibrePods does not yield purely on audio_source; ownership/hijack drive yield.
        // 但 OI-C12 需要它回答"要不要**自动**抢所有权"：对端在放 → 记住、别再抢。
        if (!admitted()) return
        if (aacp.audioSource?.type == AACPManager.Companion.AudioSourceType.CALL)
            revokeAutomaticEarPlayback()
        if (!host.enhancementAccessAvailable() || !host.multipointAvailable) {
            publishWearRoute()
            return
        }
        synchronized(pendingControls) {
            val src = aacp.audioSource ?: return
            val oldToken = peerAudio.interruption
            val oldPeer = peerAudio.peer
            peerAudio.source(src.mac.replace('-', ':'), when (src.type) {
                AACPManager.Companion.AudioSourceType.CALL -> "call"
                AACPManager.Companion.AudioSourceType.MEDIA -> "media"
                else -> "none"
            }, localMac.replace('-', ':'))
            // The local pause can precede the first remote report. Preserve it for that
            // handoff, but never carry it to another peer or back into local playback.
            if (oldPeer.isNotEmpty() && (!peerAudio.remote || !macEquals(oldPeer, peerAudio.peer))) {
                mediaActions.resetPlayerObservation()
            }
            if (oldToken != null && oldToken != peerAudio.interruption) routes.cancelPeerResume(oldToken)
            if (src.type == AACPManager.Companion.AudioSourceType.CALL) revokePeerResume()
            // Invalidate queued find selections even when peer ownership itself did not change.
            if (src.type == AACPManager.Companion.AudioSourceType.NONE || localMac.isEmpty()) publishWearRoute()
            // The source may arrive after OWNS=false. Pause once for that handoff; identical
            // source refreshes must not revoke a later Play queued inside the quiet window.
            if (multiDeviceEnabled && otherDeviceTookOver && peerAudio.remote &&
                !peerAudio.interruptionAttempted &&
                aacp.connectedDevices.any { macEquals(it.mac, peerAudio.peer) }) pauseForRemote(true)
            updatePeerName()
            notifyState()
        }
        try {
            val src = aacp.audioSource ?: return
            if (src.type == AACPManager.Companion.AudioSourceType.CALL) {
                synchronized(pendingControls) {
                    mediaActions.cancelTakeoverReplay()
                    onPlaybackPaused()
                }
            }
            if (localMac.isEmpty()) return
            val known = src.type != AACPManager.Companion.AudioSourceType.NONE
            when {
                known && !macEquals(src.mac, localMac) -> {
                    Log.i(TAG, "audio source is other device (identity redacted)")
                    setPeerHoldsAudio(true, "audio_source=peer")
                }
                known -> setPeerHoldsAudio(false, "audio_source=local")
                // NONE/未知：**不动** —— 既不当作"对端在放"，也不当作"没人持有"，
                // 免得把未知误判成"可以抢"（那正是 OI-C12 的成因）。
                else -> Unit
            }
        } catch (_: Throwable) {
        }
        reconcileObservedLocalAudio()
    }
    fun onOwnershipChangeReceived(owns: Boolean): Unit = synchronized(pendingControls) {
        if (!admitted() || !host.enhancementAccessAvailable() || !host.multipointAvailable) return
        synchronized(pendingControls) { peerAudio.ownership(owns); notifyState() }
        if (!owns) {
            val pending = pendingAudioTakeover
            if (pending != null && pending.isValid(now(),
                    host.deviceAddress.orEmpty(), controlSessionId)) return
            pendingAudioTakeover = null
            if (peerAudio.phase == "requesting") {
                peerAudio.cancel()
                takeoverGeneration++
                holdOwnershipUntilMs = 0L
                mediaActions.cancelTakeoverReplay()
                revokePeerResume()
                statusMessage = "另一台设备正在使用，已取消切回"
                notifyState()
            }
        }
        // Ownership notifications never write a LISTENING_MODE and never re-grab the
        // owner bit on behalf of a pending mode request (2026-10-11 loop fix): that
        // re-claim ran for the whole mode-hold window, which a self-renewing request kept
        // open forever. Mode writes are explicit-user-action only.
        // LibrePods: ownership lost →pause + pausedForOtherDevice + disconnectAudio
        if (!owns) {
            // A newer peer handoff revokes our playback intent. Do not start a new
            // ownership loop from its notification; local conversations are protected
            // in yieldToPeerLibrePods. Apple does not publish a general last-sound-wins rule.
            // OS4 + iPad 实测：窗口内重抢会撞掉它的第一次按下，需要对端再按播放。
            Log.i(TAG, "ownership lost →yield (LibrePods)")
            yieldToPeerLibrePods("owns=false")
        } else {
            reconcileObservedLocalAudio()
            Log.i(TAG, "ownership gained")
        }
    }

    /** Source and owner reports are independent; either can provide fresh local evidence. */
    private fun reconcileObservedLocalAudio(recoverEndedRequest: Boolean = false) {
        if (peerAudio.phase == "requesting" ||
            (!peerAudio.remote && !otherDeviceTookOver && peerAudio.phase != "failed" && !recoverEndedRequest) ||
            peerAudio.localEvidence <= 0 ||
            ((peerAudio.phase == "failed" || recoverEndedRequest) &&
                peerAudio.localEvidence <= peerAudio.requestSequence)) return
        // One outstanding read per uninterrupted local interval and physical target.
        // A change of peer, socket, session or request must permit a new read immediately.
        if (isCallAudioActive() || passiveRoutePending?.invoke() == true) return
        val sequence = peerAudio.reportSequence
        val evidence = peerAudio.localEvidence
        val session = controlSessionId
        val generation = peerAudio.generation
        val request = peerAudio.requestId
        val capturedSocket = socket
        val address = host.deviceAddress.orEmpty()
        val current = {
            socket === capturedSocket && session == controlSessionId && generation == peerAudio.generation &&
                request == peerAudio.requestId && macEquals(address, host.deviceAddress.orEmpty()) &&
                evidence == peerAudio.localEvidence
        }
        passiveRoutePending = current
        try {
            routes.queryActiveRoute(address) { active -> synchronized(pendingControls) {
                if (passiveRoutePending !== current) return@synchronized
                passiveRoutePending = null
                if (!current() || !running.get() || !admitted() || !host.enhancementAccessAvailable() ||
                    !host.multipointAvailable || isCallAudioActive()) return@synchronized
                if (!active) {
                    // Bluetooth may have caught up after this read. Don't lose the last report
                    // in a burst, or poll when nothing new arrived.
                    if (sequence != peerAudio.reportSequence) reconcileObservedLocalAudio(recoverEndedRequest)
                    return@synchronized
                }
                val interruption = peerAudio.interruption
                if (peerAudio.reconcileLocal(evidence)) {
                    mediaActions.resetPlayerObservation()
                    interruption?.let(routes::cancelPeerResume)
                    otherDeviceTookOver = false
                    setPeerHoldsAudio(false, "passive return confirmed")
                    statusMessage = "耳机音频已在这台手机"
                    notifyState()
                }
            } }
        } catch (e: RuntimeException) {
            if (passiveRoutePending === current) passiveRoutePending = null
            Log.w(TAG, "passive route query failed", e)
        }
    }

    // Under pendingControls. One initial attempt and one retry on a later complete list.
    private class Registration(var missingSince: Long? = null, var attemptsLeft: Int = 2,
        var needsMedia: Boolean = true, var needsTiPi: Boolean = true)
    private val registeredPeers = linkedMapOf<String, Registration>()
    private var registrationSessionId = -1L

    private fun registrationKey(mac: String) = mac.replace('-', ':').uppercase()

    fun onConnectedDevicesReceived(
        connectedDevices: List<AACPManager.Companion.ConnectedDevice>
    ): Unit = synchronized(pendingControls) {
        if (admitted() && multiDeviceDesired && host.enhancementAccessAvailable()) {
            val addresses = connectedDevices.map { registrationKey(it.mac) }.distinct()
            val linked = if (localMac.isEmpty()) addresses.size > 1
                else addresses.any { !macEquals(it, localMac) }
            if (linked != peerLinked) {
                peerLinkSession = if (linked) controlSessionId else -1L
                syncPeerHoldsAudioToBridge()
            }
        }
        if (!admitted() || !host.enhancementAccessAvailable() || !host.multipointAvailable || localMac.isEmpty()) {
            registeredPeers.clear()
            return
        }
        val peer = peerAudio.peer
        fun departed(mac: String) = !macEquals(mac, localMac) &&
            aacp.oldConnectedDevices.any { macEquals(it.mac, mac) } &&
            connectedDevices.none { macEquals(it.mac, mac) }
        // A's cached CALL must leave with A, even when B remains connected.
        aacp.audioSource?.takeIf { departed(it.mac) }?.let(aacp::forgetDisconnectedSource)
        // Silence and initial discovery alone cannot retire the saved hold. NONE may
        // already have cleared the displayed peer while a return was still pending.
        val lastPeerLeft = connectedDevices.all { macEquals(it.mac, localMac) } &&
            aacp.oldConnectedDevices.any { !macEquals(it.mac, localMac) &&
                (peer.isEmpty() || macEquals(it.mac, peer)) }
        val releaseHold = lastPeerLeft && (otherDeviceTookOver || peerHoldsAudio)
        if (releaseHold || (peer.isNotEmpty() && connectedDevices.none { macEquals(it.mac, peer) })) {
            val returning = peerAudio.phase == "requesting"
            resetPeerAudio()
            mediaActions.cancelTakeoverReplay()
            if (returning) {
                holdOwnershipUntilMs = 0L
                statusMessage = "另一台设备已断开，切回已取消"
            }
        }
        if (releaseHold) {
            otherDeviceTookOver = false
            setPeerHoldsAudio(false, "last peer left")
            if (statusMessage == "音频在另一设备") statusMessage = "另一台设备已断开"
        }
        updatePeerName()
        notifyState()
        if (!multiDeviceEnabled) {
            registeredPeers.clear()
            return
        }
        if (registrationSessionId != controlSessionId) {
            registeredPeers.clear()
            registrationSessionId = controlSessionId
        }
        val nowMs = now()
        val transitionAgeMs = lastSingleBudTransitionAtMs?.let { nowMs - it }
        val peers = connectedDevices.mapTo(linkedSetOf()) { registrationKey(it.mac) }
        val self = registrationKey(localMac)
        peers.remove(self)
        // The wire frame bounds present peers. Expire departures even on a returning frame.
        var absent = 0
        val entries = registeredPeers.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val since = entry.value.missingSince
            if (since != null && nowMs - since !in 0L..PEER_ABSENCE_MS) {
                entries.remove()
            } else if (entry.key !in peers) {
                if (since == null) entry.value.missingSince = nowMs
                if (++absent > MAX_ABSENT_PEERS) entries.remove()
            }
        }
        var sent = 0
        try {
            for (target in peers) {
                val previous = registeredPeers[target]
                val since = previous?.missingSince
                val bounce = since != null && modelNumber == "A3049" && transitionAgeMs != null &&
                    transitionAgeMs in 0L..SINGLE_BUD_REGISTRATION_WINDOW_MS
                val entry = if (previous == null || since != null && !bounce) {
                    sent++
                    Registration().also { registeredPeers[target] = it }
                } else previous
                entry.missingSince = null
                if (entry.attemptsLeft == 0 || !entry.needsMedia && !entry.needsTiPi || isCallAudioActive()) continue
                entry.attemptsLeft--
                if (entry.needsMedia) entry.needsMedia = !runCatching {
                    aacp.sendMediaInformationNewDevice(self, target)
                }.getOrDefault(false)
                if (entry.needsTiPi) entry.needsTiPi = !runCatching {
                    aacp.sendAddTiPiDevice(self, target)
                }.getOrDefault(false)
            }
            if (sent > 0) {
                statusMessage = "双设备：已发现 $sent 台对端"
                notifyState()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "onConnectedDevicesReceived failed: ${t.javaClass.simpleName}")
        }
    }
    fun onOwnershipToFalseRequest(sender: String, reasonReverseTapped: Boolean): Unit = synchronized(pendingControls) {
        // Preference memory changes before its main-thread listener reconciles cached state.
        // A late peer request must observe current access/host permission before OWNS=0.
        if (!admitted() || !multiDeviceEnabled || !host.enhancementAccessAvailable() ||
            !host.multipointAvailable) return
        if (shouldProtectLocalCall()) {
            Log.i(TAG, "peer handoff ignored during local conversation")
            return
        }
        try {
            // LibrePods: OWNS=0 + disconnectAudio + sendPause
            Log.i(TAG, "peer hijack reverse=$reasonReverseTapped (identity redacted)")
            // The received handoff request contradicts local ownership immediately;
            // an in-flight route reply must not win while we wait for OWNS=0 echo.
            peerAudio.ownership(false)
            // First yield already sends OWNS=0. Only a new explicit request while yielded
            // needs a separate ACK; an ordinary ownership echo must never send one.
            if (alreadyYielded()) runCatching {
                aacp.sendControlCommand(AACPManager.Companion.ControlCommandIdentifiers.OWNS_CONNECTION.value, 0)
            }.onFailure { Log.w(TAG, "peer release ACK failed", it) }
            yieldToPeerLibrePods("peer hijack reverse=$reasonReverseTapped")
        } catch (t: Throwable) {
            Log.w(TAG, "onOwnershipToFalseRequest", t)
        }
    }

    fun onPeerIdentityChanged() = synchronized(pendingControls) {
        if (admitted()) { updatePeerName(); notifyState() }
    }

    private fun updatePeerName() {
        peerAudio.name = aacp.connectedDevices.firstOrNull { macEquals(it.mac, peerAudio.peer) }?.reliableDisplayName.orEmpty()
    }

    private fun macEquals(a: String, b: String): Boolean =
        a.replace("-", ":").equals(b.replace("-", ":"), ignoreCase = true)

    companion object {
        const val KEY_AUTOMATIC_AUDIO_RETURN = "automatic_audio_return"
        private const val TAG = "HyperPods/Protocol"
        private const val KEY_PEER_ADDRESS = "peer_holds_audio_address"
        private val streamingWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "HpMediaStreaming").apply { isDaemon = true }
        }
        private const val PEER_ABSENCE_MS = 3_000L
        private const val SINGLE_BUD_REGISTRATION_WINDOW_MS = 5_000L
        private const val MAX_ABSENT_PEERS = 8
        /** Avoid connect/disconnect thrash when music session blips. */
        private const val TAKEOVER_COOLDOWN_MS = 800L
        /** Re-claim inside the original user-takeover hold window. */
        private const val HOLD_OWNERSHIP_MS = 5000L
        /** After yielding, only an explicit user play press may re-claim during this period. */
        private const val YIELD_SETTLE_MS = 3000L
    }
}
