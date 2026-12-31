package me.hyperpods.bridge.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.PI
import kotlin.math.sin

/**
 * 「查找耳机」寻物音播放器（左右耳独立音量的立体声脉冲蜂鸣）。
 *
 * === 安全契约（[playFindMyTone] 的返回值为唯一入口信号）===
 *  - 返回 false：无法**安全**开始 —— 缺蓝牙权限 / 目标地址非法 / 找不到地址精确匹配的
 *    Bluetooth A2DP·BLE 输出 / track 构建、指路、静音装载失败。此时绝不发声。
 *  - 返回 true：仅表示**已启动受保护播放流程** —— track 已静音装载、正在等待路由确认，
 *    **尚不保证已经出声**；只有实际 routedDevice 命中目标后才会解除静音。
 *
 * === 路由安全不变量 ===
 *  1. 只在 Bluetooth A2DP / BLE 且**地址精确匹配**目标时才允许放声；空地址 / 名字猜测不参与。
 *  2. track 构建后立即 setVolume(0f) 静音装载；复核确认前绝不发声到其它路由。
 *  3. 路由被切走 / 目标断开 / 复核超时 / 蓝牙权限被撤销 -> 立即静音并释放（stop）。绝不用扬声器 fallback。
 *  4. 只调整本 track 的增益，**不改系统媒体音量**；不主动抢占音频焦点、不强制连接耳机。
 *
 * === 生命周期 / 所有权 ===
 *  - 每次播放分配一个新的会话令牌（[FindToneSession]）。**所有异步回调（路由、设备增删、
 *    轮询、超时）都携带「本会话的 track 引用 + 令牌」，并在同一个对象锁内完成
 *    「identity 校验 + 处理」**，因此旧回调不可能落在新会话的 track 上（无 TOCTOU），
 *    旧 coroutine / 旧回调也就无法静音或停止新的 track。
 *  - 释放只有唯一所有者（[stopAllLocked]）：先 setVolume(0f) 立即静音，再摘监听、清引用，
 *    最后对 track 做一次 stop+release，天然避免 double release。
 *  - 本类只负责「安全开始 + 路由守护 + 停止」；界面退出 / 后台 / 断连等时机的 stop 由调用方负责。
 *
 * 注：这里用 MODE_STATIC + 循环播放替代旧实现的「coroutine 反复 write」，从根上消除了
 * 「旧 coroutine 仍在写新 track」这类竞态。装载期与播放期都用短轮询复核「蓝牙权限 + 实际路由」，
 * 任何观察（observe）异常都在锁内被吞掉并转入安全停止，绝不穿透到主线程。
 */
object AudioPlayer {

    private const val SAMPLE_RATE = 44100
    private const val TONE_FREQ_HZ = 2400.0
    private const val FRAMES = (SAMPLE_RATE * 0.24).toInt()
    private const val PEAK = 0.85
    private const val ROUTE_POLL_MS = 60L
    /** 路由确认之后的复核间隔（确认前才需要 60ms 的快节奏）。 */
    private const val CONFIRMED_POLL_MS = 500L
    private const val ROUTE_TIMEOUT_MS = 1500L
    private const val TAG = "HyperPods/FindTone"

    private val handler = Handler(Looper.getMainLooper())
    private val session = FindToneSession()

    // 受管资源：只在持有对象锁（@Synchronized 成员）时读写。
    private var track: AudioTrack? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var audioManager: AudioManager? = null
    private var appContext: Context? = null
    private var preferredDevice: AudioDeviceInfo? = null
    private var targetAddress: String = ""
    private var confirmed: Boolean = false
    private var beforeUnmute: (() -> Boolean)? = null
    private var token: Long = 0L
    /** Same boot clock in both hosts; a delayed old peer start cannot cancel a newer local one. */
    private var startedAtNanos = 0L
    /** Handler time excludes sleep; route observations must keep the original elapsed deadline. */
    private var routeDeadlineMs = 0L
    // 每次播放各自的短轮询 / 超时任务，便于精确摘除，且回调自带 identity。
    private var pollTask: Runnable? = null
    private var timeoutTask: Runnable? = null

