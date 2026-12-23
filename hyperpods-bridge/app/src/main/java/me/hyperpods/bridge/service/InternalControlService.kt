package me.hyperpods.bridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.protocol.ModeCycle
import me.hyperpods.bridge.widget.BatterySnapshotStore
import me.hyperpods.bridge.widget.WidgetPresentation
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Same-UID command entry for diagnostics, notification actions and audio return.
 *
 * 命令**执行一次**，仅在执行前的 Binder 就绪检查失败时重绑一次；已尝试的变更不盲目重放。
 * "控制通道刚好在待命"时的聆听模式下发另有协议级重试：
 * 按 [ModeRetryPolicy] 给两次**有界**重试，并保留通知命令的原始会话 token；其它错误绝不重发。
 */
class InternalControlService : Service() {
    private val pending = mutableListOf<Pair<Int, Intent>>()
    private var api: IAirPodsControl? = null
    private var bound = false
    private val handler = Handler(Looper.getMainLooper())
    private var draining = false
    private var rebindPosted = false
    private val bindTimeout = Runnable {
        bindingDeadlinePosted = false
        if (api == null) {
            Log.w(TAG, "control binding timed out; dropping ${pending.size} pending commands")
            noteDroppedNotification()
            pending.clear()
            unbindControl()
            finish(newestStartId)
        }
    }
    /** One binding deadline covers the whole waiting window; a second click must not extend it. */
    private var bindingDeadlinePosted = false
    /** 还在等重试的命令数；>0 时不能 stopSelf，否则 onDestroy 会把 api 断开。 */
    private val activeRetries = AtomicInteger(0)
    private var deferredStopId: Int? = null
    /** 收到过的最新 startId（`stopSelfResult` 只认最新那个）。 */
    private var newestStartId = 0
    /** 已经因"binder 死掉"重放过一次的 startId（只重放一次，避免无限循环）。 */
    private val requeuedOnce = mutableSetOf<Int>()
    /** 新的模式点击让还没发出的重试作废，避免先点的模式把后点的盖掉。 */
    private var noiseGeneration = 0
    /** Foreground-service PendingIntents require this command service to promote itself. */
    private var commandForeground = false
    /** 最近一次命令失败码（0=没有失败）；命令通知要把失败说出来，不能只在日志里（复核 L6）。 */
    private var commandFailureCode = 0
    /** 失败文案至少留 4 秒，再让短命服务收工，否则用户只看到通知闪一下。 */
    private var failureNoticeUntilMs = 0L
    private val failureExpiry = Runnable {
        failureNoticeUntilMs = 0L
        finish(newestStartId)
    }
    private var foregroundStartFailed = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (foregroundStartFailed) return
            handler.removeCallbacks(bindTimeout)
            bindingDeadlinePosted = false
            api = IAirPodsControl.Stub.asInterface(binder)
            if (api == null) {
                onNullBinding(name)
                return
            }
            drain()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            api = null
            // Android retains this registration and reconnects it. Do not leak it by
            // setting bound=false; pending commands hold the service until reconnect/timeout.
            if (pending.isNotEmpty()) awaitBinding()
            finish(newestStartId)
        }
        override fun onNullBinding(name: ComponentName?) {
            api = null
            unbindControl()
            noteDroppedNotification()
            pending.clear()
            finish(newestStartId)
        }
        override fun onBindingDied(name: ComponentName?) {
            api = null
            unbindControl()
            if (pending.isNotEmpty()) postRebind() else finish(newestStartId)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(startId); return START_NOT_STICKY }
        newestStartId = startId
        resetCommandNotice()
        if (foregroundStartFailed) { stopSelf(startId); return START_NOT_STICKY }
        // The component started by startForegroundService must promote itself, before any
        // binding/retry wait. Promoting AirPodsControlService does not satisfy this contract.
        if (intent.getBooleanExtra(EXTRA_REQUIRE_FOREGROUND, false) && !startCommandForeground()) {
            abortAfterForegroundFailure(startId)
            return START_NOT_STICKY
        }
        // A native island can retain its PendingIntent after this process is replaced.
        // Numeric connection/occupancy generations alone do not identify its publisher.
        if (intent.action == PeerIslandPublisher.RETURN_ACTION &&
            !NotificationCommandScope.isCurrentPublisher(
                intent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER))) {
            noteCommandFailure(AirPodsResult.ERR_NOT_READY)
            finish(startId)
            return START_NOT_STICKY
        }
        if (!isWidgetCommandCurrent(intent)) {
            finish(startId)
            return START_NOT_STICKY
        }
        enqueuePending(startId, Intent(intent))
        if (api != null) {
            drain()
        } else if (!bound) {
            rebind()
        } else {
            awaitBinding()
        }
        return START_NOT_STICKY
    }

    /** A short, quiet foreground lifetime; never initializes the lazy protocol backend. */
    private fun startCommandForeground(): Boolean {
        if (commandForeground) return true
        return try {
            val manager = getSystemService(NotificationManager::class.java)
                ?: error("Notification manager unavailable")
            val channelId = AirPodsControlService.FOREGROUND_CHANNEL_ID
            manager.createNotificationChannel(NotificationChannel(
                channelId, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW
            ))
            val notification = Notification.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text_command_pending))
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build()
            ServiceCompat.startForeground(
                this, COMMAND_NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            commandForeground = true
            // A short command succeeding must not erase the main control service's failure.
            true
        } catch (error: Throwable) {
            Log.e(TAG, "command foreground start failed; no command will run", error)
            runCatching {
                getSharedPreferences(ForegroundServiceHealth.PREFS_NAME, MODE_PRIVATE).edit()
                    .putLong(ForegroundServiceHealth.KEY_FAILED_AT, System.currentTimeMillis())
                    .apply()
            }.onFailure { Log.w(TAG, "could not persist command foreground failure", it) }
            false
        }
    }

    private fun abortAfterForegroundFailure(startId: Int) {
        foregroundStartFailed = true
        pending.clear()
        handler.removeCallbacksAndMessages(null)
        rebindPosted = false
        ++noiseGeneration
        activeRetries.set(0)
        deferredStopId = null
        api = null
        unbindControl()
        stopSelf(startId)
    }

    /** 重新绑定控制服务；失败就把队列清掉并收工（没人能执行这些命令了）。 */
    private fun rebind() {
        if (bound) return
        val target = Intent(this, AirPodsControlService::class.java)
        runCatching { startForegroundService(target) }
        bound = runCatching { bindService(target, connection, BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) {
            Log.w(TAG, "control bind failed; dropping ${pending.size} pending commands")
            noteDroppedNotification()
            pending.clear()
            finish(newestStartId)
        } else if (api == null) {
            awaitBinding()
        }
    }

    private fun awaitBinding() {
        if (bindingDeadlinePosted) return
        bindingDeadlinePosted = true
        handler.postDelayed(bindTimeout, BIND_TIMEOUT_MS)
    }

    private fun enqueuePending(startId: Int, intent: Intent) {
        val scope = pendingNotificationModeScope(intent)
        // Only current, single-purpose notification clicks for the same physical session
        // supersede each other. Legacy callers and mixed diagnostic intents retain their work.
        if (scope != null) pending.removeAll { pendingNotificationModeScope(it.second) == scope }
        val target = islandReturnTarget(intent)
        if (target != null) pending.removeAll { islandReturnTarget(it.second) == target }
        pending.add(startId to intent)
    }

    private data class IslandTarget(val address: String, val session: Long, val generation: Long)

    /** Only the publisher's single-purpose action is safe to coalesce. */
    private fun islandReturnTarget(intent: Intent): IslandTarget? {
        if (intent.action != PeerIslandPublisher.RETURN_ACTION ||
            !NotificationCommandScope.isCurrentPublisher(intent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER)) ||
            intent.extras?.keySet()?.any { it !in RETURN_EXTRAS } != false) return null
        val address = intent.getStringExtra("address").orEmpty()
        val session = intent.getLongExtra("session", -1L)
        val generation = intent.getLongExtra("generation", -1L)
        if (address.isBlank() || session <= 0L || generation < 0L) return null
        return IslandTarget(address.uppercase(java.util.Locale.ROOT), session, generation)
    }

    /** BUSY also covers cooldown. Only silence a duplicate backed by the same live return. */
    private fun alreadyReturning(control: IAirPodsControl, intent: Intent): Boolean {
        val target = islandReturnTarget(intent) ?: return false
        return runCatching {
            val snapshot = ControlUiSnapshotCodec.decode(control.uiSnapshot)
            val phase = snapshot.textValues["peer_phase"]
            snapshot.connected && snapshot.sessionId == target.session &&
                snapshot.deviceAddress.equals(target.address, true) &&
                snapshot.textValues["peer_generation"]?.toLongOrNull() == target.generation &&
                (phase == "requesting" || phase == "confirmed")
        }.getOrDefault(false)
    }

    private fun pendingNotificationModeScope(intent: Intent): NotificationCommandScope.Scope? {
        if (intent.action != null || !intent.hasExtra("noise") ||
            resolveNoise(intent) !in NoiseMode.OFF..NoiseMode.ADAPTIVE ||
            intent.hasExtra(EXTRA_WIDGET_SNAPSHOT_MS) || intent.hasExtra("probe_cmd") ||
            intent.hasExtra("request_connect") || intent.hasExtra("in_case_tone") ||
            intent.hasExtra("case_chime")) return null
        val session = intent.getLongExtra(NotificationCommandScope.EXTRA_SESSION, -1)
        val address = intent.getStringExtra(NotificationCommandScope.EXTRA_ADDRESS).orEmpty()
        val publisher = intent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER)
        if (session < 0 || address.isBlank() || !NotificationCommandScope.isCurrentPublisher(publisher)) return null
        return NotificationCommandScope.Scope(session, address.uppercase(java.util.Locale.ROOT), publisher!!)
    }

    private fun unbindControl() {
        handler.removeCallbacks(bindTimeout)
        bindingDeadlinePosted = false
        if (bound) runCatching { unbindService(connection) }
            .onFailure { Log.w(TAG, "control unbind failed", it) }
        bound = false
    }

    private fun postRebind() {
        if (rebindPosted) return
        rebindPosted = true
        handler.post {
            rebindPosted = false
            rebind()
            finish(newestStartId)
        }
    }

    private fun drain() {
        if (draining) return
        draining = true
        try {
            while (pending.isNotEmpty()) {
                val control = api ?: break
                val (startId, intent) = pending.removeAt(0)
                // The launcher may keep old RemoteViews, or binding may cross the expiry time.
                if (!isWidgetCommandCurrent(intent)) {
                    continue
                }
                var holdsService = false
                var commandStarted = false
                runCatching {
                    control.isServiceReady // Same-UID activation, including boot, without media intent.
                    if (intent.action == PeerIslandPublisher.RETURN_ACTION) {
                        commandStarted = true
                        val code = control.returnAudio(intent.getStringExtra("address").orEmpty(),
                            intent.getLongExtra("session", -1), intent.getLongExtra("generation", -1))
                        if (code != AirPodsResult.OK &&
                            !(code == AirPodsResult.ERR_BUSY && alreadyReturning(control, intent))) {
                            noteCommandFailure(code)
                        }
                    }
                    // Explicit connect is the only command allowed to open a recovery window.
                    if (intent.getBooleanExtra("request_connect", false)) {
                        commandStarted = true
                        val connectCode = control.requestConnect()
                        if (connectCode != AirPodsResult.OK) noteCommandFailure(connectCode)
                    }
                    val noise = resolveNoise(intent)
                    if (noise in NoiseMode.OFF..NoiseMode.ADAPTIVE) {
                        commandStarted = true
                        holdsService = applyNoise(control, noise, startId,
                            intent.takeIf { it.hasExtra(EXTRA_WIDGET_SNAPSHOT_MS) || it.hasExtra(NotificationCommandScope.EXTRA_SESSION) })
                    }
                    val toneKey = listOf("in_case_tone", "case_chime").firstOrNull { intent.hasExtra(it) }
                    if (toneKey != null) {
                        commandStarted = true
                        Log.i(TAG, "case tone result=${control.setInCaseToneEnabled(intent.getBooleanExtra(toneKey, true))}")
                    }
                    val probe = intent.getStringExtra("probe_cmd")
                    if (!probe.isNullOrBlank()) {
                        commandStarted = true
                        Log.i(TAG, "probe result=${control.runDiagnosticProbe(probe, intent.getIntExtra("probe_value", 1))}")
                    }
                }.onFailure { t ->
                    Log.w(TAG, "internal command failed", t)
                    if (t is android.os.RemoteException) {
                        api = null
                        unbindControl()
                        // Replay only if readiness failed BEFORE any mutating call. If a setter
                        // threw, delivery is uncertain; repeating the whole Intent can duplicate it.
                        if (!commandStarted && requeuedOnce.add(startId)) {
                            pending.add(0, startId to intent)
                        } else {
                            Log.w(TAG, "internal command dropped after one rebind attempt or uncertain delivery")
                            noteNotificationFailure(intent)
                        }
                        if (pending.isNotEmpty()) postRebind()
                    } else noteNotificationFailure(intent)
                }
                if (holdsService) deferredStopId = startId
            }
        } finally {
            draining = false
            finish(newestStartId)
        }
    }

    /** Only new widget commands carry this extra; notification/legacy callers keep their contract. */
    private fun isWidgetCommandCurrent(intent: Intent): Boolean {
        if (!intent.hasExtra(EXTRA_WIDGET_SNAPSHOT_MS)) return true
        if (!WidgetPresentation.snapshotIsFresh(intent.getLongExtra(EXTRA_WIDGET_SNAPSHOT_MS, 0L))) return false
        val snapshot = BatterySnapshotStore.read(this)
        if (!WidgetPresentation.snapshotIsFresh(snapshot) || !snapshot.connected ||
            !WidgetPresentation.hasSupportedIdentity(snapshot.modelNumber, snapshot.deviceAddress)) return false
        val model = AirPodsModels.of(snapshot.modelNumber)
        if (!model.supportsNoiseMode(snapshot.mode)) return false
        val adaptiveOk = snapshot.supportsAdaptive && model.supports(Capability.ADAPTIVE_AUDIO)
        return intent.getIntExtra("noise", -1) == ModeCycle.next(snapshot.mode, adaptiveOk, snapshot.modelNumber)
    }

    /** `noise` 优先；兼容旧调用方的 `mode`（1..4）。 */
    private fun resolveNoise(intent: Intent): Int {
        if (intent.hasExtra("noise")) return intent.getIntExtra("noise", -1)
        return when (intent.getIntExtra("mode", -1)) {
            1 -> NoiseMode.OFF
            2 -> NoiseMode.NOISE_CANCELLATION
            3 -> NoiseMode.TRANSPARENCY
            4 -> NoiseMode.ADAPTIVE
            else -> -1
        }
    }

    /**
     * 下发一次模式；只有"未连接"才进入有界重试。
     * @return true = 已排重试，调用方要延后 stopSelf（否则会把自己连着的服务断掉）。
     */
    private fun applyNoise(control: IAirPodsControl, noise: Int, startId: Int, widgetIntent: Intent?): Boolean {
        val generation = ++noiseGeneration
        val nonce = UUID.randomUUID().toString()
        val token = if (widgetIntent?.hasExtra(NotificationCommandScope.EXTRA_SESSION) == true)
            NotificationCommandScope.token(widgetIntent.getLongExtra(NotificationCommandScope.EXTRA_SESSION, -1),
                widgetIntent.getStringExtra(NotificationCommandScope.EXTRA_ADDRESS).orEmpty(), nonce,
                widgetIntent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER).orEmpty())
        else nonce
        val first = runCatching { control.setNoiseModeIntent(noise, token, false) }
            .getOrDefault(AirPodsResult.ERR_NOT_READY)
        Log.i(TAG, "noise result=$first")
        if (ModeRetryPolicy.nextDelayMs(0, first) == null) {
            if (first != AirPodsResult.OK) {
                noteCommandFailure(first)
                noteNotificationFailure(widgetIntent)
            }
            return false
        }
        activeRetries.incrementAndGet()
        Log.i(TAG, "noise pending channel; retrying up to ${ModeRetryPolicy.maxAttempts() - 1}x")
        scheduleNoiseRetry(noise, attempt = 0, prior = first, startId = startId, generation = generation,
            token = token, widgetIntent = widgetIntent)
        return true
    }

    private fun scheduleNoiseRetry(noise: Int, attempt: Int, prior: Int, startId: Int, generation: Int,
        token: String, widgetIntent: Intent?) {
        val delay = ModeRetryPolicy.nextDelayMs(attempt, prior) ?: run {
            releaseRetry(startId)
            return
        }
        handler.postDelayed({
            if (generation != noiseGeneration) {
                Log.i(TAG, "noise retry dropped: superseded mode=$noise")
                releaseRetry(startId)
                return@postDelayed
            }
            if (widgetIntent != null && !isWidgetCommandCurrent(widgetIntent)) {
                Log.i(TAG, "noise retry dropped: stale or changed widget state")
                releaseRetry(startId)
                return@postDelayed
            }
            val control = api
            if (control == null) {
                Log.w(TAG, "noise retry dropped: control gone")
                noteNotificationFailure(widgetIntent)
                releaseRetry(startId)
                return@postDelayed
            }
            val code = runCatching { control.setNoiseModeIntent(noise, token, true) }
                .getOrDefault(AirPodsResult.ERR_NOT_READY)
            Log.i(TAG, "noise retry #${attempt + 1} result=$code")
            if (ModeRetryPolicy.nextDelayMs(attempt + 1, code) == null) {
                if (code != AirPodsResult.OK) {
                    noteCommandFailure(code)
                    noteNotificationFailure(widgetIntent)
                }
                if (code == AirPodsResult.ERR_NOT_CONNECTED) {
                    Log.w(TAG, "noise retry exhausted (mode=$noise)")
                }
                releaseRetry(startId)
            } else {
                scheduleNoiseRetry(noise, attempt + 1, code, startId, generation, token, widgetIntent)
            }
        }, delay)
    }

    /** Rejections before the scheduler owns a request cannot appear in its pending/failure state. */
    private fun noteNotificationFailure(intent: Intent?) {
        if (!commandForeground && intent?.hasExtra(NotificationCommandScope.EXTRA_SESSION) == true) {
            android.widget.Toast.makeText(this, R.string.notification_card_command_failed,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun noteDroppedNotification() {
        noteNotificationFailure(pending.lastOrNull { it.second.hasExtra(NotificationCommandScope.EXTRA_SESSION) }?.second)
    }

    private fun releaseRetry(startId: Int) {
        if (activeRetries.decrementAndGet() == 0) {
            val id = deferredStopId ?: startId
            deferredStopId = null
            finish(id)
        }
    }

    /** 新命令进来时清掉上一条的失败文案，通知回到「正在处理」。 */
    private fun resetCommandNotice() {
        handler.removeCallbacks(failureExpiry)
        commandFailureCode = 0
        failureNoticeUntilMs = 0L
        if (commandForeground) showCommandNotification(R.string.notification_text_command_pending)
    }

    /**
     * 命令失败要**看得见**（复核 L6）：更新 44 号通知文案，并至少留 4 秒。
     * 以前失败只有一行 Log，用户只看到通知闪一下消失（或以为操作成功）。
     */
    private fun noteCommandFailure(code: Int) {
        if (code == AirPodsResult.OK) return
        // 没有前台通知就没有地方写失败文案；这种命令路径的失败由主服务通知/状态承担。
        if (!commandForeground) {
            Log.i(TAG, "command failed (no foreground notice): code=$code")
            return
        }
        commandFailureCode = code
        failureNoticeUntilMs = android.os.SystemClock.elapsedRealtime() + FAILURE_NOTICE_MS
        handler.removeCallbacks(failureExpiry)
        handler.post { showCommandNotification(R.string.notification_text_command_failed, code) }
    }

    private fun showCommandNotification(textRes: Int, code: Int = 0) {
        if (!commandForeground) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            // 生产环境走 getString(res, arg)；回归夹具的 ContextWrapper 只有单参版本（可能返回 null），
            // 因此这里必须同时兜 null，否则失败文案会变成空串。
            val text = if (code == 0) getString(textRes) else
                runCatching { getString(textRes, code) }.getOrNull()
                    ?: (getString(textRes) + " (" + code + ")")
            val notification = Notification.Builder(this, AirPodsControlService.FOREGROUND_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(text)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOnlyAlertOnce(true)
                .setOngoing(commandFailureCode == 0)
                .build()
            nm.notify(COMMAND_NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "command notice update failed", it) }
    }

    private fun finish(startId: Int) {
        if (draining || pending.isNotEmpty() || rebindPosted || activeRetries.get() > 0) return
        // 失败文案还不到 4 秒：先别收服务，否则通知随 stopForeground 一起消失。
        if (failureNoticeUntilMs > android.os.SystemClock.elapsedRealtime()) {
            handler.removeCallbacks(failureExpiry)
            handler.postDelayed(failureExpiry, failureNoticeUntilMs - android.os.SystemClock.elapsedRealtime())
            return
        }
        // `stopSelfResult` 只接受**最新**的 startId：重试窗口期间又来了一条命令时传旧 id，
        // 它会返回 false，服务就永远不 stopSelf（BIND_AUTO_CREATE 拉起的前台服务与通知一直挂着）。
        runCatching { stopSelfResult(maxOf(startId, newestStartId)) }
    }

    override fun onDestroy() {
        pending.clear()
        handler.removeCallbacksAndMessages(null)
        rebindPosted = false
        api = null
        unbindControl()
        handler.removeCallbacks(failureExpiry)
        if (commandForeground) {
            // This component owns notification 44, never the main service's 42 or low-battery 43.
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                .onFailure { Log.w(TAG, "command foreground cleanup failed", it) }
            commandForeground = false
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "HyperPods/InternalControl"
        private const val BIND_TIMEOUT_MS = 8_000L
        internal const val EXTRA_REQUIRE_FOREGROUND = "require_foreground"
        internal const val EXTRA_WIDGET_SNAPSHOT_MS = "widget_snapshot_ms"
        private val RETURN_EXTRAS = setOf("address", "session", "generation", EXTRA_REQUIRE_FOREGROUND,
            NotificationCommandScope.EXTRA_PUBLISHER)
        private const val COMMAND_NOTIFICATION_ID = 44
        private const val FAILURE_NOTICE_MS = 4_000L
    }
}
