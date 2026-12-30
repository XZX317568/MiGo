package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.media.AudioManager
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.protocol.ProfileCommand
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.ProfileCommandPolicy
import me.hyperpods.bridge.protocol.ProfileCommandQueue
import me.hyperpods.bridge.protocol.AudioReturnRouteChannel
import me.hyperpods.bridge.protocol.AudioReturnRouteCommand

/**
 * Runs **inside** com.android.bluetooth / com.xiaomi.bluetooth (privileged) so
 * setConnectionPolicy / connect / disconnect actually work.
 *
 * App process lacks BLUETOOTH_PRIVILEGED — A2DP and especially **HFP** policy from the
 * app alone often fails silently → HyperOS 「已连接但无手机信号」.
 *
 * Broadcasts:
 * - [ACTION] A2DP multipoint yield/takeover
 * - [ACTION_HFP] keep HEADSET allowed + connected (phone signal)
 */
object BluetoothA2dpBridge {

    private const val TAG = "HyperPods/A2dpBridge"

    const val ACTION = "me.hyperpods.bridge.action.A2DP_POLICY"
    const val ACTION_HFP = "me.hyperpods.bridge.action.HFP_POLICY"

    /**
     * 这两条桥广播的**签名级权限**（OI-K8）。发送方必须持有它、接收方注册时必须要求它，
     * 由 OS 按签名校验 —— 见 manifest 里的声明与注释。
     */
    const val PERMISSION = ModuleContract.A2DP_CONTROL_PERMISSION
    const val EXTRA_ADDRESS = "address"
    const val EXTRA_POLICY = "policy" // 0=forbidden, 100=allowed
    const val EXTRA_DISCONNECT = "disconnect"
    const val EXTRA_CONNECT = "connect"

    /**
     * OI-C12：告诉蓝牙侧的 watchdog "音频在对端（iPad 等）手里"。
     *
     * 为什么需要：实测（2026-10-06）"一进设置页就把 iPad 的音频抢过来"，最终拿下音频的是
     * **A2DP connect**（耳机规则是"最后发声的设备赢"）。把 `connectAudio` 掐掉后仍会抢，
     * 因为**蓝牙侧 watchdog 自己会把掉线的 A2DP 重连回来**。所以这个开关让 watchdog 在
     * 对端占用或双连待机时不主动重拨。保留已连接的 HFP，系统来电和用户操作不受限。
     */
    const val EXTRA_PEER_HOLDS_AUDIO = "peer_holds_audio"
    const val EXTRA_PASSIVE_CONTROL = "passive_control"
    const val EXTRA_SHARED_IDLE = "shared_idle"
    // An idle second host has no AUDIO_SOURCE. Paging even just HEADSET can
    // re-establish the entire Bluetooth link while the tablet is connecting.
    @Volatile private var sharedIdleAtMs = 0L
    /**
     * 「控制通道被动」的最后确认时刻（uptime）；0 = 不是被动。
     * 与 [peerHoldsAudioAtMs] 共用 [PEER_AUDIO_TTL_MS]。以前这是一枚没有过期的布尔，
     * App 被冻结后再也不刷新，看门狗就会永远不重连 A2DP。
     */
    @Volatile private var passiveControlAtMs = 0L

    /** System broadcasts used by the in-process profile watchdog. */
    private const val ACTION_A2DP_STATE = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
    private const val ACTION_HFP_STATE = "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED"
    private const val ACTION_A2DP_PLAYING = "android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED"
    private const val ACTION_ACL_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED"
    private const val ACTION_ACL_DISCONNECTED = "android.bluetooth.device.action.ACL_DISCONNECTED"
    private const val ACTION_ACL_DISCONNECT_REQ = "android.bluetooth.device.action.ACL_DISCONNECT_REQUESTED"
    private const val EXTRA_DEVICE = "android.bluetooth.device.extra.DEVICE"
    private const val EXTRA_STATE = "android.bluetooth.profile.extra.STATE"

    /**
     * Retry schedule for the watchdog.
     *
     * The first attempt fires almost immediately: measured on the real device, an ACL
     * drop at 02:04:09.140 was answered 595ms later (113ms broadcast + a 400ms delay we
     * added ourselves) and the page alone then took another 1.05s, so every millisecond
     * of self-inflicted delay is audible. Retries stay coarse because the peer needs a
     * moment to hand the link over to the other bud.
     */
    private val reconnectDelaysMs = longArrayOf(100L, 700L, 1500L, 2500L)
    /** After a disconnect the app itself asked for, stay quiet for a while. */
    private const val SUPPRESS_AFTER_APP_DISCONNECT_MS = 60_000L
    /** After a *local* (user / system) teardown request, do not fight it. */
    private const val SUPPRESS_AFTER_LOCAL_DISCONNECT_MS = 20_000L

    /** OI-C12：对端持有音频这一状态的**过期时间**（见 peerHoldsAudioAtMs）。 */
    private const val PEER_AUDIO_TTL_MS = 10 * 60_000L
    /** 桥接收器/看门狗的注册重试：Application 晚到时的退避与次数上限。 */
    private const val REGISTER_RETRY_MS = 3_000L
    private const val REGISTER_MAX_ATTEMPTS = 10
    /**
     * Flap breaker.
     *
     * While the buds sit idle this pair tears the AACP **and** HFP channels down every
     * ~8-11s (proved by silencing the watchdog: the teardown kept happening, only the
     * recovery fell from 0.4s to ~41s). Blindly reconnecting turned that into ~500
     * reconnect bursts overnight, so after a few quick drops of the same profile we stop
     * fighting for a while instead.
     */
    /**
     * 空闲判定（用户 2026-10-04 反馈：「耳机都放充电仓了还一直尝试重连，影响日常使用」）。
     *
     * 旧判据是「30 秒内连掉 4 次」，但真机实测的节奏是**连上 ~11s → 断 → 41s 后再连**（间隔 53s），
     * 永远落不进 30s 窗口 → 退避一次都没触发过。而且 ACL 那条路从来没写过 upAtMs，
     * 计数恒为 1，等于 ACL 掉线一律立刻重连。
     *
     * 新判据只看**链路活了多久**：
     *   - 活到 [SHORT_SESSION_MS] = 健康连接，计数清零；
     *   - 活不到 = 短命连接（耳机已入仓/休眠的典型特征），累计 [SHORT_SESSION_LIMIT] 次就静默 [IDLE_QUIET_MS]。
     * 用户戴上耳机时系统自己会把它连回来，不需要我们每 40 秒去戳一次。
     */
    private const val SHORT_SESSION_MS = 90_000L
    private const val SHORT_SESSION_LIMIT = 3
    private const val IDLE_QUIET_MS = 30 * 60_000L
    /** BluetoothA2dp.STATE_PLAYING (no public constant outside the A2DP client API). */
    private const val A2DP_STATE_PLAYING = 10

    @Volatile private var installed = false

    /** AirPods MAC — learned from the app's policy broadcasts. */
    @Volatile private var targetAddress: String? = null
    @Volatile private var targetLease: DeviceSupportRegistry.Lease? = null
    private var supportListener: (() -> Unit)? = null
    private data class ChangedPolicy(val address: String, val profile: Int, val before: Int,
        val written: Int, val support: DeviceSupportRegistry.Lease?)
    private val changedPolicies = mutableMapOf<String, ChangedPolicy>()
    private val restoringPolicies = mutableSetOf<String>()
    private var policyContext: Context? = null
    @Volatile private var suppressUntilMs = 0L
    private val pendingReconnects = java.util.concurrent.ConcurrentHashMap<String, Runnable>()
    /** 在飞的 `getProfileProxy` 请求（key = 地址|profile），用于给 ServiceListener 的累积封顶。 */
    private val proxyRequests = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val proxyTickets = mutableMapOf<String, Long>()
    private val reconnectEpochs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var targetGeneration = 0L
    private val disconnectGenerations = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val reconnectAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val flapCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val backoffUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val upAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 本进程观测到的「A2DP / HFP 已连」事实：addr(大写) → 已连 profile 集合；空集合 = 见过、现在都断开。
     *
     * 为什么另开一份（2026-10-18 去竞态）：快连弹窗的旧判据读 `adapter.getProfileConnectionState`，
     * 那是**适配器全局**状态（多设备时别的设备连着也算），而且每一步都要跨进程问 AOSP 栈。
     * 真机上"让出音频"那一拍（App 置 peerHoldsAudio=true → 百来毫秒后 Activity 就被拉起）里，
     * A2DP 明明还连着，只有**本进程能立刻看到的 profile 事实**补得上这个窗口。
     *
     * 数据只从两条路径来：本进程收到的 A2DP/HFP `CONNECTION_STATE_CHANGED` 广播（[noteProfileUp]，
     * 非看门狗进程由 [registerLocalProfileState] 注册），以及看门狗进程里的 [onWatchEvent]。
     * **没有记录 = 未知 = false**（宁可少拦，见 [localProfilesUp]）。
     */
    private val localUpProfiles = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Int>>()
    /** 非看门狗进程的本地连接事实记录器（见 [registerLocalProfileState]）。 */
    private val localStateRecorderInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val watchdogHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val profileCommands = ProfileCommandQueue()
    private val runtimeSubscriber = me.hyperpods.bridge.protocol.RuntimeSubscriberSlot<android.os.ResultReceiver>()