    /** 另一个进程（App ↔ 设置注入）停音的动作。它只会让一个正在响的提示音停下，无其它副作用。 */
    private const val ACTION_PEER_STOP = "me.hyperpods.bridge.action.STOP_FIND_TONE"
    private const val EXTRA_PEER_PID = "peer_pid"
    private const val EXTRA_PEER_STARTED_AT = "peer_started_elapsed_ns"

    /** 两个可能同时持有提示音的宿主包名（设置页注入跑在 com.android.settings 里）。 */
    private val peerPackages get() = listOf("com.android.settings", me.hyperpods.bridge.BuildConfig.APPLICATION_ID)

    @Volatile private var peerReceiverRegistered = false

    /** 让另一个进程里正在响的那条音轨停下（自己进程内收到的会按 pid 忽略）。 */
    private fun askPeerToStop(context: Context, startedAt: Long) {
        val app = context.applicationContext
        for (pkg in peerPackages) {
            runCatching {
                app.sendBroadcast(
                    android.content.Intent(ACTION_PEER_STOP)
                        .setPackage(pkg)
                        .putExtra(EXTRA_PEER_PID, android.os.Process.myPid())
                        .putExtra(EXTRA_PEER_STARTED_AT, startedAt)
                )
            }
        }
    }

    /** 注册一次"对方开始播放"的通知接收器（两个进程各注册自己的）。 */
    @Synchronized
    private fun ensurePeerStopReceiver(context: Context) {
        if (peerReceiverRegistered) return
        val app = context.applicationContext
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
                if (intent?.action != ACTION_PEER_STOP) return
                val peerPid = intent.getIntExtra(EXTRA_PEER_PID, -1)
                if (peerPid == android.os.Process.myPid()) return
                stopForPeer(peerPid, intent.getLongExtra(EXTRA_PEER_STARTED_AT, 0L))
            }
        }
        val filter = android.content.IntentFilter(ACTION_PEER_STOP)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
            peerReceiverRegistered = true
        }.onFailure { Log.w(TAG, "could not register the peer-stop receiver", it) }
    }

    @Synchronized
    private fun stopForPeer(peerPid: Int, peerStartedAt: Long) {
        // A missing timestamp preserves the stop contract with an older loaded host.
        if (peerStartedAt > 0L && startedAtNanos > 0L &&
            (peerStartedAt < startedAtNanos ||
                peerStartedAt == startedAtNanos && peerPid < android.os.Process.myPid())) return
        Log.i(TAG, "peer process asked us to stop the find tone")
        stopAllLocked()
    }

    /**
     * 播放寻物音（左右耳独立音量）。
     *
     * @param context 上下文（用于音频服务与权限校验）。
     * @param targetAddress 目标耳机的蓝牙 MAC，必须与系统输出设备**精确匹配**；
     *        不接受的输入：空串 / 空白 / 设备名等非 MAC 字符串。
     * @param leftVolume 左耳音量，取值 [0,1]；NaN / Inf / 越界一律判为非法参数。
     * @param rightVolume 右耳音量，取值 [0,1]。
     * @return false 表示无法安全开始；true 仅表示已启动受保护播放流程（静音装载、等待路由确认）。
     */
    @Synchronized
    fun playFindMyTone(
        context: Context,
        targetAddress: String,
        leftVolume: Float,
        rightVolume: Float
    ): Boolean {
        // 新播放先彻底结束旧会话：旧令牌全部失效、旧 track 立即静音释放（单一所有者）。
        lastFailureReason = null
        stopAllLocked()

        if (!hasBluetoothPermission(context)) {
            Log.w(TAG, "find tone rejected: missing bluetooth connect permission")
            return false
        }
        if (!FindToneRoutePolicy.isValidTargetAddress(targetAddress)) {
            Log.w(TAG, "find tone rejected: invalid target address")
            return false
        }
        if (!FindToneRoutePolicy.isValidVolume(leftVolume) ||
            !FindToneRoutePolicy.isValidVolume(rightVolume)
        ) {
            Log.w(TAG, "find tone rejected: invalid volume L=$leftVolume R=$rightVolume")
            return false
        }
        // 两路增益都是 0：buildBuffer 出来的是一整段全零 PCM —— 路由确认会"成功"、
        // isPlaying 能真 thirty 秒，但一声不响。这种请求按"无法安全开始"处理。
        if (leftVolume <= 0f && rightVolume <= 0f) {
            Log.w(TAG, "find tone rejected: both channels silent")
            return false
        }

        val device = findTargetDevice(context, targetAddress) ?: return false
        val manager = context.getSystemService(AudioManager::class.java) ?: return false
        // A find tone is an audible media effect. Do not start or keep it over a
        // phone/VoIP call, even when the current route still points at these AirPods.
        val communication = CommunicationAudio.active(manager)
        if (communication != false) {
            lastFailureReason = if (communication == true) FAILURE_COMMUNICATION_ACTIVE
                else FAILURE_COMMUNICATION_UNAVAILABLE
            return false
        }

        // 跨进程互斥：`AudioPlayer` 是**进程内**单例，而这一行在两个进程里各有一份
        // （App 页 + 设置进程里的注入页）。两边各点一次「查找」，就会有两路 2400Hz 同时
        // 灌进同一副耳机，而且 App 的 stopAll() 停不掉设置进程那条。起播前先请"对方"停掉。
        val startedAt = SystemClock.elapsedRealtimeNanos()
        ensurePeerStopReceiver(context)

        val player = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(FRAMES * 2 * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } catch (_: Throwable) {
            return false
        }

        // 目标设备必须在 build 之后显式指定；指定失败 = 无法保证路由，安全失败。
        if (!runCatching { player.setPreferredDevice(device) }.getOrDefault(false)) {
            runCatching { player.release() }
            return false
        }

        // 静音装载：确认路由前绝不发声。逐一校验系统调用返回码，失败即安全释放自己。
        val mutedLoaded = try {
            player.setVolume(0f) == AudioTrack.SUCCESS &&
                player.write(
                    buildBuffer(leftVolume, rightVolume), 0, FRAMES * 2, AudioTrack.WRITE_BLOCKING
                ) == FRAMES * 2 &&
                player.setLoopPoints(0, FRAMES, -1) == AudioTrack.SUCCESS
        } catch (_: Throwable) {
            false
        }
        if (!mutedLoaded) {
            runCatching { player.release() }
            return false
        }
        try {
            player.play()
        } catch (_: Throwable) {
            runCatching { player.release() }
            return false
        }

        val myToken = session.begin()

        // 路由监听必须先注册成功，否则安全失败（静音卸载，绝不发声）。
        val listener = AudioRouting.OnRoutingChangedListener { onRouteChanged(player, myToken) }
        if (!runCatching { player.addOnRoutingChangedListener(listener, handler) }.isSuccess) {
            runCatching { player.setVolume(0f) }
            runCatching { player.stop() }
            runCatching { player.release() }
            session.end()
            return false
        }

        // 纳入托管：此后一律由 stopAllLocked 释放（唯一所有者，避免 double release）。
        track = player
        routingListener = listener
        audioManager = manager
        appContext = context.applicationContext
        preferredDevice = device
        this.targetAddress = targetAddress.trim()
        confirmed = false
        token = myToken
        startedAtNanos = startedAt
        routeDeadlineMs = SystemClock.elapsedRealtime() + ROUTE_TIMEOUT_MS

        val pollRunnable = Runnable { onPollTick(player, myToken) }
        val timeoutRunnable = Runnable { onRouteTimeout(player, myToken) }
        pollTask = pollRunnable
        timeoutTask = timeoutRunnable

        return try {
            registerDeviceCallbackLocked(player, myToken)
            // 轮询 / 超时必须真正排上队；否则宁可安全失败，也不留一个“静音但永不停止”的悬挂会话。
            val polled = handler.post(pollRunnable)
            val timed = handler.postDelayed(timeoutRunnable, ROUTE_TIMEOUT_MS)
            if (!polled || !timed) {
                stopAllLocked()
                false
            } else {
                // 只有受保护启动成功才接管对方；构建、指路或静音装载失败不能取消对方的查找。
                askPeerToStop(context, startedAt)
                true
            }
        } catch (_: Throwable) {
            stopAllLocked()
            false
        }
    }

    /** 立即停止并释放；界面退出 / 后台 / 断连等时机应由调用方触发。可重复调用（幂等）。 */
    @Synchronized
    fun stopAll() {
        stopAllLocked()
    }

    /** Start and capture the existing session token atomically for one UI owner's cleanup. */
    @Synchronized
    internal fun playFindMyToneSession(
        context: Context,
        targetAddress: String,
        leftVolume: Float,
        rightVolume: Float,
        beforeUnmute: (() -> Boolean)? = null,
    ): Long? {
        if (!playFindMyTone(context, targetAddress, leftVolume, rightVolume)) return null
        this.beforeUnmute = beforeUnmute
        return session.token
    }

    /** An old or idle UI must not stop a newer session in this process. */
    @Synchronized
    internal fun stopSession(candidate: Long): Boolean {
        if (!session.isActive() || !session.isCurrent(candidate)) return false
        stopAllLocked()
        return true
    }

    @Synchronized
    internal fun isPlayingSession(candidate: Long): Boolean =
        session.isActive() && session.isCurrent(candidate)

    /** Presentation can distinguish muted route preparation from confirmed playback. */
    @Synchronized
    internal fun sessionPhase(candidate: Long): FindToneSession.Phase =
        if (session.isCurrent(candidate)) session.phase else FindToneSession.Phase.IDLE

    /**
     * 是否处于「受保护播放流程」中（自 [playFindMyTone] 返回 true 起，到 [stopAll] 或自动停止为止）。
     * 注意：为 true 只代表流程在跑，并不代表此刻已经出声（可能仍在静音等待路由确认）。
     */
    val isPlaying: Boolean
        get() = isPlayingLocked()

    // ── 原子 identity guard：下面每个回调都在对象锁内「校验 + 处理」，不可分割 ─────────

    /** 路由变化回调（携带旧 track / 旧令牌时会被原子地丢弃）。 */
    @Synchronized
    private fun onRouteChanged(player: AudioTrack, myToken: Long) {
        if (!session.accepts(myToken, track === player)) return
        failClosed { evaluateRoute(observeRoute(preferredDevice, readRoutedDevice(player))) }
    }

    /** 设备新增回调。 */
    @Synchronized
    private fun onDevicesAdded(player: AudioTrack, myToken: Long) {
        if (!session.accepts(myToken, track === player)) return
        failClosed { evaluateRoute(observeRoute(preferredDevice, readRoutedDevice(player))) }
    }

    /** 设备移除回调：目标不在系统输出里 = 断连 -> 立即停止；否则复核（可能被切走）。 */
    @Synchronized
    private fun onDevicesRemoved(player: AudioTrack, myToken: Long, context: Context?, address: String) {
        if (!session.accepts(myToken, track === player)) return
        failClosed {
            if (context == null || findTargetDevice(context, address) == null) {
                stopAllLocked()
            } else {
                evaluateRoute(observeRoute(preferredDevice, readRoutedDevice(player)))
            }
        }
    }

    /** 短轮询：持续复核「蓝牙权限 + 实际路由」，装载期与播放期都生效。 */
    @Synchronized
    private fun onPollTick(player: AudioTrack, myToken: Long) {
        if (!session.accepts(myToken, track === player)) return
        var keepGoing = true
        failClosed {
            val context = appContext
            if (context == null || !hasBluetoothPermission(context)) {
                stopAllLocked()
                keepGoing = false
                return@failClosed
            }
            evaluateRoute(observeRoute(preferredDevice, readRoutedDevice(player)))
        }
        if (keepGoing && session.accepts(myToken, track === player)) {
            // 重新排队失败（looper 正在退出）时不能留下「静音但永不停止」的悬挂会话 -> 安全停止。
            val task = pollTask
            // 确认之后不需要每 60ms 复核一次：30 秒的兜底窗口里那是 ~500 次主线程唤醒。
            // 退避到 500ms 仍然够快发现"路由被切走"，又不至于让主线程陪着转。
            val nextDelay = if (confirmed) CONFIRMED_POLL_MS else ROUTE_POLL_MS
            if (task == null || !handler.postDelayed(task, nextDelay)) {
                stopAllLocked()
            }
        }
    }

    /** 装载期超时：仍未确认命中则安全停止。 */
    @Synchronized
    private fun onRouteTimeout(player: AudioTrack, myToken: Long) {
        if (!session.accepts(myToken, track === player)) return
        failClosed {
            if (!confirmed) {
                // 原先这里只是静默停止：调用方早已拿到 true、UI 处于"播放中"，
                // 一秒半后声音没了却没有任何理由（整个类连一行日志都没有）。
                stopForRouteTimeout()
            }
        }
    }

    /** 最近一次启动/自动停止的失败原因；重新开始会清空，界面可在停止清理后读取。 */
    @Volatile
    var lastFailureReason: String? = null
        private set

    internal const val FAILURE_COMMUNICATION_ACTIVE = "communication active"
    internal const val FAILURE_COMMUNICATION_UNAVAILABLE = "communication state unavailable"

    // ── 内部实现（仅在持有对象锁时调用）────────────────────────────────────────

    @Synchronized
    private fun isPlayingLocked(): Boolean = session.isActive()

    /** 复核实际路由 -> 动作。UNMUTE 前再次校验系统调用返回码。 */
    @Synchronized
    private fun evaluateRoute(actualMatches: Boolean?) {
        val player = track ?: return
        // Every route/device callback can reach UNMUTE before the next safety poll.
        val communication = CommunicationAudio.active(audioManager)
        if (communication != false) {
            lastFailureReason = if (communication == true) FAILURE_COMMUNICATION_ACTIVE
                else FAILURE_COMMUNICATION_UNAVAILABLE
            stopAllLocked()
            return
        }
        if (!confirmed && SystemClock.elapsedRealtime() >= routeDeadlineMs) {
            stopForRouteTimeout()
            return
        }
        when (FindToneRoutePolicy.decideRoute(confirmed, actualMatches)) {
            FindToneRoutePolicy.RouteAction.WAIT -> Unit
            FindToneRoutePolicy.RouteAction.UNMUTE -> {
                // A route callback may beat the UI watchdog after a peer starts a call.
                if (beforeUnmute?.invoke() == false) {
                    stopAllLocked()
                    return
                }
                beforeUnmute = null
                if (!session.markPlaying(token)) return
                if (!setVolumeChecked(player, 1f)) {
                    stopAllLocked()
                    return
                }
                confirmed = true
                timeoutTask?.let { handler.removeCallbacks(it) }
            }
            FindToneRoutePolicy.RouteAction.STOP -> stopAllLocked()
        }
    }

    private fun stopForRouteTimeout() {
        lastFailureReason = "route not confirmed within ${ROUTE_TIMEOUT_MS}ms"
        Log.w(TAG, "find tone stopped: $lastFailureReason")
        stopAllLocked()
    }

    /** 计算「实际路由是否命中目标」；null 表示暂不可知（未路由 / 尚未拿到设备）。 */
    @Synchronized
    private fun observeRoute(expected: AudioDeviceInfo?, actual: AudioDeviceInfo?): Boolean? {
        val want = expected ?: return null
        val got = actual ?: return null
        return FindToneRoutePolicy.routeMatches(got.toDescriptor(), want.toDescriptor())
    }

    @Synchronized
    private fun registerDeviceCallbackLocked(player: AudioTrack, myToken: Long) {
        val manager = audioManager ?: return
        // 回调可能在其它时机执行，先把本会话需要的上下文固化下来，避免读取已被清空的字段。
        val context = appContext
        val address = targetAddress
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                onDevicesAdded(player, myToken)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                onDevicesRemoved(player, myToken, context, address)
            }
        }
        deviceCallback = callback
        manager.registerAudioDeviceCallback(callback, handler)
    }

    /**
     * 释放当前 track 与全部监听。**先 setVolume(0f) 立即静音**，再摘监听、清引用，
     * 最后 stop / release 一次。
     *
     * ⚠ 2026-10-21 修正（审查 service-security-native.md S4-2）：这里原来写着
     * 「返回是否确实结束了一个活动会话（本类内部不使用该返回值）」—— 但函数签名是
     * `private fun stopAllLocked()`，**没有返回类型**（Unit）。KDoc 描述了一个不存在的返回值，
     * 会让下一个想用它做判断的人白写一遍。已删掉那句。
     */
    @Synchronized
    private fun stopAllLocked() {
        pollTask?.let { handler.removeCallbacks(it) }
        pollTask = null
        timeoutTask?.let { handler.removeCallbacks(it) }
        timeoutTask = null

        val player = track
        // 先静音：即便后续摘监听 / stop / release 抛错，此刻也已经无声。
        if (player != null) {
            runCatching { player.setVolume(0f) }
        }

        routingListener?.let { listener ->
            runCatching { player?.removeOnRoutingChangedListener(listener) }
        }
        routingListener = null

        deviceCallback?.let { callback ->
            runCatching { audioManager?.unregisterAudioDeviceCallback(callback) }
        }
        deviceCallback = null

        // 先清引用再释放：此后任何旧回调都会因 track==null / 令牌失效而被丢弃。
        track = null
        beforeUnmute = null
        audioManager = null
        appContext = null
        preferredDevice = null
        targetAddress = ""
        confirmed = false
        startedAtNanos = 0L
        routeDeadlineMs = 0L
        session.end()

        if (player != null) {
            runCatching { player.stop() }
            runCatching { player.release() }
        }
    }

    /** 在系统输出设备中查找地址匹配的 A2DP / BLE 目标；无权限 / 无设备返回 null。 */
    private fun findTargetDevice(context: Context, address: String): AudioDeviceInfo? {
        val manager = context.getSystemService(AudioManager::class.java) ?: return null
        val outputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrNull() ?: return null
        val pairs = outputs.map { it to it.toDescriptor() }
        val picked = FindToneRoutePolicy.selectTarget(pairs.map { it.second }, address) ?: run {
            val summary = pairs.joinToString(",") { "${it.first.type}:${it.second.address.orEmpty().takeLast(5)}" }
            Log.w(TAG, "find tone rejected: target A2DP/BLE output missing (available=$summary)")
            return null
        }
        return pairs.firstOrNull { it.second.id == picked.id && it.second.type == picked.type }?.first
    }

    /** 读取 / 匹配设备地址需要 BLUETOOTH_CONNECT（S 以下用旧的 BLUETOOTH）。 */
    private fun hasBluetoothPermission(context: Context): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_CONNECT
        } else {
            Manifest.permission.BLUETOOTH
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    /** 读取实际路由；track 已释放 / 系统异常时返回 null（不抛出）。 */
    private fun readRoutedDevice(player: AudioTrack): AudioDeviceInfo? =
        runCatching { player.routedDevice }.getOrNull()

    /** 设置 track 增益并校验返回码（AudioTrack.SUCCESS）。 */
    private fun setVolumeChecked(player: AudioTrack, gain: Float): Boolean =
        runCatching { player.setVolume(gain) == AudioTrack.SUCCESS }.getOrDefault(false)

    /** 观察/复核回调里的任何异常都不允许穿透到主线程：一律转入安全停止。 */
    private inline fun failClosed(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            stopAllLocked()
        }
    }

    private fun AudioDeviceInfo.toDescriptor(): FindToneRoutePolicy.OutputDevice =
        FindToneRoutePolicy.OutputDevice(
            type = outputTypeOf(type),
            address = runCatching { address }.getOrNull(),
            id = id
        )

    private fun outputTypeOf(androidType: Int): FindToneRoutePolicy.OutputType = when (androidType) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> FindToneRoutePolicy.OutputType.BLUETOOTH_A2DP
        AudioDeviceInfo.TYPE_BLE_HEADSET -> FindToneRoutePolicy.OutputType.BLE_HEADSET
        else -> FindToneRoutePolicy.OutputType.OTHER
    }

    /** 生成带平滑包络的立体声 PCM；左右声道分别按各自音量缩放（音量仅作 track 内增益）。 */
    private fun buildBuffer(leftVolume: Float, rightVolume: Float): ShortArray {
        val left = FindToneRoutePolicy.clampVolume(leftVolume)
        val right = FindToneRoutePolicy.clampVolume(rightVolume)
        val buffer = ShortArray(FRAMES * 2)
        for (i in 0 until FRAMES) {
            val envelope = when {
                i < 220 -> i / 220.0
                i > FRAMES - 220 -> (FRAMES - i) / 220.0
                else -> 1.0
            }
            val sample = sin(2.0 * PI * TONE_FREQ_HZ * i / SAMPLE_RATE) * 32767 * PEAK * envelope
            buffer[i * 2] = (sample * left).toInt().toShort()
            buffer[i * 2 + 1] = (sample * right).toInt().toShort()
        }
        return buffer
    }
}
