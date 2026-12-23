package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.EarMediaReply
import me.hyperpods.bridge.protocol.PeerAudioBridge
import me.hyperpods.bridge.utils.CommunicationAudio
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/** Privileged Bluetooth-host observer. One controller, one pause, one revocable resume. */
internal object PeerMediaSessionBridge {
    private val main = Handler(Looper.getMainLooper())
    private var installed = false
    private var profile: BluetoothProfile? = null
    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null
    private var token: String? = null
    private var support: DeviceSupportRegistry.Lease? = null
    private var paused = false
    private var keyObserver: Any? = null
    private var sessions: MediaSessionManager? = null
    private var audio: AudioManager? = null
    private var lastMediaKeyAt = 0L
    private val revoked = mutableMapOf<String, Long>()
    private const val PAUSE_SETTLE_MS = 200L
    private const val MAX_PAUSE_CORRECTIONS = 3
    private const val MAX_PAUSE_ADVANCE_MS = 200L
    private const val POSITION_TOLERANCE_MS = 2L
    // Binder delivery and the first callback's route/session reads can lag the player clock.
    private const val PAUSE_DELIVERY_MS = 50L
    private class EarInterruption(val token: String, val support: DeviceSupportRegistry.Lease,
        val controller: MediaController, val routeEpoch: Long, var reply: ResultReceiver?,
        var observer: MediaController.Callback? = null) {
        val requestedAt = SystemClock.elapsedRealtime()
        private var lastPause: PlaybackState? = null
        private var confirmedAt = 0L
        private var confirmedPosition = 0L
        private var corrections = 0
        val paused get() = lastPause != null

        fun confirm(state: PlaybackState, now: Long) {
            lastPause = state
            confirmedAt = now
            confirmedPosition = state.position
        }

        // The player may publish several PAUSED samples as its fade settles. Only
        // the step baseline moves; neither the deadline nor the distance budget resets.
        fun consumeCorrection(next: PlaybackState, now: Long): Boolean {
            val previous = lastPause ?: return false
            if (corrections >= MAX_PAUSE_CORRECTIONS || now - confirmedAt !in 0..PAUSE_SETTLE_MS ||
                now - next.lastPositionUpdateTime !in 0..PAUSE_DELIVERY_MS) return false
            if (corrections == 0 && previous.lastPositionUpdateTime !in requestedAt..confirmedAt) return false
            if (previous.playbackSpeed != 1f || next.playbackSpeed != 1f || previous.actions != next.actions ||
                previous.activeQueueItemId != next.activeQueueItemId || previous.bufferedPosition != next.bufferedPosition ||
                previous.errorMessage != null || next.errorMessage != null) return false

            val dt = next.lastPositionUpdateTime - previous.lastPositionUpdateTime
            val dp = next.position - previous.position
            if (dt !in 1..PAUSE_SETTLE_MS || confirmedPosition < 0 || dp !in 0..(dt + POSITION_TOLERANCE_MS) ||
                next.position - confirmedPosition !in 0..MAX_PAUSE_ADVANCE_MS) return false
            lastPause = next
            corrections++
            return true
        }
    }