    private fun runtimeSnapshot(context: Context) = android.os.Bundle().apply {
        val enabled = SystemEnhancementGate.isEnabled(context)
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        val on = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        putBoolean("vendor_ready", on && enabled && BluetoothHooks.vendorHookReady)
        putBoolean("route_ready", on && enabled && installed && PeerMediaSessionBridge.runtimeReady)
        putBoolean("ear_playback_ready", on && installed && PeerMediaSessionBridge.earPlaybackReady)
        val address = if (on && enabled) runCatching { adapter?.address }.getOrNull().orEmpty() else ""
        putString("local_address", address.takeIf(
            me.hyperpods.bridge.protocol.RuntimeCapabilities::validLocalAddress).orEmpty())
    }

    /** Native completion and profile lifecycle publish facts; no connection or playback action. */
    fun notifyRuntimeCapabilitiesChanged() {
        watchdogHandler.post {
            synchronized(this@BluetoothA2dpBridge) { publishRuntimeCapabilities() }
        }
    }

    private fun publishRuntimeCapabilities() {
        val context = policyContext ?: return
        val subscriber = runtimeSubscriber.current ?: return
        val data = runtimeSnapshot(context).apply {
            putString("watch", subscriber.token)
            putLong("sequence", runtimeSubscriber.nextSequence())
        }
        runCatching { subscriber.receiver.send(me.hyperpods.bridge.protocol.RuntimeHostBridge.SCHEMA, data) }
            .onFailure { runtimeSubscriber.unsubscribe(subscriber.token, SystemClock.elapsedRealtimeNanos()) }
    }

    /** 主动断开 hook 的幂等闸（见 [hookLocalDisconnectRequests]）。 */
    private val hooksInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 上一次打出来的「对端是否持有音频」，用来把重复日志压掉（OI-K38）。 */
    @Volatile private var lastPeerHoldsAudioLogged: Boolean? = null

    /**
     * OI-C12：对端（iPad 等）持有音频的最后确认时刻（uptime）；0 = 未知/已不持有。
     * 带**过期保护**：App 若因冻结/崩溃没能把状态改回来，10 分钟后自动失效，
     * 避免"永远不重连 A2DP"把本机音频也一起坑掉。
     */
    @Volatile private var peerHoldsAudioAtMs = 0L

    /** 给快连弹窗守卫用：当前是否已把音频让给对端（多设备场景）。 */
    internal fun peerHoldsAudioActive(): Boolean = peerHoldsAudioNow()

    /** Suppress only our own outgoing repairs. Never disconnect or forbid an existing profile. */
    internal fun deferSharedReconnect(): Boolean = peerAudioReportedActive() ||
        PeerAudioHold.suppressesA2dpReclaim(0L, sharedIdleAtMs,
            android.os.SystemClock.elapsedRealtime(), PEER_AUDIO_TTL_MS)

    /** A real lid opening is not watchdog reclaim: idle/passive control is not a peer claim. */
    internal fun peerAudioReportedActive(): Boolean = PeerAudioHold.suppressesA2dpReclaim(
        peerAtMs = peerHoldsAudioAtMs,
        passiveAtMs = 0L,
        nowMs = android.os.SystemClock.elapsedRealtime(),
        ttlMs = PEER_AUDIO_TTL_MS,
    )

    /**
     * 对端（iPad 等）是否**刚刚**还持有音频（默认 10 秒锐窗口）。
     *
     * 与 [peerHoldsAudioActive] 的分工（2026-10-18 去竞态）：
     *  - [peerHoldsAudioActive] 带 10 分钟 TTL，只回答"别把 A2DP 抢回来"，给重连看门狗用；
     *  - 快连弹窗只该拦"让出那一拍"（真机证据：置位 → 弹窗只隔百来毫秒），拿 10 分钟状态当判据，
     *    会把让出之后用户真正需要的开盖弹窗一起吞掉（误拦比不拦更糟，见 R17）。
     * 时间戳由 App 的 peer_holds_audio 广播刷新（[peerHoldsAudioAtMs]），超过窗口自然失效。
     */
    internal fun peerHoldsAudioRecently(windowMs: Long = 10_000L): Boolean {
        val at = peerHoldsAudioAtMs
        return at != 0L && android.os.SystemClock.elapsedRealtime() - at < windowMs
    }

    /**
     * 本进程事实：我们的耳机（或 [addr] 指定的设备）此刻是否有 A2DP / HFP 连着。
     *
     * 给快连弹窗判据用（2026-10-18 去竞态）。只认本进程**真观测到**的迁移：
     * 收到 CONNECTED 置位、DISCONNECTED 清位、ACL 掉线整条作废；没有记录时返回 **false** ——
     * 未知状态绝不冒充"已连着"，宁可少拦（误拦会吞掉真正需要的开盖弹窗，见 R17）。
     *
     * @param addr 目标耳机地址；null = 用 App 政策广播学到的 [targetAddress]。
     */
    internal fun localProfilesUp(addr: String? = null): Boolean {
        val key = (addr ?: targetAddress)?.uppercase() ?: return false
        if (!DeviceSupport.isActive(key)) return false
        return localUpProfiles[key]?.isNotEmpty() == true
    }

    /** 记录一条本进程观测到的 profile 连接事实；地址未知就不记（归属不明不算事实）。 */
    private fun noteProfileUp(addr: String?, profile: Int, connected: Boolean) {
        val key = addr?.uppercase()?.takeIf { it.isNotEmpty() } ?: return
        val set = localUpProfiles.computeIfAbsent(key) {
            java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        }
        if (connected) set.add(profile) else set.remove(profile)
    }

    /** ACL 都没了，profile 事实立即作废：别等（可能永远不来的）profile 广播。 */
    private fun noteAclDown(addr: String?) {
        val key = addr?.uppercase()?.takeIf { it.isNotEmpty() } ?: return
        localUpProfiles.remove(key)
    }

    /**
     * 对端持有音频，或控制通道仍处在被动窗口内。
     * 两枚戳都走 [PeerAudioHold]，过期即失效；未知不抑制重连。
     */
    private fun peerHoldsAudioNow(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        return PeerAudioHold.suppressesA2dpReclaim(
            peerAtMs = peerHoldsAudioAtMs,
            passiveAtMs = passiveControlAtMs,
            nowMs = now,
            ttlMs = PEER_AUDIO_TTL_MS,
        )
    }

    /** watchdog receiver 的幂等闸（见 [registerWatchdog]）。 */
    private val watchdogInstalled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** libxposed Module API path (no LoadPackageParam). */
    fun installFromModule() {
        if (installed) return
        try {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? Context
            if (app != null) {
                register(app)
                if (installed) return
            }
        } catch (t: Throwable) {
            Log.w(TAG, "installFromModule: ${t.message}")
        }
        scheduleRegister()
    }

    private fun scheduleRegister(attempt: Int = 0) {
        Handler(Looper.getMainLooper()).postDelayed({
            if (installed) return@postDelayed
            try {
                val at = Class.forName("android.app.ActivityThread")
                val app = at.getMethod("currentApplication").invoke(null) as? Context
                if (app != null) register(app)
            } catch (t: Throwable) {
                Log.w(TAG, "delayed register failed", t)
            }
            if (!installed && attempt + 1 < REGISTER_MAX_ATTEMPTS) scheduleRegister(attempt + 1)
        }, if (attempt == 0) 1500L else REGISTER_RETRY_MS)
    }

