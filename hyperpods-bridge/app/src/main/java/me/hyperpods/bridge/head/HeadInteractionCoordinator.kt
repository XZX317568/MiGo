package me.hyperpods.bridge.head

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.Observer
import me.hyperpods.bridge.head.comms.*
import me.hyperpods.bridge.head.voice.NativeHeadVoice
import me.hyperpods.bridge.protocol.HeadGesture
import me.hyperpods.bridge.protocol.HeadGestureDetector
import me.hyperpods.bridge.protocol.HeadTrackingSample
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.protocol.VoiceAssistantLauncher
import me.hyperpods.bridge.R
import kotlin.math.sin

/** The existing control service owns this coordinator and the only AACP session. */
class HeadInteractionCoordinator(
    private val context: Context,
    private val state: () -> HeadTrackingState,
    private val tracking: (HeadInteractionMachine.Scope, Boolean) -> Boolean,
    private val publish: (Bundle) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val settings = HeadSettings(context)
    private val detector = HeadGestureDetector()
    private val targets = linkedMapOf<String, HeadInteractionTarget>()
    // Available inventory may disappear while the exact queued operation is still cancellable.
    private val executingTarget = HeadExecutingTarget<HeadInteractionTarget> { it.cancelInteraction() }
    private var closed = false
    private var status = "头部动作已关闭"
    private var callSetupStatus: String? = null
    private var callPreparations = 0
    private val scopeSetup = HeadScopeSetup(VoiceAssistantLauncher::suExec)
    private var trackedScope: HeadInteractionMachine.Scope? = null
    private var trialCaller = -1
    private var trialToken = ""
    private var trialRequestToken = ""
    private var feedbackTrack: AudioTrack? = null
    private val voice = NativeHeadVoice(context, object : NativeHeadVoice.Listener {
        override fun onReadinessChanged() { refresh() }
        override fun onListeningStarted(sessionId: String, headsetMicrophone: Boolean) {
            if (machine.listeningStarted(sessionId, headsetMicrophone, now())) playFeedback(true)
            refresh()
        }
        override fun onSpeechFinished(sessionId: String) { machine.speechFinished(sessionId, now()); refresh() }
        override fun onRecognition(sessionId: String, text: String) { machine.recognition(sessionId, text, now()); refresh() }
        override fun onInterrupted(sessionId: String, reason: String) { machine.interrupted(sessionId, reason); refresh() }
    })
    private val machine: HeadInteractionMachine = HeadInteractionMachine(object : HeadInteractionMachine.Port {
        override fun valid(scope: HeadInteractionMachine.Scope, target: HeadInteractionMachine.Target): Boolean {
            val current = state()
            return eligible(current) && scope == current.scope() &&
                (target.kind == HeadInteractionMachine.Kind.TEST || settings.enabled &&
                    targets[target.id]?.let { allowed(it) && it.isValid() } == true)
        }
        override fun track(scope: HeadInteractionMachine.Scope, enabled: Boolean): Boolean {
            detector.reset()
            val result = tracking(scope, enabled)
            trackedScope = if (enabled && result) scope else null
            return result
        }
        // The voice bridge rejects oversized requests. Never shorten a readback and then send
        // the full draft: confirmation must cover the exact recipient and content spoken.
        override fun speak(token: String, text: String) {
            if (targets[machine.targetId]?.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE && isLocked())
                machine.cancel("请解锁后重新发起回复")
            else voice.speak(token, text)
        }
        override fun prepareReply(token: String, target: HeadInteractionMachine.Target) {
            val actual = targets[target.id]
            fun eligibleForReply(): Boolean {
                val current = state()
                return !closed && actual != null && targets[target.id] === actual && allowed(actual) &&
                    actual.isValid() && actual.canReply && eligible(current) && current.scope() == trackedScope &&
                    (!isLocked() || settings.lockMode == 2 && !actual.requiresUnlock)
            }
            if (!eligibleForReply()) {
                machine.replyPrepared(token, HeadReplyAuthorization.EXPIRED, now())
                return
            }
            runCatching {
                actual!!.prepareReply { authorization ->
                    HeadCommunicationHub.onMain {
                        if (!closed) {
                            machine.replyPrepared(token, if (authorization != HeadReplyAuthorization.ALLOWED || eligibleForReply())
                                authorization else HeadReplyAuthorization.EXPIRED, now())
                            refresh()
                        }
                    }
                }
            }.onFailure { machine.replyPrepared(token, HeadReplyAuthorization.UNAVAILABLE, now()) }
        }
        override fun listen(token: String) { voice.listen(token) }
        override fun cancelVoice(token: String) { voice.cancel(token) }
        override fun abandon(target: HeadInteractionMachine.Target) {
            val available = targets.remove(target.id)
            if (!executingTarget.cancel(target.id)) available?.cancelInteraction()
        }
        override fun execute(token: String, target: HeadInteractionMachine.Target, action: HeadInteractionMachine.Action, text: String?) {
            val actual = targets[target.id]
            val current = state()
            if (actual == null || !allowed(actual) || !actual.isValid() || !eligible(current) || current.scope() != trackedScope ||
                (action == HeadInteractionMachine.Action.REPLY && isLocked() && (settings.lockMode != 2 || actual.requiresUnlock))) {
                machine.result(token, HeadInteractionMachine.Result.FAILED)
                return
            }
            executingTarget.track(token, target.id, actual)
            actual.perform(HeadTargetAction.valueOf(action.name), text) { outcome ->
                main.post {
                    executingTarget.completed(token)
                    if (!closed) { machine.result(token, HeadInteractionMachine.Result.valueOf(outcome.name)); refresh() }
                }
            }
        }
        override fun changed(status: String) { this@HeadInteractionCoordinator.status = status }
        override fun feedback(nod: Boolean) { playFeedback(nod) }
    })
    private var tickScheduled = false
    private val tick = object : Runnable {
        override fun run() {
            tickScheduled = false
            if (closed) return
            onBackendState(includeDiagnostics = false)
        }
    }
    // Subscription can synchronously replay a target and refresh, so its timer exists first.
    private val unsubscribe = HeadCommunicationHub.subscribe(::onTarget)
    private val callRecoveryObserver = Observer<HeadCallPermission.RestoreState> { recovery ->
        if (!closed) {
            // Recovery may finish from the support page as well as this coordinator.
            // A newer explicit setup keeps its own in-progress feedback.
            if (recovery.result == true && callPreparations == 0) callSetupStatus = null
            refresh()
        }
    }

    init {
        HeadCallPermission.restoreState.observeForever(callRecoveryObserver)
        settingsChanged()
    }

    fun settingsChanged(userInitiated: Boolean = false) {
        machine.cancel(if (settings.enabled) "等待来电或新通知" else "头部动作已关闭")
        targets.clear()
        val current = state()
        HeadCommunicationHub.setNotificationMonitoring(settings.enabled && settings.notifications && current.ready)
        updatePolicy()
        if (settings.enabled) {
            voice.prepare(bindHost = current.ready)
            HeadGestureNotificationListener.requestReconnect(context)
            if (settings.calls) HeadCommunicationHub.replayRingingCalls()
        } else {
            voice.releaseWarmBinding()
        }
        if (HeadCallRecoveryPolicy.mayRestore(userInitiated, settings.enabled, settings.calls)) {
            HeadCallPermission.restore(context) {}
        }
        refresh()
    }

    /** Only the visible setup action invokes root permission setup. */
    fun prepare() {
        voice.prepare()
        if (settings.calls) {
            callPreparations++
            callSetupStatus = "正在检查通话管理权限"
            HeadCallPermission.prepare(context) { value ->
                callPreparations--
                if (!closed) {
                    if (callPreparations == 0) callSetupStatus = value.reason.takeUnless { value.permissionGranted }
                    refresh()
                }
            }
        }
        HeadGestureNotificationListener.requestReconnect(context)
        refresh()
    }

    /** Called only by an explicit setup button through the authenticated control Binder. */
    fun openScopeManager() {
        scopeSetup.open()
        refresh()
    }

    fun trial(caller: Int, token: String, enabled: Boolean) {
        val wasTrial = machine.phase == HeadInteractionMachine.Phase.TEST
        if (!enabled) {
            if (machine.phase == HeadInteractionMachine.Phase.TEST && caller == trialCaller && token == trialToken)
                machine.cancel("体验已结束")
        } else {
            trialRequestToken = token
            updatePolicy()
            val current = state()
            if (machine.begin(current.scope(), HeadInteractionMachine.Target("trial-$caller-$token",
                    HeadInteractionMachine.Kind.TEST, "", "", "", false, false), now())) {
                trialCaller = caller
                trialToken = token
            }
        }
        if (wasTrial && machine.phase != HeadInteractionMachine.Phase.TEST && settings.enabled && settings.calls)
            HeadCommunicationHub.replayRingingCalls()
        refresh()
    }

    fun onBackendState(includeDiagnostics: Boolean = true) {
        val prevPhase = machine.phase
        val prevStatus = status
        val wasTrial = prevPhase == HeadInteractionMachine.Phase.TEST
        val current = state()
        val old = trackedScope
        if (old != null && (!eligible(current) || current.scope() != old)) machine.cancel("耳机连接或佩戴状态已变化")
        voice.setExpectedOutputAddress(current.address.takeIf { eligible(current) })
        if (settings.enabled) {
            voice.prepare(bindHost = current.ready)
        } else {
            voice.releaseWarmBinding()
        }
        HeadCommunicationHub.setNotificationMonitoring(settings.enabled && settings.notifications && current.ready)
        updatePolicy()
        machine.tick(now())
        if (wasTrial && machine.phase != HeadInteractionMachine.Phase.TEST && settings.enabled && settings.calls)
            HeadCommunicationHub.replayRingingCalls()
        if (includeDiagnostics || prevPhase != machine.phase || prevStatus != status) refresh() else syncTick()
    }

    fun onSample(sample: HeadTrackingSample) {
        if (closed || !machine.active) return
        val current = state()
        val scope = HeadInteractionMachine.Scope(sample.address, sample.sessionId, sample.wearGeneration)
        if (!eligible(current) || current.scope() != scope || trackedScope != scope) { onBackendState(includeDiagnostics = false); return }
        detector.accept(sample, now())?.let {
            machine.gesture(it == HeadGesture.NOD, scope, now())
            refresh()
        }
    }

    private fun onTarget(event: HeadTargetEvent) {
        if (closed) {
            if (event is HeadTargetEvent.Available && event.target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE)
                event.target.cancelInteraction()
            return
        }
        when (event) {
            is HeadTargetEvent.Removed -> {
                machine.removed(event.id)
                targets.remove(event.id)
                // Keep executingTarget: consumption may remove inventory before its result.
                // A later scope cancellation must still reach that exact queued action.
            }
            is HeadTargetEvent.Available -> {
                val target = event.target
                val page = target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE
                fun retirePage() {
                    if (page) {
                        targets.remove(target.id)
                        target.cancelInteraction()
                        HeadCommunicationHub.remove(target.id)
                    }
                }
                if (!settings.enabled || !allowed(target) || page && isLocked()) {
                    retirePage()
                    return
                }
                targets[target.id] = target
                val current = state()
                updatePolicy()
                voice.setExpectedOutputAddress(current.address.takeIf { eligible(current) })
                // Never route private notification speech to the phone speaker or another device.
                val reason = if (target.kind == HeadTargetKind.CALL) voice.readiness() else voice.admissionReason()
                if (reason != null && target.kind != HeadTargetKind.CALL) {
                    status = reason
                    if (page) retirePage() else targets.remove(target.id)
                } else if (!machine.begin(current.scope(), HeadInteractionMachine.Target(target.id,
                    HeadInteractionMachine.Kind.valueOf(target.kind.name), target.sourceLabel,
                    target.title, target.body, target.canReply, target.requiresUnlock, target.replyOrigin, target.simSlot),
                    now(), announceCall = reason == null)) {
                    if (page) retirePage() else targets.remove(target.id)
                }
            }
        }
        syncTick()
    }

    private fun allowed(target: HeadInteractionTarget): Boolean = settings.enabled &&
        if (target.kind == HeadTargetKind.CALL) settings.calls
        else settings.notifications && target.packageName in settings.apps &&
            (target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE || HeadGestureNotificationListener.hasAccess(context))

    private fun isLocked() = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false
    private fun updatePolicy() { machine.updatePolicy(HeadInteractionMachine.Policy(settings.reversed, isLocked(), settings.lockMode)) }
    private fun now() = SystemClock.elapsedRealtime()
    private fun HeadTrackingState.scope() = HeadInteractionMachine.Scope(address, sessionId, wearGeneration)
    private fun eligible(value: HeadTrackingState) = value.ready && value.worn && value.support && !value.peerBusy && value.address.isNotBlank()

    private fun syncTick() {
        if (closed) return
        // Deadlines/privacy need a watchdog only while an interaction owns work. Settings,
        // backend events and visible-page reads refresh idle diagnostics on demand.
        if (!machine.active) {
            main.removeCallbacks(tick)
            tickScheduled = false
        } else if (!tickScheduled) {
            tickScheduled = true
            main.postDelayed(tick, 500)
        }
    }

    private fun refresh() {
        if (closed) return
        syncTick()
        val current = state()
        val pendingCallRestore = HeadCallPermission.hasPendingRestore(context)
        val callRecovery = HeadCallPermission.restoreState.value
        val callPermission = HeadCallPermission.status(context)
        // Telecom can expose a completed grant after the setup callback. A current
        // permission observation ends that old failure without another Root request.
        if (callPreparations == 0 && callPermission.permissionGranted) callSetupStatus = null
        publish(settings.read().apply {
            putString("headset_status", when {
                !current.ready -> "请连接可用的 AirPods 控制会话"
                !current.support -> "当前耳机型号未支持头部动作"
                !current.worn -> "请佩戴耳机"
                current.peerBusy -> "耳机正由其他设备占用"
                else -> "传感器已就绪"
            })
            putString("voice_status", voice.readiness() ?: "原生小爱已就绪")
            putString("notification_status", when {
                !HeadGestureNotificationListener.hasAccess(context) -> "请授予 HyperPods 通知使用权"
                !HeadCommunicationHub.notificationListenerConnected -> "通知权限已开启，等待系统连接"
                else -> "通知监听已连接"
            })
            putString("call_status", if ((!settings.enabled || !settings.calls) && pendingCallRestore)
                context.getString(when {
                    callRecovery?.inProgress == true -> R.string.enhancement_call_restoring
                    callRecovery?.result == false -> R.string.enhancement_call_restore_failed
                    else -> R.string.enhancement_call_restore_pending
                })
            else callSetupStatus ?: callPermission.reason)
            putString("scope_setup_status", when (scopeSetup.status) {
                HeadScopeSetup.Status.IDLE -> ""
                HeadScopeSetup.Status.OPENING -> context.getString(R.string.head_scope_opening)
                HeadScopeSetup.Status.REQUESTED -> context.getString(R.string.head_scope_requested)
                HeadScopeSetup.Status.UNAVAILABLE -> context.getString(R.string.head_scope_unavailable)
                HeadScopeSetup.Status.FAILED -> context.getString(R.string.head_scope_failed)
            })
            putString("adapter_status", HeadCommunicationReadiness.apps(context).joinToString("\n\n") {
                val label = when (it.packageName) { "com.tencent.mm" -> "微信"; "com.tencent.mobileqq" -> "QQ"; else -> "当前短信应用" }
                "$label ${it.installedVersion ?: "未安装"}\n${it.replyReason}\n${it.callReason}"
            })
            putString("interaction_status", status)
            putBoolean("trial", machine.phase == HeadInteractionMachine.Phase.TEST)
            putString("trial_token", trialToken.takeIf { machine.phase == HeadInteractionMachine.Phase.TEST }.orEmpty())
            putString("trial_request_token", trialRequestToken)
        })
    }

    /** A short PCM tone is pinned to the existing matching Bluetooth output; no focus takeover. */
    private fun playFeedback(nod: Boolean) {
        val current = state()
        if (!current.localAudio || current.peerBusy) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val output = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.address.equals(current.address, true) && it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
        } ?: return
        feedbackTrack?.let { runCatching { it.stop(); it.release() } }
        feedbackTrack = null
        val rate = 24_000
        val pcm = ShortArray(rate / 9) { index ->
            val envelope = minOf(index / 150.0, (rate / 9 - index) / 150.0, 1.0)
            (sin(2 * Math.PI * (if (nod) 880 else 440) * index / rate) * 2000 * envelope).toInt().toShort()
        }
        runCatching {
            val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
            feedbackTrack = track
            if (!track.setPreferredDevice(output)) { track.release(); feedbackTrack = null; return }
            track.write(pcm, 0, pcm.size)
            track.play()
            main.postDelayed({ if (feedbackTrack === track) { runCatching { track.stop(); track.release() }; feedbackTrack = null } }, 300)
        }.onFailure {
            feedbackTrack?.let { runCatching { it.release() } }
            feedbackTrack = null
            status = "$status；提示音暂不可用"
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        HeadCallPermission.restoreState.removeObserver(callRecoveryObserver)
        main.removeCallbacks(tick)
        machine.cancel("")
        unsubscribe()
        targets.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        voice.close()
        feedbackTrack?.let { runCatching { it.stop(); it.release() } }
        feedbackTrack = null
    }
}