    private fun traceEar(event: String, reason: String) {
        if (BuildConfig.DEBUG) Log.i("HyperPods/PeerMedia", "ear=$event reason=$reason build=${FeatureUiInjector.BUILD_MARK}")
    }
    private var ear: EarInterruption? = null
    private data class EarRevocation(val at: Long, val reason: String)
    private val earRevoked = mutableMapOf<String, EarRevocation>()
    private val outputEpoch = java.util.concurrent.atomic.AtomicLong()
    private val earBoundaryAt = java.util.concurrent.atomic.AtomicLong()
    private var earPlayer: MediaController? = null
    private var earPlayerPlaying = false
    private val earPlayerChanges = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            earPlayerPlaying = state?.state == PlaybackState.STATE_PLAYING
            noteEarBoundary()
        }
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = noteEarBoundary()
        override fun onSessionDestroyed() {
            earPlayerPlaying = false
            noteEarBoundary()
            observeEarPlayer()
        }
    }

    @Volatile private var modeObserverRegistered = false
    @Volatile private var keySessionObserverRegistered = false
    private val mediaKeyEventSessionMethod: java.lang.reflect.Method? by lazy {
        runCatching { MediaSessionManager::class.java.getMethod("getMediaKeyEventSession") }.getOrNull()
    }

    /** A registered receiver alone does not establish exact route/resume capability. */
    val runtimeReady: Boolean get() = installed && sessions != null && audio != null && keyObserver != null &&
        runCatching {
            val current = profile ?: return@runCatching false
            current.javaClass.getMethod("getActiveDevice").invoke(current)
            true
        }.getOrDefault(false)
    /** Earlier platforms lack the addressed-session listener required to revoke a saved ear pause. */
    val earPlaybackReady: Boolean get() = Build.VERSION.SDK_INT >= 33 && runtimeReady

    fun install(context: Context) {
        if (installed || context.packageName != PeerAudioBridge.HOST) return
        val ctx = context.applicationContext
        DeviceSupport.install(ctx)
        DeviceSupport.onChanged {
            if (!DeviceSupport.isCurrentEnhanced(support)) cancel()
            if (!DeviceSupport.isCurrentIdentity(ear?.support)) cancelEar("identity")
            observeEarPlayer()
        }
        sessions = ctx.getSystemService(MediaSessionManager::class.java)
        audio = ctx.getSystemService(AudioManager::class.java)
        runCatching {
            val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
            adapter?.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(kind: Int, proxy: BluetoothProfile) {
                    profile = proxy
                    BluetoothA2dpBridge.notifyRuntimeCapabilitiesChanged()
                }
                override fun onServiceDisconnected(kind: Int) {
                    noteEarBoundary()
                    profile = null; cancel(); cancelEar("profile_lost")
                    BluetoothA2dpBridge.notifyRuntimeCapabilitiesChanged()
                }
            }, BluetoothProfile.A2DP)
            sessions?.addOnActiveSessionsChangedListener({ controllers ->
                observeEarPlayer()
                controller?.let { current ->
                    if (controllers?.none { it.sessionToken == current.sessionToken } != false ||
                        addressed()?.sessionToken != current.sessionToken) cancel()
                }
                ear?.controller?.let { current ->
                    if (controllers?.none { it.sessionToken == current.sessionToken } != false ||
                        addressed()?.sessionToken != current.sessionToken) cancelEar("session_lost")
                }
            }, null, main)
            if (Build.VERSION.SDK_INT >= 33) {
                sessions?.addOnMediaKeyEventSessionChangedListener(Executor { main.post(it) }) { _, session ->
                    noteEarBoundary()
                    observeEarPlayer()
                    if (controller != null && controller?.sessionToken != session) cancel()
                    if (ear != null && ear?.controller?.sessionToken != session) cancelEar("addressed_changed")
                }
                keySessionObserverRegistered = sessions != null
            }
            // A second PAUSE can leave PlaybackState unchanged. Observe dispatched media keys too.
            val type = Class.forName("android.media.session.MediaSessionManager\$OnMediaKeyEventDispatchedListener")
            keyObserver = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
                HostProxies.objectMethod(proxy, method, args).let {
                    if (it !== HostProxies.UNHANDLED) return@newProxyInstance it
                }
                val event = args?.filterIsInstance<KeyEvent>()?.firstOrNull()
                event?.let(::onMediaKey)
                null
            }
            sessions?.javaClass?.getMethod("addOnMediaKeyEventDispatchedListener", Executor::class.java, type)
                ?.invoke(sessions, Executor { main.post(it) }, keyObserver)
            if (Build.VERSION.SDK_INT >= 31) {
                audio?.addOnModeChangedListener(Executor { main.post(it) }) { mode ->
                    // A short call can end before this queued edge runs; it still revokes the old pause.
                    if (callMode(mode)) { noteEarBoundary(); cancel(); cancelEar("call") }
                }
                modeObserverRegistered = audio != null
            }
        }.onFailure { keyObserver = null; Log.w("HyperPods/PeerMedia", "precise resume unavailable", it) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val value = intent.getStringExtra("token") ?: return
                val address = intent.getStringExtra("address") ?: return
                val command = intent.getStringExtra("command")
                val earCommand = command in setOf("ear_pause", "ear_resume", "ear_cancel")
                @Suppress("DEPRECATION") val reply = intent.getParcelableExtra<ResultReceiver>("reply")
                fun rejectEar(reason: String) {
                    if (!earCommand) return
                    traceEar("reject", reason)
                    if (command != "ear_cancel") EarMediaReply.send(reply, reason)
                }
                val lease = if (earCommand) DeviceSupport.identityLease(address) else DeviceSupport.lease(address)
                if (lease == null) return rejectEar("no_lease")
                if (earCommand) {
                    if (intent.getLongExtra("support_publisher", -1) != lease.publisher ||
                        intent.getLongExtra("support_session", -1) != lease.session) return rejectEar("stale_lease")
                } else if (!DeviceSupport.matches(intent, lease)) return
                val age = android.os.SystemClock.elapsedRealtime() - intent.getLongExtra("sent", 0)
                if (age !in 0..2_500) return rejectEar("expired_command")
                // Route inspection is also used by Find Earbuds; cancellation always works.
                when (command) {
                    "route" -> reply?.send(if (activeAddress().equals(address, true)) 1 else 0, null)
                    "pause" -> reply?.send(if (activeAddress().equals(address, true) && pause(value, intent.getLongExtra("sent", 0), lease)) 1 else 0, null)
                    // A valid cancel can arrive before its delayed pause establishes support.
                    "cancel" -> revoke(value)
                    "resume" -> if (support == lease) resume(value)
                    "ear_pause" -> pauseEar(value, intent.getLongExtra("sent", 0), lease, reply)
                    "ear_cancel" -> revokeEar(value)
                    "ear_resume" -> {
                        val reason = when {
                            ear == null -> "no_pause"
                            ear?.support != lease -> "different_lease"
                            else -> resumeEar(value)
                        }
                        if (reason != null) traceEar("reject", reason)
                        // Keep the earlier cancellation distinct from the synchronous refusal.
                        EarMediaReply.send(reply, reason, if (reason == "no_pause") earRevoked[value]?.reason else null)
                    }
                }
            }
        }
        // The protected platform event also catches a change away and back between commands.
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                noteOutputSelection()
            }
        }, IntentFilter("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"))
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, IntentFilter(PeerAudioBridge.ACTION),
                ModuleContract.A2DP_CONTROL_PERMISSION, main, Context.RECEIVER_EXPORTED)
        } else {
            // Receiver export flags were added in API 33; signature permission still protects this branch.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, IntentFilter(PeerAudioBridge.ACTION),
                ModuleContract.A2DP_CONTROL_PERMISSION, main)
        }
        installed = true
        observeEarPlayer()
        BluetoothA2dpBridge.notifyRuntimeCapabilitiesChanged()
    }

    private fun activeAddress(): String? = runCatching {
        val p = profile ?: return null
        (p.javaClass.getMethod("getActiveDevice").invoke(p) as? BluetoothDevice)?.address
    }.getOrNull()

    private fun onMediaKey(event: KeyEvent) {
        // The dispatched-media-key listener also covers headset hooks and seek keys.
        if (event.action == KeyEvent.ACTION_DOWN) {
            lastMediaKeyAt = android.os.SystemClock.elapsedRealtime()
            noteEarBoundary()
            cancel()
            cancelEar("media_key")
        }
    }

    private fun callMode(mode: Int) = CommunicationAudio.activeMode(mode) != false
    private fun inCall() = CommunicationAudio.active(audio) != false

    /** The media-key target is independent of active-session ordering (e.g. Cast before local). */
    private fun addressed(): MediaController? = runCatching {
        val manager = sessions ?: return null
        val addressedToken = mediaKeyEventSessionMethod?.invoke(manager)
            ?: manager.javaClass.getMethod("getMediaKeyEventSession").invoke(manager)
        manager.getActiveSessions(null).singleOrNull { it.sessionToken == addressedToken }
    }.getOrNull()

    private fun pause(value: String, sent: Long, lease: DeviceSupportRegistry.Lease): Boolean {
        if (!DeviceSupport.isCurrent(lease)) return false
        if (inCall()) { noteEarBoundary(); revoke(value); cancel(); cancelEar("call"); return false }
        pruneRevoked()
        if (value in revoked) return false
        if (token == value) return support == lease
        cancel()
        if (audio?.isMusicActive != true || lastMediaKeyAt > sent) return false
        val selected = addressed() ?: return false
        val playback = selected.playbackState ?: return false
        if (selected.playbackInfo?.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL ||
            playback.state != PlaybackState.STATE_PLAYING || playback.lastPositionUpdateTime > sent) return false
        cancelEar("peer_pause")
        if (keyObserver == null) {
            // Same transaction, no delayed App fallback and no permission to resume.
            runCatching { selected.transportControls.pause() }
            return false
        }
        token = value; controller = selected; support = lease
        val observer = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (token != value) return
                if (!paused && state?.state == PlaybackState.STATE_PAUSED) paused = true
                else cancel() // includes another PAUSE, play, stop, error, or an unknown state
            }
            override fun onSessionDestroyed() = cancel()
            override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = cancel()
            override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) {
                if (token == value && info.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL) cancel()
            }
        }
        callback = observer
        return try {
            selected.registerCallback(observer, main)
            selected.transportControls.pause()
            main.postDelayed({ if (token == value && !paused) cancel() }, 1_500)
            monitor(value)
            true
        } catch (_: RuntimeException) { cancel(); false }
    }

    private fun monitor(value: String) {
        val delayMs = if (installed && Build.VERSION.SDK_INT >= 33 &&
            modeObserverRegistered && keySessionObserverRegistered) {
            // All live call/session/route/lease transitions are event-driven on API 33+;
            // wake only at the support lease boundary instead of polling every 500ms.
            DeviceSupport.remainingMs().coerceAtLeast(1L)
        } else 500L
        main.postDelayed({
            if (token == value) {
                if (!DeviceSupport.isCurrentEnhanced(support) || inCall() || addressed()?.sessionToken != controller?.sessionToken ||
                    controller?.playbackInfo?.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL)
                    cancel() else monitor(value)
            }
        }, delayMs)
    }

    private fun resume(value: String) {
        if (token != value) { revoke(value); return }
        val selected = controller ?: return
        val valid = DeviceSupport.isCurrent(support) && activeAddress().equals(support?.address, true) && paused && !inCall() && selected.playbackState?.state == PlaybackState.STATE_PAUSED &&
            selected.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL &&
            addressed()?.sessionToken == selected.sessionToken
        cancel() // consume before dispatch; duplicate commands cannot play twice
        if (valid) runCatching { selected.transportControls.play() }
    }

    private fun cancel() {
        token?.let { revoked[it] = android.os.SystemClock.elapsedRealtime() }
        pruneRevoked()
        callback?.let { cb -> runCatching { controller?.unregisterCallback(cb) } }
        token = null; controller = null; callback = null; paused = false; support = null
    }

    private fun revoke(value: String) {
        revoked[value] = android.os.SystemClock.elapsedRealtime()
        if (token == value) cancel() else pruneRevoked()
    }

    private fun pruneRevoked() {
        val cutoff = android.os.SystemClock.elapsedRealtime() - 2_500
        revoked.entries.removeAll { it.value < cutoff }
    }

    /** Invoked at the user's selector boundary, before a queued platform event can be lost. */
    fun noteOutputSelection() {
        noteEarBoundary()
        val changed = outputEpoch.incrementAndGet()
        main.post { if (ear?.routeEpoch != changed) cancelEar("output_selection") }
    }

    /** A delayed pause cannot cross a choice/call edge that occurred before a token existed. */
    private fun noteEarBoundary() {
        val now = android.os.SystemClock.elapsedRealtime()
        earBoundaryAt.updateAndGet { maxOf(it, now) }
    }

    // Main thread, one addressed player while a verified headset is present. A real
    // playback push (including a restart within the same session) fences delayed requests.
    private fun observeEarPlayer() {
        val next = if (Build.VERSION.SDK_INT >= 33 && DeviceSupport.identityLease() != null) addressed() else null
        if (earPlayer?.sessionToken == next?.sessionToken) return
        earPlayer?.let { runCatching { it.unregisterCallback(earPlayerChanges) } }
        earPlayer = null
        earPlayerPlaying = false
        if (next != null) {
            try {
                next.registerCallback(earPlayerChanges, main)
                earPlayer = next
                earPlayerPlaying = next.playbackState?.state == PlaybackState.STATE_PLAYING
                noteEarBoundary()
            } catch (failure: RuntimeException) {
                Log.w("HyperPods/PeerMedia", "ear player observation unavailable", failure)
            }
        }
    }

    private fun playingAtEarRequest(selected: MediaController, sent: Long): Boolean {
        val readStart = SystemClock.elapsedRealtime()
        val playback = selected.playbackState ?: return false
        if (playback.state != PlaybackState.STATE_PLAYING) return false
        if (playback.lastPositionUpdateTime <= sent) return true
        // MediaSessionRecord.getStateWithUpdatedPosition projects PLAYING to the time
        // of the Binder read. Only accept that projection for the same watched session
        // with no intervening event. A timestamp between send and read is still stale.
        return earPlayerPlaying && playback.lastPositionUpdateTime in readStart..SystemClock.elapsedRealtime() &&
            earPlayer?.sessionToken == selected.sessionToken && earBoundaryAt.get() < sent
    }

    /** Free purpose: identity + exact local player + exact active AirPods; never selects output. */
    private fun pauseEar(value: String, sent: Long, lease: DeviceSupportRegistry.Lease, reply: ResultReceiver?) {
        fun reject(reason: String) {
            traceEar("pause_rejected", reason)
            EarMediaReply.send(reply, reason)
        }
        pruneEarRevoked()
        if (inCall()) { noteEarBoundary(); cancel(); cancelEar("call"); return reject("call") }
        if (!DeviceSupport.isCurrentIdentity(lease)) return reject("identity")
        if (value in earRevoked) return reject("revoked")
        if (!earPlaybackReady) return reject("not_ready")
        if (audio?.isMusicActive != true) return reject("inactive")
        if (lastMediaKeyAt > sent) return reject("media_key")
        if (earBoundaryAt.get() > 0 && earBoundaryAt.get() >= sent) return reject("newer_event")
        if (!activeAddress().equals(lease.address, true)) return reject("a2dp")
        if (ear?.token == value) {
            if (ear?.paused == true && ear?.support == lease) EarMediaReply.send(reply) else reject("duplicate_pause")
            return
        }
        val selected = addressed() ?: return reject("no_addressed_session")
        if (selected.playbackInfo?.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL) return reject("not_local")
        if (!playingAtEarRequest(selected, sent)) return reject("not_playing_at_request")
        cancelEar("replaced")
        cancel() // A new interruption cannot borrow an earlier peer resume permission.
        val current = EarInterruption(value, lease, selected, outputEpoch.get(), reply)
        val observer = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (ear !== current) return
                val receivedAt = SystemClock.elapsedRealtime()
                if (state?.state != PlaybackState.STATE_PAUSED) return cancelEar("state_changed")
                earInvalidReason(current)?.let { return cancelEar(it) }
                if (current.paused) {
                    if (!current.consumeCorrection(state, receivedAt)) return cancelEar("repeat_pause")
                    return traceEar("pause", "position_correction")
                }
                current.confirm(state, receivedAt)
                val receipt = current.reply
                current.reply = null
                EarMediaReply.send(receipt)
                traceEar("pause", "confirmed")
            }
            override fun onSessionDestroyed() { if (ear === current) cancelEar("session_destroyed") }
            override fun onMetadataChanged(metadata: android.media.MediaMetadata?) { if (ear === current) cancelEar("metadata") }
            override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) {
                if (ear === current && info.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL) cancelEar("not_local")
            }
        }
        current.observer = observer
        ear = current
        try {
            selected.registerCallback(observer, main)
            // Recheck the immediate selector epoch after callback registration.
            earInvalidReason(current)?.let { return cancelEar(it) }
            selected.transportControls.pause()
            main.postDelayed({ if (ear === current && !current.paused) cancelEar("pause_timeout") }, 1_500)
        } catch (_: RuntimeException) { cancelEar("pause_failed") }
    }

    private fun earInvalidReason(value: EarInterruption): String? = when {
        !DeviceSupport.isCurrentIdentity(value.support) -> "identity"
        value.routeEpoch != outputEpoch.get() -> "output_selection"
        inCall() -> "call"
        !activeAddress().equals(value.support.address, true) -> "a2dp"
        addressed()?.sessionToken != value.controller.sessionToken -> "addressed_changed"
        value.controller.playbackInfo?.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL -> "not_local"
        else -> null
    }

    /** Null only when the exact controller accepted the play dispatch. */
    private fun resumeEar(value: String): String? {
        val current = ear
        if (current == null || current.token != value) { revokeEar(value); return "wrong_token" }
        val reason = if (!current.paused) "unconfirmed" else earInvalidReason(current)
            ?: if (current.controller.playbackState?.state != PlaybackState.STATE_PAUSED) "not_paused" else null
        cancelEar(reason ?: "consumed")
        if (reason != null) return reason
        val sent = runCatching { current.controller.transportControls.play() }.isSuccess
        traceEar("resume", if (sent) "play_dispatched" else "play_failed")
        return if (sent) null else "play_failed"
    }

    private fun cancelEar(reason: String) {
        val current = ear ?: return
        traceEar("end", reason)
        ear = null
        earRevoked[current.token] = EarRevocation(SystemClock.elapsedRealtime(), reason)
        pruneEarRevoked()
        current.observer?.let { runCatching { current.controller.unregisterCallback(it) } }
        val reply = current.reply
        current.reply = null
        EarMediaReply.send(reply, reason)
    }

    private fun revokeEar(value: String) {
        earRevoked[value] = EarRevocation(SystemClock.elapsedRealtime(), "app_cancel")
        if (ear?.token == value) cancelEar("app_cancel") else pruneEarRevoked()
    }

    private fun pruneEarRevoked() {
        val cutoff = android.os.SystemClock.elapsedRealtime() - 2_500
        earRevoked.entries.removeAll { it.value.at < cutoff }
    }
}