    @Synchronized private fun register(context: Context) {
        if (installed) return
        DeviceSupport.install(context)
        AudioReturnRouteGate.install(context)
        if (supportListener == null) {
            policyContext = context.applicationContext ?: context
            val saved = policyContext!!.getSharedPreferences("hyperpods_profile_restore", Context.MODE_PRIVATE)
            saved.all.forEach { (key, value) ->
                val fields = (value as? String)?.split(',').orEmpty()
                val pair = key.split('|')
                val address = DeviceSupportRegistry.address(pair.firstOrNull())
                val profile = pair.getOrNull(1)?.toIntOrNull()
                val before = fields.getOrNull(0)?.toIntOrNull()
                val written = fields.getOrNull(1)?.toIntOrNull()
                if (address != null && profile in setOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET) &&
                    before in setOf(0, 100) && written in setOf(0, 100))
                    changedPolicies[key] = ChangedPolicy(address, profile!!, before!!, written!!, null)
            }
            supportListener = DeviceSupport.onChanged { revokeUnsupportedTarget(); restorePolicies() }
            restorePolicies()
        }
        runCatching { PeerMediaSessionBridge.install(context) }
            .onFailure { Log.w(TAG, "peer media bridge unavailable", it) }
        // Optional wear integration must not strand the process without the
        // signed command receiver, nor mark that receiver ready before it is.
        runCatching { WearAudioRouting.install(context.applicationContext) }
            .onFailure { Log.w(TAG, "wear routing unavailable", it) }
        val filter = IntentFilter().apply {
            addAction(ACTION)
            addAction(ACTION_HFP)
            addAction(AudioReturnRouteChannel.ACTION)
            addAction(me.hyperpods.bridge.protocol.RuntimeHostBridge.ACTION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                synchronized(this@BluetoothA2dpBridge) {
                val action = intent?.action ?: return
                // 鉴权已由 OS 在这一层之前完成（OI-K8，挑刺第 14 轮）：接收器注册时要求了
                // signature 级的 `PERMISSION`，所以**只有同签名的本 App** 发的广播才到得了这里，
                // 第三方发的同名 action 会被系统直接丢弃。
                // 别在这里再加 uid 白名单 —— 第 2 轮试过，判据是错的（接收器在蓝牙进程、
                // 发送方在 App 进程，uid 不可比），见 retractions R17。
                if (action == AudioReturnRouteChannel.ACTION) {
                    val command = AudioReturnRouteChannel.read(intent) ?: return
                    if (intent.getStringExtra("command") == AudioReturnRouteChannel.CANCEL) {
                        AudioReturnRouteGate.revoke(command)
                        return
                    }
                    val processName = android.app.Application.getProcessName()
                    if (processName.contains(":") || ctx.packageName !in
                        setOf("com.android.bluetooth", "com.google.android.bluetooth")) return
                    if (!AudioReturnRouteGate.admit(ctx, command)) return
                    val address = command.request.address
                    updateTarget(address)
                    clearFlapState()
                    cancelReconnects(address)
                    if (command.select) WearAudioRouting.selectForReturn(ctx, command)
                    applyProfile(ctx, address, BluetoothProfile.A2DP, 100, false, true, command)
                    applyProfile(ctx, address, BluetoothProfile.HEADSET, 100, false, true, command)
                    return
                }
                if (action == me.hyperpods.bridge.protocol.RuntimeHostBridge.ACTION) {
                    val processName = android.app.Application.getProcessName()
                    if (processName.contains(":") || ctx.packageName !in
                        setOf("com.android.bluetooth", "com.google.android.bluetooth")) return
                    val request = me.hyperpods.bridge.protocol.RuntimeHostBridge.readRequest(intent) ?: return
                    val reply = request.reply
                    val command = request.command
                    if (command == null) {
                        reply.send(me.hyperpods.bridge.protocol.RuntimeHostBridge.SCHEMA, runtimeSnapshot(ctx))
                        return
                    }
                    val token = request.watch
                    val sent = request.sentNanos
                    if (SystemClock.elapsedRealtimeNanos() - sent !in 0..5_000_000_000L) return
                    when (command) {
                        "subscribe" -> if (runtimeSubscriber.subscribe(token, sent, reply)) publishRuntimeCapabilities()
                        "unsubscribe" -> runtimeSubscriber.unsubscribe(token, sent)
                    }
                    return
                }
                val address = intent.getStringExtra(EXTRA_ADDRESS) ?: return
                val support = DeviceSupport.enhancedLease(address) ?: return
                if (!DeviceSupport.matches(intent, support)) return
                val policy = intent.getIntExtra(EXTRA_POLICY, 100)
                val doDisconnect = intent.getBooleanExtra(EXTRA_DISCONNECT, policy == 0)
                val doConnect = intent.getBooleanExtra(EXTRA_CONNECT, policy == 100)
                if (intent.hasExtra(EXTRA_PASSIVE_CONTROL)) {
                    sharedIdleAtMs = PeerAudioHold.stamp(
                        intent.getBooleanExtra(EXTRA_SHARED_IDLE, false),
                        android.os.SystemClock.elapsedRealtime()
                    )
                    // 每条断言为真的广播都重新盖戳，活着的 App 不会被 TTL 提前打断。
                    passiveControlAtMs = PeerAudioHold.stamp(
                        intent.getBooleanExtra(EXTRA_PASSIVE_CONTROL, false),
                        android.os.SystemClock.elapsedRealtime(),
                    )
                }
                // OI-C12：对端是否持有音频。带时间戳，见 peerHoldsAudioNow() 的过期保护。
                if (intent.hasExtra(EXTRA_PEER_HOLDS_AUDIO)) {
                    val holds = intent.getBooleanExtra(EXTRA_PEER_HOLDS_AUDIO, false)
                    peerHoldsAudioAtMs = if (holds) android.os.SystemClock.elapsedRealtime() else 0L
                    // 只在**值真的变了**时打 INFO：这条政策广播每分钟来好几趟，全打会把真证据挤出去。
                    if (lastPeerHoldsAudioLogged != holds) {
                        lastPeerHoldsAudioLogged = holds
                        Log.i(TAG, "peerHoldsAudio=$holds (from ${intent.action})")
                    }
                }
                // Remember which device is the AirPods pair: the watchdog must be able to
                // act after Xiaomi freezes the app process (it cannot read app prefs).
                if (address.isNotEmpty()) {
                    updateTarget(address.uppercase())
                }
                if (action == ACTION && !doDisconnect && !doConnect &&
                    intent.hasExtra(EXTRA_PEER_HOLDS_AUDIO)) {
                    // State synchronization must not change connection policies or
                    // re-arm the watchdog: setConnectionPolicy(ALLOWED) can itself connect.
                    if (peerHoldsAudioNow()) cancelReconnects(address.uppercase())
                    Log.d(TAG, "control state only passiveAt=$passiveControlAtMs")
                    return
                }
                // All scoped processes observe peer state; only the profile owner acts.
                val processName = android.app.Application.getProcessName()
                if (processName.contains(":") ||
                    (ctx.packageName != "com.android.bluetooth" && ctx.packageName != "com.google.android.bluetooth")) return
                // A yield can carry a legacy keep-alive, not an explicit return.
                if (action == ACTION_HFP && doConnect && deferSharedReconnect()) return
                // HFP keep-alive must not continually reset the flap breaker.
                if (action == ACTION && (doConnect || doDisconnect)) clearFlapState()
                if (doConnect || doDisconnect) cancelReconnects(address.uppercase())
                if (doDisconnect) {
                    suppressUntilMs = android.os.SystemClock.elapsedRealtime() +
                        SUPPRESS_AFTER_APP_DISCONNECT_MS
                    Log.i(TAG, "app asked for disconnect $address - watchdog quiet for " +
                        "${SUPPRESS_AFTER_APP_DISCONNECT_MS}ms")
                }
                when (action) {
                    ACTION -> {
                        Log.i(TAG, "A2DP cmd addr=$address policy=$policy disconnect=$doDisconnect connect=$doConnect")
                        applyProfile(ctx, address, BluetoothProfile.A2DP, policy, doDisconnect, doConnect)
                    }
                    ACTION_HFP -> {
                        // Never forbid HFP from this path — phone signal requires HEADSET up.
                        val hfpPolicy = if (policy == 0) 100 else policy
                        Log.i(TAG, "HFP cmd addr=$address policy=$hfpPolicy connect=$doConnect")
                        applyProfile(
                            ctx,
                            address,
                            BluetoothProfile.HEADSET,
                            hfpPolicy,
                            doDisconnect = false,
                            doConnect = doConnect
                        )
                    }
                }
                }
            }
        }
        try {
            registerCompat(context.applicationContext, receiver, filter)
        } catch (t: Throwable) {
            Log.w(TAG, "bridge receiver unavailable", t)
            return // No watchdog until the host can also receive the app's veto.
        }
        installed = true
        Log.i(TAG, "registered A2DP+HFP in ${context.packageName}")
        registerWatchdog(context.applicationContext)
    }

    /**
     * 注册桥广播接收器 —— **带 signature 级权限**（OI-K8）。
     *
     * 演进史（值得留着，别再走回头路）：
     *  · 原始：`RECEIVER_EXPORTED` 无权限 → 任意 0 权限 App 可借蓝牙进程特权身份改任意设备状态（S1）。
     *  · 挑刺第 2 轮：加 **uid 白名单** → **判据是错的**。接收器注册在蓝牙进程（selfUid=1002），
     *    合法发送方却在 App 进程（App uid）→ 比对必然误伤，会把模块自己的广播全挡死。第 8 轮回退。
     *  · 现在：`registerReceiver(..., PERMISSION, ...)`，权限在 manifest 里声明为
     *    `protectionLevel="signature"` → **由 OS 按签名校验**。只有同签名的本 App 拿得到权限，
     *    第三方 App 发的同名广播会被**系统直接丢弃**，根本到不了 [onReceive]。
     *
     * 这条的可靠性来自「不自己判 uid」——把判断交给 OS 的签名校验，绕开了"跨进程 uid 不可比"的坑。
     */
    private fun registerCompat(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, PERMISSION, null, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter, PERMISSION, null)
        }
    }

    // ------------------------------------------------------------------
    // Profile watchdog (runs inside the bluetooth process, never frozen).
    //
    // AirPods firmware tears the BR/EDR link down on its own when one bud is
    // put back into the case (HCI reason 0x14 remote low resources) and can
    // drop HFP alone a few seconds later. The app's AACP loop restores the
    // link, but Xiaomi freezes that process once Settings is closed, so the
    // user used to wait 12-50s. These handlers re-issue connect() for the
    // AirPods pair immediately and retry twice.
    // ------------------------------------------------------------------

    private fun registerWatchdog(app: Context) {
        // The module is loaded into several bluetooth processes; only the one that owns the
        // A2DP/HEADSET services should act. Duplicate watchdogs tripled every reconnect
        // (three identical "watch: HFP down" lines per event).
        val pkg = app.packageName
        val processName = runCatching { android.app.Application.getProcessName() }.getOrNull().orEmpty()
        // ⚠️ 2026-10-18 更正：看门狗**只能**装在拥有 A2DP/HFP 服务的 AOSP 栈进程。
        // 当天一度以为"MIUI 栈从未装看门狗"（OI-K35 的误判）而把它放进 `com.xiaomi.bluetooth`，
        // 真机日志随即显示**两个进程各注册了一份**（19164 与 18695）—— 正是注释里警告过的
        // "Duplicate watchdogs tripled every reconnect"。`com.xiaomi.bluetooth` 里那几条
        // `profile watchdog skipped` 是**设计内**的去重日志，不是失效。
        if (processName.contains(":") || (pkg != "com.android.bluetooth" && pkg != "com.google.android.bluetooth")) {
            Log.i(TAG, "profile watchdog skipped in $pkg/$processName (profile services owned by the AOSP stack)")
            // 看门狗只在 AOSP 栈进程开，但「本进程 profile 事实」每个蓝牙进程都要有：
            // 快连弹窗守卫跑在 `com.xiaomi.bluetooth`（弹窗由它的插件服务拉起），判据里的
            // [localProfilesUp] 依赖这份记录。这里只**收广播、记状态**，不重连、零副作用。
            registerLocalProfileState(app)
            return
        }
        // 幂等闸：`register()` 里 registerCompat 抛异常时会把 `installed` 置回 false，而那时本函数
        // 可能已经跑过 → 后续 install() 会**重复注册** receiver（正是上面那条"重连翻三倍"的历史成因）。
        // 独立复查（2026-10-06）指出同一条失败路径，这里兜住。**放在包名闸之后**：非主栈进程
        // 不该占掉这个标志（每个进程各有自己的静态状态）。
        if (!watchdogInstalled.compareAndSet(false, true)) {
            Log.i(TAG, "profile watchdog already installed in $pkg")
            return
        }
        // 识别"用户主动断开"：Android 17 上已无 ACL_DISCONNECT_REQUESTED 广播，只能 hook 方法入口（OI-C11）
        // 注意传进程 ClassLoader —— 裸 Class.forName 取不到蓝牙栈的类（实测 5 个目标全 ClassNotFoundException）
        hookLocalDisconnectRequests(pkg, app.classLoader)
        // Only our own automatic retries are deferred during media playback.
        // System/user/call HFP connections and disconnects retain their normal behavior.
        val filter = IntentFilter().apply {
            addAction(ACTION_A2DP_STATE)
            addAction(ACTION_HFP_STATE)
            addAction(ACTION_A2DP_PLAYING)
            addAction(ACTION_ACL_CONNECTED)
            addAction(ACTION_ACL_DISCONNECTED)
            addAction(ACTION_ACL_DISCONNECT_REQ)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                try {
                    notifyRuntimeCapabilitiesChanged()
                    onWatchEvent(ctx.applicationContext, intent)
                } catch (t: Throwable) {
                    Log.w(TAG, "watch: $t")
                }
            }
        }
        try {
            // These are protected system Bluetooth broadcasts. The stack does not hold
            // the module's signature permission used by the separate command receiver.
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, null, null, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter, null, null)
            }
            // Keep the build tag *and* the live retry schedule in the log: LSPosed kept
            // serving a stale module dex through one reinstall, and this line is what
            // proves which code is actually running.
            Log.i(
                TAG,
                // build 必须引常量,不能写字面量 —— 这里原先是硬编码的 "gapfix6"(2026-10-06),
                // 从此再不随源码变化,于是这一行的唯一用途(证明当前跑的是哪一版)反而失效:
                // 每次开机都打同一个旧标记,既可能被误判成"LSPosed 又给了旧 dex",
                // 又无法与真正的旧 dex 区分(挑刺第 1 轮 N6)。
                "profile watchdog registered in ${app.packageName} build=${FeatureUiInjector.BUILD_MARK} " +
                    "delays=${reconnectDelaysMs.joinToString(",")}"
            )
        } catch (t: Throwable) {
            // 安装失败必须把闸复位：`install()` 每进程只调一次，CAS 留在 true 就等于
            // 这个进程**整个生命周期都没有看门狗**（让出/重连静默失效，只留一行 W）。
            watchdogInstalled.set(false)
            Log.w(TAG, "watchdog register failed: $t")
        }
    }

    /**
     * 只注册「profile 状态记录器」：把系统 A2DP/HFP 状态广播翻译成本进程事实。
     *
     * 为什么只有非 AOSP 栈进程需要：看门狗进程（[registerWatchdog]）已经从同两条广播里更新
     * [localUpProfiles]；而快连弹窗守卫跑在 `com.xiaomi.bluetooth` 的插件进程里，那里原先
     * 一个状态广播接收器都没有 → [localProfilesUp] 永远是未知。补的正是这个缺口。
     *
     * 只记连接事实；若本进程留下模块策略，则在匹配的自然状态下恢复原值，不主动重连。
     * 注册失败只打一行日志（没有这份事实时判据退回"未知 = 不拦"，方向是安全的那一侧）。
     * 与 [registerCompat] 的关键区别：这里**不能**要求我们的签名权限 —— 发送方是蓝牙栈
     * （uid 1002，不持有本 App 的签名权限），要求权限会把系统广播全挡在门外。
     */
    private fun registerLocalProfileState(app: Context) {
        if (!localStateRecorderInstalled.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(ACTION_A2DP_STATE)
            addAction(ACTION_HFP_STATE)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                try {
                    val action = intent?.action ?: return
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra(EXTRA_DEVICE) as? BluetoothDevice ?: return
                    val state = intent.getIntExtra(EXTRA_STATE, -1)
                    val profile = if (action == ACTION_HFP_STATE) {
                        BluetoothProfile.HEADSET
                    } else {
                        BluetoothProfile.A2DP
                    }
                    when (state) {
                        BluetoothProfile.STATE_CONNECTED -> noteProfileUp(device.address, profile, true)
                        BluetoothProfile.STATE_DISCONNECTED -> noteProfileUp(device.address, profile, false)
                    }
                    // 快连面板画「连接失败」时要用这份事实判断该失败是否已被推翻。
                    LinkDropEvidence.noteProfileState(device.address, profile, state);
                    if (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_DISCONNECTED)
                        restorePolicies(device.address, profile)
                } catch (t: Throwable) {
                    Log.w(TAG, "local profile state: $t")
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, null, null, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter, null, null)
            }
            Log.i(
                TAG,
                "local profile state recorder in ${app.packageName}/" +
                    "${android.app.Application.getProcessName()}"
            )
        } catch (t: Throwable) {
            localStateRecorderInstalled.set(false)
            Log.w(TAG, "local profile state recorder failed: $t")
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized private fun onWatchEvent(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val device = intent.getParcelableExtra(EXTRA_DEVICE) as? BluetoothDevice
        val addr = device?.address?.uppercase() ?: return
        // Access revocation clears targetAddress. Natural profile events must still consume
        // deferred restoration records without reconnecting or interrupting an existing route.
        if (action == ACTION_A2DP_STATE || action == ACTION_HFP_STATE) {
            val profile = if (action == ACTION_A2DP_STATE) BluetoothProfile.A2DP else BluetoothProfile.HEADSET
            val actualState = intent.getIntExtra(EXTRA_STATE, -1)
            if (actualState == BluetoothProfile.STATE_CONNECTED || actualState == BluetoothProfile.STATE_DISCONNECTED)
                restorePolicies(addr, profile)
        }
        val target = targetAddress ?: return
        if (!DeviceSupport.isCurrentEnhanced(targetLease) || !addr.equals(target, ignoreCase = true)) return
        val now = android.os.SystemClock.elapsedRealtime()
        when (action) {
            ACTION_ACL_CONNECTED -> {
                cancelReconnects(addr)
                // A fresh ACL (e.g. the worn bud took the link over) deserves a fresh attempt.
                backoffUntilMs.remove("$addr|acl")
                // 记下 ACL 起来的时间：空闲判定全靠"这条链路活了多久"（旧版漏了这句，
                // 于是 ACL 掉线的抖动计数恒为 1，等于永不退避 —— 2026-10-04 真机复盘的根因之一）。
                upAtMs["$addr|acl"] = now
                Log.i(TAG, "watch: acl up $addr")
            }
            ACTION_ACL_DISCONNECT_REQ -> {
                // ⚠️ 这条广播在 Android 17 上**已经不发**（实测 0 次，见 hookLocalDisconnectRequests 的说明），
                // 保留它只为兼容仍会发的 ROM；真正起作用的是方法 hook。
                noteLocalDisconnect(addr, "broadcast(ACL_DISCONNECT_REQUESTED)")
            }
            ACTION_ACL_DISCONNECTED -> {
                // 本进程事实先作废：链路已经没了，别等（可能永远不来的）profile 广播。
                noteAclDown(addr)
                if (deferSharedReconnect()) {
                    cancelReconnects(addr)
                    Log.i(TAG, "watch: shared link lost, leaving reconnection to the user or system")
                    return
                }
                if (isQuiet(addr, "acl", now)) {
                    Log.i(TAG, "watch: acl down $addr (quiet)")
                    return
                }
                if (shouldBackOff(addr, "acl")) return
                // With no other host reported, passive control still allows HFP recovery.
                val aclProfiles = if (peerHoldsAudioNow()) {
                    Log.i(TAG, "watch: acl down $addr - passive control, reconnect HFP only")
                    intArrayOf(BluetoothProfile.HEADSET)
                } else if (mediaGateBlocksHfp()) {
                    // 播放中 HFP 掉了不必抢：A2DP 媒体还在放，通话到来时系统自己会连 HFP。
                    Log.i(TAG, "watch: acl down $addr - media plays, A2DP only")
                    intArrayOf(BluetoothProfile.A2DP)
                } else {
                    Log.i(TAG, "watch: acl down $addr - reconnecting A2DP+HFP")
                    intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)
                }
                scheduleReconnect(context, addr, aclProfiles, "acl")
            }
            ACTION_A2DP_STATE, ACTION_HFP_STATE -> {
                val state = intent.getIntExtra(EXTRA_STATE, -1)
                val isHfp = action == ACTION_HFP_STATE
                val label = if (isHfp) "HFP" else "A2DP"
                val stateProfile = if (isHfp) BluetoothProfile.HEADSET else BluetoothProfile.A2DP
                // 本进程事实：CONNECTED 置位 / DISCONNECTED 清位（快连弹窗判据的来源）。
                // 注意在"quiet / backoff"之前记 —— 判据要的是**事实**，与看门狗策略无关。
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> noteProfileUp(addr, stateProfile, true)
                    BluetoothProfile.STATE_DISCONNECTED -> noteProfileUp(addr, stateProfile, false)
                }
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    // Remember when it came up: a link that survives a minute is a healthy
                    // link, so the next drop starts the flap counter from scratch.
                    upAtMs["$addr|${profileTag(label)}"] = now
                    return
                }
                if (state != BluetoothProfile.STATE_DISCONNECTED) return
                if (deferSharedReconnect()) {
                    cancelReconnects(addr)
                    return
                }
                val profile = stateProfile
                if (isQuiet(addr, label, now)) {
                    Log.i(TAG, "watch: $label down $addr (quiet)")
                    return
                }
                if (shouldBackOff(addr, label)) return
                // OI-C12：A2DP 掉线时若对端持有音频，**不要**把它抢回来（只留 HFP 保电话信号）。
                if (!isHfp && peerHoldsAudioNow()) {
                    Log.i(TAG, "watch: A2DP down $addr - peer holds audio, not reclaiming")
                    return
                }
                if (isHfp && mediaGateBlocksHfp()) {
                    Log.i(TAG, "watch: HFP down $addr - media plays, not fighting it")
                    return
                }
                Log.i(TAG, "watch: $label down $addr - reconnecting $label")
                scheduleReconnect(context, addr, intArrayOf(profile), label.lowercase())
            }
            ACTION_A2DP_PLAYING -> {
                // Deliberately does NOT clear the flap back-off any more: while music plays
                // this broadcast repeats every ~10s and used to wipe the counter, so the
                // watchdog fought an endless HFP flap (4 connect bursts every cycle).
            }
        }
    }

    /** Defer only this watchdog's automatic HFP retry while media is playing. */
    private fun mediaGateBlocksHfp(): Boolean {
        val ctx = systemContext() ?: return false
        val audio = ctx.getSystemService(AudioManager::class.java) ?: return false
        val mediaActive = runCatching { audio.isMusicActive }.getOrDefault(false)
        val normal = runCatching { audio.mode == AudioManager.MODE_NORMAL }.getOrDefault(true)
        return FastConnectInterruptionPolicy.shouldDeferAutomaticHfpRetry(mediaActive, normal)
    }

    /** True while the global suppression or a per-profile flap back-off is active. */
    private fun isQuiet(addr: String, tag: String, now: Long): Boolean {
        if (now < suppressUntilMs) return true
        val until = backoffUntilMs["$addr|${profileTag(tag)}"] ?: 0L
        return now < until
    }

    /**
     * 状态表 / 退避表的键一律用小写 tag。
     *
     * 原来 `shouldBackOff` 用 "A2DP"/"HFP"（大写）写退避，而 `scheduleReconnect` 把 tag 转成
     * `label.lowercase()` 交给重连 runnable，runnable 里 `isQuiet` 查的是 "$addr|a2dp" ——
     * **这个键全文件没人写过**。于是"耳机入仓静默 30 分钟"的退避只挡得住看门狗那一拍，
     * 已经在飞的重连 burst 照旧按 100ms→4.9s 继续 connect。（ACL 路径两边都是 "acl"，所以只有
     * profile 路径坏。）
     */
    private fun profileTag(label: String): String = label.lowercase()

    /**
     * Counts quick successive drops of the same profile and returns true once the peer is
     * clearly just flapping; the watchdog then stays quiet for [FLAP_QUIET_MS] instead of
     * reconnecting every ~10s forever.
     */
    private fun shouldBackOff(addr: String, tag: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val key = "$addr|${profileTag(tag)}"
        val upAt = upAtMs[key] ?: 0L
        // 这条链路活了多久？（upAt 未知时按"不短命"处理：别在模块刚加载时误判空闲）
        val shortLived = upAt != 0L && now - upAt < SHORT_SESSION_MS
        val count = if (shortLived) (flapCounts[key] ?: 0) + 1 else 0
        if (count >= SHORT_SESSION_LIMIT) {
            flapCounts[key] = 0
            backoffUntilMs[key] = now + IDLE_QUIET_MS
            Log.i(
                TAG,
                "watch: $tag 连续 $count 次短命连接（都活不到 ${SHORT_SESSION_MS / 1000}s）for $addr" +
                    " - 判定耳机空闲，静默 ${IDLE_QUIET_MS / 60_000L}min"
            )
            return true
        }
        flapCounts[key] = count
        return false
    }

    private fun clearFlapState() {
        flapCounts.clear()
        backoffUntilMs.clear()
        upAtMs.clear()
    }

    /**
     * 记一次「用户/系统主动断开」，并让 watchdog 在该窗口内静默。
     * 这是 **OI-C11** 的修复核心：用户点了断开，就不该在随后几分钟里把 HFP/A2DP 反复拉回。
     */
    private fun noteLocalDisconnect(addr: String?, source: String) {
        // Retire an older return even when its first delayed CONNECT has not set targetAddress yet.
        addr?.let(AudioReturnRouteGate::noteLocalDisconnect)
        val target = targetAddress
        // 抑制是**全局**的（沿用既有设计），所以只在"确实可能是我们的耳机"时才设：
        //  - `addr == null`（例如 `AdapterService.disconnectAllAcls`）：整栈动作（关蓝牙等），不设抑制 ——
        //    设了会在蓝牙重新打开后无谓地压住接下来 20s 的合法重连。
        //  - 明确是**别的**设备：不设抑制，否则会连带压住我们耳机的重连。
        //  - 目标地址未知（模块刚加载，App 还没广播过）：仍设 —— 宁可有 20s 延迟，也不要退回"4 分钟重连风暴"。
        if (addr == null || target == null || !DeviceSupport.isCurrentEnhanced(targetLease) || !addr.equals(target, ignoreCase = true)) {
            Log.i(TAG, "watch: local disconnect via $source (addr=$addr) - 非本机耳机/整栈动作，不设抑制")
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val until = now + SUPPRESS_AFTER_LOCAL_DISCONNECT_MS
        // ⚠️ **只延长、不缩短**：App 自己发起的断开会先设 60s（SUPPRESS_AFTER_APP_DISCONNECT_MS），
        // 随后它经 applyProfile 触发的 disconnect() 会命中本 hook —— 早期版本无条件覆盖成 20s，
        // 把剩下的 ~40s 保护吞掉了（2026-10-06 独立复查发现的**回归**，已修）。
        if (until > suppressUntilMs) suppressUntilMs = until
        val key = addr.uppercase()
        // This hook also runs on the stack's Binder thread, while our main thread waits
        // for setConnectionPolicy/disconnect. Never take the bridge monitor here.
        disconnectGenerations.merge(key, 1L) { old, increment -> old + increment }
        cancelReconnects(addr)
        Log.i(
            TAG,
            "watch: local disconnect via $source for $addr - quiet, remaining " +
                "${(suppressUntilMs - now) / 1000}s"
        )
    }

    /**
     * Hook 蓝牙进程里**主动断开**的入口，用来识别"用户点的断开"。
     *
     * 为什么不能靠广播：`android.bluetooth.device.action.ACL_DISCONNECT_REQUESTED` 在 **Android 17 上已经不发** ——
     * 2026-10-05/06 实机取证：`dumpsys activity broadcasts history` 里该 action 出现 **0 次**，
     * 同期 `ACL_DISCONNECTED` 出现 4 次；framework 里连这个字符串都搜不到（`strings framework.jar` = 0）。
     * 于是原来靠它 arm 的 `SUPPRESS_AFTER_LOCAL_DISCONNECT_MS` 成了**死代码**：
     * 用户在系统页点「断开连接」被 watchdog 当成"空闲掉线"，随后 ~4 分钟里 14 次把 HFP 拉回（见 OI-C11）。
     *
     * 改法：直接 hook profile service 的 `disconnect` 与 AdapterService 的整体断开入口。
     * **全部逐条 try/catch**：挂不上只少一层保护，绝不影响连接本身；每条单独记 `hook=ok/miss`，
     * 这样真机上"到底哪条路径被走到"是**可观测**的（而不是猜）。
     */
    private fun hookLocalDisconnectRequests(pkg: String, cl: ClassLoader?) {
        // 幂等闸：`register()` 在 registerCompat 失败时会把 installed 置回 false（既有代码），
        // 而那时本函数可能已经执行过 → 二次安装会**重复挂载**（noteLocalDisconnect 打两次、重连翻倍）。
        // 独立复查（2026-10-06）指出的问题，这里用单独的原子标志兜住。
        if (!hooksInstalled.compareAndSet(false, true)) {
            Log.i(TAG, "hook=skip (already installed in $pkg)")
            return
        }
        // ⚠️ 必须用**进程的 ClassLoader** 取类：裸 `Class.forName(name)` 走的是模块自己的 loader，
        // 看不到蓝牙栈的类 —— 实测 5 个目标全部 `ClassNotFoundException`（2026-10-06 01:01，mark=20261006-localdisc）。
        // 正确做法：`XposedHelpers.findClass(name, cl)`。
        val targets = listOf(
            "com.android.bluetooth.a2dp.A2dpService" to "disconnect",
            "com.android.bluetooth.hfp.HeadsetService" to "disconnect",
            "com.android.bluetooth.hearingaid.HearingAidService" to "disconnect",
            "com.android.bluetooth.btservice.AdapterService" to "disconnectAllAcls",
            // "disconnectOtherProfile" 在本机 Bluetooth.apk 里**不存在**（2026-10-18 反查：0 个方法），
            // 挂它只会每次启动刷一条 hook=miss；去掉，disconnectAllAcls 已覆盖整栈断开。
            // 备用名：不同 ROM / 版本可能改名或挪包
            "com.android.bluetooth.a2dp.A2dpService\$A2dpServiceBinder" to "disconnect",
            "com.android.bluetooth.hfp.HeadsetService\$HeadsetServiceBinder" to "disconnect"
        )
        for ((clsName, methodName) in targets) {
            try {
                val clazz = findProcessClass(clsName, cl)
                if (clazz == null) {
                    Log.i(TAG, "hook=miss $clsName.$methodName (class not found in $pkg)")
                    continue
                }
                XposedBridge.hookAllMethods(clazz, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        runCatching {
                            val addr = (param.args.firstOrNull() as? BluetoothDevice)?.address
                            noteLocalDisconnect(addr, "$pkg:$clsName.$methodName")
                            // 2026-10-18（OI-K41 取证）：断音链条是「佩戴通知 → SCO shutdown → HFP 整条 DISCONNECTING」。
                            // 原生栈的拆除在 Java 层拦不住，所以先把**谁在这个时机要求断开**记下来：
                            // 只在媒体播放中打，带 5 帧调用栈，供下一批精确定位。
                            if (clsName.contains("hfp") &&
                                runCatching {
                                    systemContext()?.getSystemService(android.media.AudioManager::class.java)
                                        ?.isMusicActive == true
                                }.getOrDefault(false)
                            ) {
                                val frames = Throwable().stackTrace.take(5)
                                    .joinToString(" < ") { it.className.substringAfterLast(".") + "." + it.methodName }
                                Log.i(TAG, "hfp-disconnect during playback: $clsName.$methodName <- $frames")
                                // 2026-10-18（OI-K41）：拦不住 —— 真机复查显示 teardown 是状态机事件
                                // （`HeadsetStateMachine: processConnectionEvent: Disconnected`），不经过这里。
                                // 所以这里**只保留取证日志**，不再改行为（上一版误拦会挡住真断开，已撤）。
                            }
                        }.onFailure {
                            Log.w(TAG, "local disconnect hook failed ($clsName.$methodName): ${it.javaClass.simpleName}")
                        }
                    }
                })
                val overloads = clazz.declaredMethods.count { it.name == methodName }
                // 0 个重载 = 没挂上（类在、方法不在，或方法来自父类/接口默认实现而 hookAllMethods 不覆盖）。
                // 独立复查指出：早期版本这种情况仍打印 hook=ok，是**误导性日志**，会让人以为防护已生效。
                if (overloads == 0) {
                    Log.i(TAG, "hook=miss $clsName.$methodName (0 overload; 类在但方法不可挂)")
                } else {
                    Log.i(TAG, "hook=ok $clsName.$methodName ($overloads overload(s))")
                }
            } catch (t: Throwable) {
                Log.i(TAG, "hook=miss $clsName.$methodName (${t.javaClass.simpleName})")
            }
        }
    }

    // Do not intercept HeadsetService/BluetoothHeadset connection requests here.
    // Media playback is not evidence of a redundant request; the hub also needs HFP.

    /** 系统上下文；拿不到就不拦（宁可维持 ROM 行为，也不要猜）。 */
    private fun systemContext(): android.content.Context? = try {
        val thread = Class.forName("android.app.ActivityThread")
            .getMethod("currentActivityThread").invoke(null)
        Class.forName("android.app.ActivityThread")
            .getMethod("getSystemContext").invoke(thread) as? android.content.Context
    } catch (_: Throwable) {
        null
    }

    /** 先按进程 loader 找，再退回系统 loader；都失败返回 null。 */
    private fun findProcessClass(name: String, cl: ClassLoader?): Class<*>? {
        val loaders = listOfNotNull(cl, Thread.currentThread().contextClassLoader)
        for (l in loaders) {
            try {
                return XposedHelpers.findClass(name, l)
            } catch (_: Throwable) {
            }
            try {
                return Class.forName(name, false, l)
            } catch (_: Throwable) {
            }
        }
        return try { Class.forName(name) } catch (_: Throwable) { null }
    }

    /** Schedules a bounded reconnect burst for [addr]; one burst per address at a time. */
    @Synchronized private fun scheduleReconnect(context: Context, addr: String, profiles: IntArray, tag: String) {
        val support = DeviceSupport.enhancedLease(addr) ?: return
        if (pendingReconnects.containsKey(addr)) {
            Log.i(TAG, "watch: $tag reconnect already pending for $addr")
            return
        }
        val epoch = reconnectEpochs[addr.uppercase()] ?: 0L
        reconnectAttempts[addr] = 0
        val runnable = object : Runnable {
            override fun run() {
                synchronized(this@BluetoothA2dpBridge) {
                if (!DeviceSupport.isCurrentEnhanced(support) || epoch != (reconnectEpochs[addr.uppercase()] ?: 0L)) return
                pendingReconnects.remove(addr)
                // 目标设备可能已经换了（两副耳机 / AACP MAC 与经典 MAC 的地址变体）：
                // 对旧地址继续 setConnectionPolicy+connect 会按"最后发声的设备赢"把音频抢回旧设备。
                val target = targetAddress
                if (target != null && target.isNotEmpty() && target != addr) {
                    reconnectAttempts.remove(addr)
                    Log.i(TAG, "watch: $tag reconnect dropped for $addr (target is now $target)")
                    return
                }
                val attempt = (reconnectAttempts[addr] ?: 0) + 1
                reconnectAttempts[addr] = attempt
                if (isQuiet(addr, tag, android.os.SystemClock.elapsedRealtime())) {
                    reconnectAttempts.remove(addr)
                    Log.i(TAG, "watch: $tag reconnect cancelled (quiet)")
                    return
                }
                if (attempt > reconnectDelaysMs.size) {
                    reconnectAttempts.remove(addr)
                    Log.i(TAG, "watch: $tag reconnect gave up after ${reconnectDelaysMs.size} attempts")
                    return
                }
                // The burst and its proxy callback share the cancellation epoch and monitor.
                if (isQuiet(addr, tag, android.os.SystemClock.elapsedRealtime())) {
                    reconnectAttempts.remove(addr)
                    Log.i(TAG, "watch: $tag reconnect aborted right before connect (quiet)")
                    return
                }
                Log.i(TAG, "watch: $tag reconnect attempt #$attempt for $addr")
                for (p in profiles) {
                    applyAutomaticProfile(context, addr, p)
                }
                if (attempt < reconnectDelaysMs.size) {
                    pendingReconnects[addr] = this
                    watchdogHandler.postDelayed(this, reconnectDelaysMs[attempt])
                } else {
                    reconnectAttempts.remove(addr)
                }
                }
            }
        }
        pendingReconnects[addr] = runnable
        watchdogHandler.postDelayed(runnable, reconnectDelaysMs[0])
        Log.i(TAG, "watch: $tag reconnect scheduled in ${reconnectDelaysMs[0]}ms for $addr")
    }

    @Synchronized private fun revokeUnsupportedTarget() {
        val address = targetAddress ?: return
        if (DeviceSupport.isCurrentEnhanced(targetLease)) return
        cancelReconnects(address)
        targetGeneration++
        targetAddress = null
        targetLease = null
        peerHoldsAudioAtMs = 0L
        passiveControlAtMs = 0L
        sharedIdleAtMs = 0L
        suppressUntilMs = 0L
        clearFlapState()
        restorePolicies()
    }

    /** Keep the original policy until a natural state permits restoration without changing audio. */
    @Synchronized private fun rememberPolicy(context: Context, address: String, profile: Int,
        before: Int, written: Int, support: DeviceSupportRegistry.Lease) {
        if (before !in setOf(0, 100) || written !in setOf(0, 100)) return
        val key = "${address.uppercase()}|$profile"
        val original = changedPolicies[key]?.before ?: before
        changedPolicies[key] = ChangedPolicy(address.uppercase(), profile, original, written, support)
        context.getSharedPreferences("hyperpods_profile_restore", Context.MODE_PRIVATE)
            .edit().putString(key, "$original,$written").apply()
    }

    @Synchronized private fun restorePolicies(address: String? = null, profile: Int? = null) {
        val context = policyContext ?: return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        for ((key, saved) in changedPolicies.toMap()) {
            if (address != null && !saved.address.equals(address, true) || profile != null && saved.profile != profile) continue
            if (DeviceSupport.isCurrentEnhanced(saved.support) || !restoringPolicies.add(key)) continue
            val device = runCatching { adapter.getRemoteDevice(saved.address) }.getOrNull()
            if (device == null) { restoringPolicies.remove(key); continue }
            val accepted = runCatching {
                adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        synchronized(this@BluetoothA2dpBridge) {
                            try {
                                if (changedPolicies[key] !== saved || DeviceSupport.isCurrentEnhanced(saved.support)) return
                                val current = XposedHelpers.callMethod(proxy, "getConnectionPolicy", device) as? Int
                                val connection = runCatching { proxy.getConnectionState(device) }.getOrNull()
                                val action = ProfileRestorePolicy.decide(saved.before, saved.written, current, connection)
                                val restored = action == ProfileRestorePolicy.Action.COMPLETE ||
                                    (action == ProfileRestorePolicy.Action.RESTORE &&
                                        invoke(proxy, "setConnectionPolicy", device, saved.before) == true)
                                if (restored) {
                                    changedPolicies.remove(key)
                                    context.getSharedPreferences("hyperpods_profile_restore", Context.MODE_PRIVATE)
                                        .edit().remove(key).apply()
                                }
                            } catch (failure: Throwable) { Log.w(TAG, "policy restore failed", failure) }
                            finally {
                                restoringPolicies.remove(key)
                                runCatching { adapter.closeProfileProxy(profile, proxy) }
                            }
                        }
                    }
                    override fun onServiceDisconnected(profile: Int) {
                        synchronized(this@BluetoothA2dpBridge) { restoringPolicies.remove(key) }
                    }
                }, saved.profile)
            }.getOrDefault(false)
            if (!accepted) restoringPolicies.remove(key)
        }
    }

    private fun cancelReconnects(addr: String) {
        reconnectEpochs.merge(addr.uppercase(), 1L) { old, increment -> old + increment }
        pendingReconnects.remove(addr)?.let { watchdogHandler.removeCallbacks(it) }
        reconnectAttempts.remove(addr)
    }

    @Synchronized private fun updateTarget(next: String) {
        val support = DeviceSupport.enhancedLease(next) ?: return
        val previous = targetAddress
        if (previous != next || targetLease != support) {
            targetGeneration++
            if (!previous.isNullOrEmpty()) cancelReconnects(previous)
            targetAddress = next
            targetLease = support
        }
    }

    @Synchronized private fun applyProfile(
        context: Context, address: String, profileId: Int, policy: Int,
        doDisconnect: Boolean, doConnect: Boolean, returnRoute: AudioReturnRouteCommand? = null
    ) = applyProfileCommand(context, address, profileId, ProfileCommand(policy, doDisconnect, doConnect,
        targetGeneration = targetGeneration, disconnectGeneration = disconnectGenerations[address.uppercase()] ?: 0L,
        returnRoute = returnRoute))

    @Synchronized private fun applyAutomaticProfile(context: Context, address: String, profileId: Int) =
        applyProfileCommand(context, address, profileId, ProfileCommand(100, false, true,
            automatic = true, epoch = reconnectEpochs[address.uppercase()] ?: 0L,
            targetGeneration = targetGeneration, disconnectGeneration = disconnectGenerations[address.uppercase()] ?: 0L))

    private fun applyProfileCommand(
        context: Context, address: String, profileId: Int, requested: ProfileCommand
    ) {
        val support = DeviceSupport.enhancedLease(address) ?: return
        val label = if (profileId == BluetoothProfile.HEADSET) "HFP" else "A2DP"
        val proxyKey = "${address.uppercase()}|$profileId"
        // Merge before limiting acquisition: the one callback must deliver the latest intent.
        val token = profileCommands.offer(address, profileId, requested) ?: return
        // 一个 (设备, profile) 同时只允许一个在飞的 proxy 请求。
        // 超时后我们把命令从队列里摘掉，可 `getProfileProxy` 的 ServiceListener 仍挂在适配器上
        // （蓝牙栈不回调时没有任何 API 能注销它）—— 不限流的话，长时间运行会越积越多。
        if (!proxyRequests.add(proxyKey)) {
            profileCommands.take(address, profileId, token)
            Log.i(TAG, "$label proxy request already pending for $address")
            return
        }
        proxyTickets[proxyKey] = token
        fun release() {
            if (proxyTickets[proxyKey] == token) {
                proxyTickets.remove(proxyKey)
                proxyRequests.remove(proxyKey)
            }
        }
        var timeout: Runnable? = null
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: BluetoothAdapter.getDefaultAdapter() ?: run {
                    profileCommands.take(address, profileId, token); release(); return
                }
            val device = adapter.getRemoteDevice(address.uppercase())
            val expire = Runnable {
                synchronized(this@BluetoothA2dpBridge) {
                release()
                if (profileCommands.take(address, profileId, token) != null) {
                    Log.w(TAG, "$label proxy request timed out (the stack never called back)")
                }
                }
            }
            timeout = expire
            watchdogHandler.postDelayed(expire, 5000L)
            val accepted = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    synchronized(this@BluetoothA2dpBridge) {
                    try {
                        watchdogHandler.removeCallbacks(expire)
                        val command = profileCommands.take(address, profileId, token) ?: return
                        // Retire this ticket even when its authorization expired; otherwise a
                        // new admitted request merges into an acquisition that already ended.
                        if (profile != profileId || !DeviceSupport.isCurrentEnhanced(support)) return
                        if (command.returnRoute?.let { !AudioReturnRouteGate.current(context, it) } == true) return
                        val positive = command.policy == 100 && !command.disconnect
                        if (positive && (command.targetGeneration != targetGeneration ||
                            command.disconnectGeneration != (disconnectGenerations[address.uppercase()] ?: 0L) ||
                            targetAddress?.let { !it.equals(address, true) } == true)) {
                            Log.i(TAG, "$label stale proxy command dropped: target changed")
                            return
                        }
                        // A keep-alive may have reached the proxy queue before the
                        // tablet joined. Only a scoped return may override that veto.
                        if (positive && command.returnRoute == null && deferSharedReconnect() &&
                            (command.automatic || profileId == BluetoothProfile.HEADSET)) return
                        if (command.automatic && (
                            command.epoch != (reconnectEpochs[address.uppercase()] ?: 0L) ||
                            isQuiet(address.uppercase(), label, android.os.SystemClock.elapsedRealtime()) ||
                            (profileId == BluetoothProfile.A2DP && peerHoldsAudioNow()) ||
                            (profileId == BluetoothProfile.HEADSET && mediaGateBlocksHfp())
                        )) {
                            Log.i(TAG, "$label stale automatic proxy command dropped")
                            return
                        }
                        val state = proxy.getConnectionState(device)
                        val currentPolicy = runCatching {
                            XposedHelpers.callMethod(proxy, "getConnectionPolicy", device) as? Int
                        }.getOrNull()
                        val plan = ProfileCommandPolicy.plan(state, currentPolicy, command)
                        var policyResult: Boolean? = null
                        val apply = {
                            policyResult = plan.policy?.let { invoke(proxy, "setConnectionPolicy", device, it) }
                            if (policyResult == true && currentPolicy != null && plan.policy != null)
                                rememberPolicy(context, address, profileId, currentPolicy, plan.policy, support)
                            if (plan.disconnect) invoke(proxy, "disconnect", device)
                            if (plan.connect) invoke(proxy, "connect", device)
                            Unit
                        }
                        val returnRoute = command.returnRoute
                        if (returnRoute == null) apply()
                        else if (!AudioReturnRouteGate.execute(context, returnRoute, apply)) return
                        // setConnectionPolicy 返回 false = 这次**根本没生效**（设备没绑定 / 适配器正在关 /
                        // 接口拒绝）。原来的日志打的是请求值 command.policy，还照旧写 applied=…，
                        // 于是失败在日志里看起来也是成功（假成功族）。
                        if (policyResult == false) {
                            Log.w(TAG, "$label setConnectionPolicy rejected by the stack: before=" +
                                state + " policy=" + plan.policy + " plan=" + plan)
                        } else {
                            Log.i(TAG, "$label applied policy=" + (plan.policy ?: command.policy) +
                                " before=" + state + " after=" + proxy.getConnectionState(device) +
                                " plan=" + plan)
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "$label apply failed", t)
                    } finally {
                        runCatching { adapter.closeProfileProxy(profile, proxy) }
                        release()
                    }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            }, profileId)
            if (!accepted) {
                watchdogHandler.removeCallbacks(expire)
                profileCommands.take(address, profileId, token)
                release()
                Log.w(TAG, "$label proxy request rejected")
            }
        } catch (t: Throwable) {
            timeout?.let { watchdogHandler.removeCallbacks(it) }
            profileCommands.take(address, profileId, token)
            release()
            Log.e(TAG, "applyProfile $label failed", t)
        }
    }

    /**
     * @return 反射调用的返回值：true/false = 宿主真的调到了并给了结果（false 表示它拒绝了）；
     *         null = 方法没找到或抛异常（调用是否生效未知）。原来返回 Unit，返回值被直接丢弃。
     */
    private fun invoke(
        proxy: BluetoothProfile,
        name: String,
        device: BluetoothDevice,
        policy: Int? = null
    ): Boolean? {
        val args: Array<Any> = if (policy != null) arrayOf(device, policy) else arrayOf(device)
        val types: Array<Class<*>> = if (policy != null) {
            arrayOf(BluetoothDevice::class.java, Int::class.javaPrimitiveType!!)
        } else {
            arrayOf(BluetoothDevice::class.java)
        }
        try {
            val m = proxy.javaClass.getMethod(name, *types)
            m.isAccessible = true
            return m.invoke(proxy, *args) as? Boolean
        } catch (t: Throwable) {
            // try superclass / declared
            try {
                var c: Class<*>? = proxy.javaClass
                while (c != null) {
                    try {
                        val m = c.getDeclaredMethod(name, *types)
                        m.isAccessible = true
                        return m.invoke(proxy, *args) as? Boolean
                    } catch (_: NoSuchMethodException) {
                        c = c.superclass
                    }
                }
            } catch (t2: Throwable) {
                Log.w(TAG, "invoke $name: ${t.message} / ${t2.message}")
            }
        }
        return null
    }
}
