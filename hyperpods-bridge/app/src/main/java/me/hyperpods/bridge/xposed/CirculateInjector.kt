package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.ModeBridgeReceiver
import me.hyperpods.bridge.service.ModeRetryPolicy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 融合设备中心那排噪声按钮的接管（2026-10-19）。
 *
 * ## 为什么要在意这张卡片
 * 状态栏二级面板里的耳机卡片是 `com.milink.card.frame.library.host.MLCard` 窗口
 * （`ty=STATUS_BAR_SUB_PANEL`，由 **Service 直接 addView**，没有 Activity）。
 * 卡片里那排「通透 / 降噪 / 关闭」对 AirPods 是**永久死键**：宿主在进入它自己的
 * `setNoiseCancelling` **之前**就被佩戴门禁拦掉，而佩戴状态来自它自己的耳机通道 ——
 * 那条 AACP 由本模块持有，所以它永远判"未佩戴"。
 *
 * ## 这版做的三件事（用户口径 2026-10-19）
 * 1. 卡片里只保留 **通透 / 自适应 / 降噪**：把原来的"关闭"格改成"降噪"、原"降噪"格改成"自适应"
 *    （用户明确：关闭模式没人用，自适应放中间、降噪放右边）；
 * 2. 三格的点击由我们接管，经 **Binder 直调**送到本模块控制服务（广播会被 MIUI 拒投）；
 * 3. **不再**往卡片里插「HyperPods 快捷设置」那一行（用户不要这个入口）。
 * 4. **宿主不画「噪声控制」时补回原来那一条**（20261024-hubrow2）：标题在上，
 *    深色圆角条里三等分「通透 / 自适应 / 降噪」。底色和圆角抄「更多设置」，
 *    格子仍用宿主的 `HeadsetSelectItemView`。点击走原来的 Binder。宿主自己
 *    又画出这一段时，补的那条自动摘掉。
 *
 * 边界：不改宿主的能力判定/设备发现/通话；只换这三格的字与点击。
 */
internal object CirculateInjector {
    private const val TAG = "HyperPods/Circulate"
    private const val HOST_PACKAGE = "com.milink.service"
    private const val HOST_ACTIVITY = "com.miui.circulate.world.CirculateWorldActivity"
    private const val CONTROL_SERVICE = "me.hyperpods.bridge.service.AirPodsControlService"
    /** 卡片里那一格的自定义 View（实测类名；字段 A:TextView / B:int / z:ImageView）。 */
    private const val CELL_CLASS = "com.miui.circulate.world.headset.ui.HeadsetSelectItemView"

    /** 用户要的三个格：左 通透 / 中 自适应 / 右 降噪。 */
    private const val LABEL_TRANSPARENCY = "通透"
    private const val LABEL_ADAPTIVE = "自适应"
    private const val LABEL_ANC = "降噪"
    /** 宿主原来那三个格里的"关闭"（要被替换掉）。 */
    private const val LABEL_OFF = "关闭"
    /** 宿主没画这一段时，补出来的小节标题。 */
    private const val SECTION_TITLE = "噪声控制"
    /** 卡片里那一行「更多设置」，补出来的行插在它上方。 */
    private const val MORE_SETTINGS = "更多设置"
    /** 我们补的那一行的标记（宿主重画时用来摘除/去重）。 */
    private const val TAG_FALLBACK_SECTION = "hyperpods_hub_noise_row"

    private var lastWiringReportAt = 0L
    private var lastWiringReport: Boolean? = null
    private class WiringReport(root: View, val api: IAirPodsControl,
        val support: DeviceSupportRegistry.Lease, val epoch: Long, val wired: Boolean) {
        val root = java.lang.ref.WeakReference(root)
    }
    private var wiringInFlight = false
    private var pendingWiring: WiringReport? = null
    private var lastWiringApi: IAirPodsControl? = null
    private fun reportWiring(root: View, wired: Boolean) {
        val api = control ?: return
        val support = ownedRoots[root] ?: return
        val epoch = ownershipEpochs[root] ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastWiringApi === api && lastWiringReport == wired && now - lastWiringReportAt < 60_000L) return
        val report = WiringReport(root, api, support, epoch, wired)
        if (wiringInFlight) { pendingWiring = report; return }
        wiringInFlight = true
        if (!binderDispatch(Runnable {
            val ok = control === api && DeviceSupport.isCurrentEnhanced(support) && runCatching {
                api.reportHostWiring(wired, me.hyperpods.bridge.service.NativeHubAvailability.report(
                    android.os.SystemClock.elapsedRealtime(), "card"))
            }.getOrDefault(false)
            handler.post {
                wiringInFlight = false
                report.root.get()?.let { current ->
                    if (control == null && ownedRoots[current] == support && ownershipEpochs[current] == epoch)
                        withdraw(current)
                    if (ok && control === api && ownedRoots[current] == support &&
                        ownershipEpochs[current] == epoch && owns(current) && isVisible(current)) {
                        lastWiringReport = wired; lastWiringApi = api
                        lastWiringReportAt = android.os.SystemClock.elapsedRealtime()
                    }
                }
                val next = pendingWiring; pendingWiring = null
                next?.root?.get()?.let { current ->
                    if (control === next.api && ownedRoots[current] == next.support &&
                        ownershipEpochs[current] == next.epoch && owns(current) && isVisible(current))
                        reportWiring(current, next.wired)
                }
            }
        })) {
            wiringInFlight = false
            Log.w(TAG, "wiring report deferred: Binder worker is full")
        }
    }

    private val installed = AtomicBoolean(false)
    private val seenSurfaces = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val reportedMiss = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val dumpedClasses = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    /** 已挂过布局监听的根视图（弱引用，随窗口回收）。 */
    private val watchedRoots = java.util.WeakHashMap<View, HubRowRecovery>()
    private val rootMisses = java.util.WeakHashMap<View, MutableSet<String>>()
    /** 已接管的格子（View → 模式值）。 */
    private val wiredCells = java.util.WeakHashMap<View, Int>()
    /** 每个根视图最近一次下发的模式（重绘时把高亮拉回正确位置）。 */
    private val lastMode = java.util.WeakHashMap<View, Int>()
    /** 用户在卡片里点击的时间点（用来给镜像轮询留一段宽限）。 */
    private val lastTapAt = java.util.WeakHashMap<View, Long>()
    private val modeOperations = java.util.WeakHashMap<View, me.hyperpods.bridge.ui.ModeOperationFeedback>()
    private class PendingModeView(
        val view: java.lang.ref.WeakReference<View>,
        val stateDescription: CharSequence?
    )
    private val modeStatusViews = java.util.WeakHashMap<View, PendingModeView>()
    /** 已挂上的镜像轮询器（每个根视图一个）。 */
    private val mirrorPollers = java.util.WeakHashMap<View, ModeMirror>()
    /** 本进程记住的"上一次已知模式"：卡片首帧来不及问 Binder 时用它把高亮定死，避免先自适应再跳。 */
    @Volatile private var lastKnownMode: Int = -1
    private val ownedRoots = java.util.WeakHashMap<View, DeviceSupportRegistry.Lease>()
    /** Revocation invalidates old controls even if the same headset session is enabled again. */
    private val ownershipEpochs = java.util.WeakHashMap<View, Long>()
    private var nextOwnershipEpoch = 0L
    // Committed reads order presentation without replacing the lifetime of user commands.
    private val admissionCommits = java.util.WeakHashMap<View, Long>()
    private var nextAdmissionRead = 0L
    private val peerCards = java.util.WeakHashMap<View, NativeHubPeerAudio>()
    private var peerSnapshotReader = NativeUiSnapshotReader.shared
    private val pendingRootTasks = java.util.WeakHashMap<View, MutableSet<Runnable>>()
    private fun postForRoot(root: View, delay: Long, action: () -> Unit): Runnable? {
        val epoch = ownershipEpochs[root] ?: return null
        lateinit var task: Runnable
        task = Runnable {
            pendingRootTasks[root]?.let { tasks ->
                tasks.remove(task)
                if (tasks.isEmpty()) pendingRootTasks.remove(root)
            }
            if (ownershipEpochs[root] == epoch && owns(root)) action()
        }
        pendingRootTasks.getOrPut(root) { mutableSetOf() }.add(task)
        handler.postDelayed(task, delay)
        return task
    }
    private var removeSupportListener: (() -> Unit)? = null
    private class Admission(val support: DeviceSupportRegistry.Lease,
        val snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot)

    private val admissionReads = java.util.WeakHashMap<View, AdmissionRead>()
    private fun matchingSnapshot(snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot?,
        support: DeviceSupportRegistry.Lease) = snapshot?.takeIf {
        it.connected && it.sessionId == support.session && it.deviceAddress.equals(support.address, true) &&
            it.textValues["model_number"] == support.model
    }

    /** Admission has no command authority. A weak, window-scoped subscription feeds main only. */
    private class AdmissionRead(root: View, val api: IAirPodsControl,
        val support: DeviceSupportRegistry.Lease, var epoch: Long?) {
        private val rootRef = java.lang.ref.WeakReference(root)
        private val wasAttached = root.isAttachedToWindow
        private var subscription: NativeUiSnapshotReader.Subscription? = null
        var needsAdmission = false
        val snapshot get() = matchingSnapshot(subscription?.snapshot, support)
        private val visibility = PageVisibilityWake(
            refresh = { subscription?.setActive(true); subscription?.request() },
            hidden = {
                subscription?.setActive(false)
                rootRef.get()?.takeIf { !it.isAttachedToWindow }?.let {
                    close()
                    if (ownedRoots.containsKey(it)) withdraw(it)
                }
            })

        fun start(root: View) {
            subscription = peerSnapshotReader.subscribe(api) { captured ->
                val current = rootRef.get() ?: run { close(); return@subscribe }
                if (admissionReads[current] !== this || control !== api || ownershipEpochs[current] != epoch) return@subscribe
                if (!DeviceSupport.isCurrentEnhanced(support) || NativeHubArt.targetAddress(current) != support.address) {
                    if (ownedRoots[current] == support) withdraw(current) else close()
                    return@subscribe
                }
                if ((wasAttached || current.isAttachedToWindow) && !isVisible(current)) return@subscribe
                if (matchingSnapshot(captured, support) != null && (needsAdmission || !ownedRoots.containsKey(current))) {
                    needsAdmission = false
                    attachTo(current, current.context, "snapshot-admission")
                }
            }
            visibility.observe(root)
        }
        fun request() = subscription?.request()
        fun close() {
            subscription?.close(); subscription = null
            visibility.clear()
            rootRef.get()?.let { if (admissionReads[it] === this) admissionReads.remove(it) }
        }
    }

    private fun readAdmission(root: View, api: IAirPodsControl?): Admission? {
        val target = NativeHubArt.targetAddress(root) ?: run {
            NativeHubTrace.record(root, "admission", "no-target"); return null
        }
        val support = DeviceSupport.enhancedLease(target) ?: run {
            NativeHubTrace.record(root, "admission", "no-lease"); return null
        }
        if (api == null) {
            NativeHubTrace.record(root, "admission", "no-binder"); return null
        }
        var read = admissionReads[root]
        if (read == null || read.api !== api || read.support != support || read.epoch != ownershipEpochs[root]) {
            read?.close()
            read = AdmissionRead(root, api, support, ownershipEpochs[root])
            admissionReads[root] = read
            read.start(root)
        }
        val snapshot = read.snapshot ?: run {
            read.needsAdmission = true
            read.request()
            NativeHubTrace.record(root, "admission", "no-matching-snapshot"); return null
        }
        read.request() // Layout consumes the last verified observation and coalesces a fresh one.
        val current = support.takeIf {
            DeviceSupport.isCurrentEnhanced(it) && NativeHubArt.targetAddress(root) == it.address
        }
        NativeHubTrace.record(root, "admission", if (current != null) "ready" else "not-current")
        return current?.let { Admission(it, snapshot) }
    }
    private fun owns(root: View): Boolean = ownedRoots[root]?.let {
        DeviceSupport.isCurrentEnhanced(it) && it.address == NativeHubArt.targetAddress(root)
    } == true
    private fun isVisible(root: View): Boolean =
        root.isAttachedToWindow && root.isShown && root.windowVisibility == View.VISIBLE
    private fun ownsCell(cell: View): Boolean {
        var view: View? = cell
        while (view != null) {
            if (ownedRoots.containsKey(view)) return owns(view)
            view = view.parent as? View
        }
        return false
    }
    private fun withdraw(root: View) {
        // Drop authority before restoring host views: reentrant hooks and old clicks stay inert.
        ownedRoots.remove(root); ownershipEpochs.remove(root)
        admissionReads.remove(root)?.close()
        cancelModeWork()
        modeConfirmations.remove(root)
        peerCards.remove(root)?.close()
        modeTapGeneration++; lastKnownMode = -1
        pendingRootTasks.remove(root)?.forEach(handler::removeCallbacks)
        synchronized(mirrorPollers) { mirrorPollers.remove(root)?.close() }
        lastMode.remove(root); lastTapAt.remove(root)
        modeOperations.remove(root)?.clear()
        showPendingMode(root, null)
        NativeDeviceArt.restoreHub(root)
        HubTwoModeRow.restore(root); removeFallbackSection(root)
        HostViewRestore.restore(root)
        wiredCells.keys.toList().filter { !ownsCell(it) }.forEach { wiredCells.remove(it); viewOrigins.remove(it) }
    }


    /** 绑定到本模块控制服务的 AIDL 句柄（每个宿主进程一份）。 */
    @Volatile private var control: IAirPodsControl? = null
    /** 当前注册是否有效；与 [activeBinding] 同时维护（既有反射回放测试读这个字段）。 */
    private val binding = AtomicBoolean(false)
    /** 当前这份绑定注册；null = 没有在途/在线注册，下一次真正用到控制通道时重新绑定。 */
    @Volatile private var activeBinding: Binding? = null
    private val bindLock = Any()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    // One process-local serial worker, eight waiting calls, no caller-runs fallback. Idle threads
    // expire; queued work holds weak Views/application contexts, never a window/Activity tree.
    private val binderExecutor = java.util.concurrent.ThreadPoolExecutor(1, 1, 30L,
        java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue<Runnable>(8),
        { task -> Thread(task, "HyperPods-hub-binder").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
    private var binderDispatch: (Runnable) -> Boolean = { task ->
        try { binderExecutor.execute(task); true }
        catch (_: java.util.concurrent.RejectedExecutionException) { false }
    }

    /**
     * 阶段 1B（2026-10-25）：让服务**推**模式变化过来，而不是每 1.2 秒在主线程上问一次。
     *
     * 服务侧 `registerCallback` 本来就有这条通道（设置页在用），融合设备中心只是没接。
     * 接上之后：推送到达 → 立刻镜像；心跳退到 5 秒一次，只负责"推送断了能自己发现"。
     *
     * 注册失败（后端没起来 / 绑定丢失）时**回落到 1.2 秒**，与改动前完全一致 ——
     * 不许因为加了推送反而更不跟手。
     */
    @Volatile private var pushRegistered = false
    private var callbackRegisteredOn: IAirPodsControl? = null
    private val pushLock = Any()
    private val pushCoalescer = me.hyperpods.bridge.ui.NotifyCoalescer()
    private var pendingPushSupport: DeviceSupportRegistry.Lease? = null
    private var pendingLinkRefresh = false
    private val pushRefresh = Runnable {
        val (link, support) = synchronized(pushLock) {
            // Release the slot before reading: events raised during this paint need another turn.
            pushCoalescer.fired()
            val request = pendingLinkRefresh to pendingPushSupport
            pendingLinkRefresh = false
            pendingPushSupport = null
            request
        }
        if (link || DeviceSupport.isCurrentEnhanced(support)) refreshRootsFromPush()
    }

    private fun requestPushMirror(support: DeviceSupportRegistry.Lease? = null) {
        synchronized(pushLock) {
            if (support == null) pendingLinkRefresh = true
            else {
                // A delayed Binder thread cannot replace a newer still-current lease.
                if (!DeviceSupport.isCurrentEnhanced(support)) return
                pendingPushSupport = support
            }
            if (pushCoalescer.request(immediate = true)) handler.post(pushRefresh)
        }
    }

    private val stateCallback = object : me.hyperpods.bridge.IAirPodsCallback.Stub() {
        override fun onStateChanged(
            connected: Boolean,
            noiseMode: Int,
            batteryLeft: Int,
            batteryRight: Int,
            batteryCase: Int,
            earDetectionEnabled: Boolean,
            conversationalAwarenessEnabled: Boolean,
            deviceName: String?,
            statusMessage: String?
        ) {
            // Callback payloads have no address/session: use them only as coalesced notifications.
            // The queued capture validates the current root lease, model, Binder and ownership epoch.
            if (!connected) { requestPushMirror(); return }
            val support = DeviceSupport.enhancedLease() ?: return
            requestPushMirror(support)
        }

        override fun onLinkState(state: Int) {
            // Production LinkTruth: 0=CONTROL_READY, 1=SYSTEM_ONLY, 2=OFFLINE.
            // Readiness already comes through onStateChanged. Only true offline needs the
            // unconditional ownership check, and even then a late callback cannot revoke a new lease.
            if (state == 2) requestPushMirror()
        }
    }

    /** Callback payloads are unscoped: coalesce a worker capture, never read Binder on main. */
    private fun refreshRootsFromPush() {
        val mirrors = synchronized(mirrorPollers) { mirrorPollers.toMap() }
        mirrors.values.forEach { mirror -> runCatching { mirror.requestFromPush() } }
        for (root in peerCards.keys.toList().filter { it !in mirrors }) {
            runCatching {
                if (!owns(root)) { if (ownedRoots.containsKey(root)) withdraw(root) }
                else if (isVisible(root)) peerCards[root]?.refresh()
            }
        }
    }

    /** 心跳拍：读一次 Binder 再镜像（推送没到 / 断连恢复时靠它）。 */
    private fun mirrorAllRoots() {
        val modeRoots = synchronized(mirrorPollers) { mirrorPollers.keys.toList() }
        for (root in modeRoots) runCatching { mirrorOnce(root) }
        // Non-ANC roots have no mode poller but still own a peer card. Refresh each root once.
        for (root in peerCards.keys.toList().filter { it !in modeRoots }) {
            runCatching {
                if (!owns(root)) { if (ownedRoots.containsKey(root)) withdraw(root) }
                else if (isVisible(root)) peerCards[root]?.refresh()
            }
        }
    }

    /**
     * 一次服务绑定的注册身份（20261112-logic-audit5）。
     *
     * 回调是**每份注册一个实例**而不是全局单例：绑定被系统判死后（`onBindingDied`，例如模块
     * 刚被覆盖安装）旧注册的迟到回调只会打到旧实例上 —— [retired] 把它们挡在门外，绝不让
     * 它们清掉或覆盖已经新建的控制通道。
     *
     * 每个实例**只 `bindService` 一次**：普通断连由系统经同一个 connection 回连，
     * 所以不需要"再绑一次"的状态机；只有被 [retire] 过的注册才需要新建一份。
     */
    private abstract class Binding(val context: Context) : android.content.ServiceConnection {
        /** 已永久撤销：解绑过，之后任何迟到回调都不再有效。 */
        @Volatile var retired = false
        /** 请求已发出、首个回调还没到 —— 只有这段窗口内超时兜底才允许撤销。 */
        @Volatile var awaitingInitialCallback = false
        /** `bindService` 已经返回：系统里有一份注册，撤销时才有东西可解（解过即清）。 */
        @Volatile var bindReturned = false
    }

    private fun newBinding(owner: Context): Binding = object : Binding(owner) {
        /** 服务返回 null binder：绑定"成功"却拿不到接口 —— 撤销注册，下一次点击重绑。 */
        override fun onNullBinding(name: android.content.ComponentName?) {
            Log.w(TAG, "control service returned a null binding")
            retire(this, "null binding")
        }

        override fun onServiceConnected(name: android.content.ComponentName?, binder: android.os.IBinder?) {
            val api = IAirPodsControl.Stub.asInterface(binder)
            // 空 binder / 已退休的旧注册都不能占用当前控制通道。
            if (api == null) {
                Log.w(TAG, "control service returned an empty binder")
                retire(this, "empty binder")
                return
            }
            if (!adopt(this, api)) return
            Log.i(TAG, "control service bound for hub taps")
            registerPush(api, this)
        }

        /**
         * 普通断连：系统会自己把连接拉回来，所以**不撤销、不解绑、也不主动重绑**，
         * 只清掉句柄；注册仍然有效，系统会通过**同一个** connection 重新 `onServiceConnected`。
         * 也正因为如此，首次绑定遗留的超时兜底从此对这份注册失效（见 [clearChannel]）。
         */
        override fun onServiceDisconnected(name: android.content.ComponentName?) {
            if (!clearChannel(this)) return
            Log.i(TAG, "control service lost; waiting for the system to reconnect on the same registration")
        }

        /** 绑定被永久判死（包被替换 / 进程不再回来）：不撤销就永远等不到重连。 */
        override fun onBindingDied(name: android.content.ComponentName?) {
            Log.w(TAG, "control service binding died; dropping it for a fresh bind on next tap")
            retire(this, "binding died")
        }
    }

    /**
     * 一次真实使用：确保手里有一份有效（或刚发出）的注册。
     *
     * 只有"既没有句柄、也没有注册"时才新建 —— 普通断连之后注册仍然有效，系统会通过同一个
     * [Binding] 回连，再 `bindService` 一次只会多留一份引用计数。判死的注册已经被 [retire]
     * 清成"没有注册"，所以下一次使用才会走到新建分支。
     */
    private fun ensureControl(context: Context) {
        val entry: Binding? = synchronized(bindLock) {
            if (control != null || activeBinding != null) return@synchronized null
            newBinding(appContext(context)).also {
                it.awaitingInitialCallback = true
                activeBinding = it
                binding.set(true)
            }
        }
        if (entry == null) return
        requestBind(entry)
    }

    /**
     * 请求系统绑定这份注册（每个 [Binding] 一生只调一次）。
     *
     * 超时/被拒都要撤销，下一次使用才能重来；而"回调抢在 `bindService` 返回之前到达"这种交错
     * 由 [retire] 二次领取处理，保证解绑恰好一次。
     */
    private fun requestBind(entry: Binding) {
        val intent = Intent().setClassName(BuildConfig.APPLICATION_ID, CONTROL_SERVICE)
        val bound = runCatching {
            entry.context.bindService(intent, entry, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        // 只有返回之后系统侧才可能有可解的东西；失败也标上，让 retire() 统一解一次
        // （没注册时 unbindService 抛 IllegalArgumentException，由 runCatching 吞掉并记类型）。
        val (retiredBeforeReturn, watchForTimeout) = synchronized(bindLock) {
            entry.bindReturned = true
            entry.retired to (!entry.retired && activeBinding === entry &&
                entry.awaitingInitialCallback && control == null)
        }
        if (!bound) {
            Log.w(TAG, "control service bind failed (will fall back to broadcast)")
            retire(entry, "bind rejected")
            return
        }
        if (retiredBeforeReturn) {
            // 回调（空 binder / onBindingDied / 超时）在 bindService 返回前就退休了这份注册：
            // 那时还没有可解的东西，现在补领一次清理 —— 解绑仍然只发生一次。
            Log.w(TAG, "control service binding was retired before bindService returned")
            retire(entry, "retired before bind returned")
            return
        }
        if (!watchForTimeout) return
        // bindService 返回 true 只代表"请求被受理"：服务进程被 MIUI 挡住起不来时永远不会有
        // onServiceConnected，注册会一直挂着 —— 之后每次点击都走不到 Binder。超时撤销这次注册。
        handler.postDelayed({
            // 只认当前这一份、且仍在等首个回调的注册：连上过（adopt）或只是普通断连过
            // （clearChannel）的注册都不再撤销，否则会把系统还会回连的有效注册撕掉。
            retire(entry, "bind timeout", onlyIfAwaiting = true)
        }, BIND_TIMEOUT_MS)
    }

    /** 这份注册拿到可用句柄：接管控制通道。已退休 / 非当前注册一律不写。 */
    private fun adopt(entry: Binding, api: IAirPodsControl): Boolean {
        synchronized(bindLock) {
            if (entry.retired || activeBinding !== entry) return false
            // 首个回调已到：超时兜底从此不再对这份注册生效（注册仍然有效）。
            entry.awaitingInitialCallback = false
            control = api
            binding.set(true)
        }
        return true
    }

    /** 断连（注册仍有效）：清句柄与推送状态，保留注册等系统回连，不主动重绑。 */
    private fun clearChannel(entry: Binding): Boolean {
        synchronized(bindLock) {
            if (entry.retired || activeBinding !== entry) return false
            // 回调已经到过：这次断连是"普通重连流程"的一部分，超时兜底无权撤销这份注册。
            entry.awaitingInitialCallback = false
            control = null
            binding.set(false)
            pushRegistered = false
            callbackRegisteredOn = null
            pushRegistration = null
        }
        return true
    }

    /**
     * 撤销这份注册：清掉它留下的一切状态并解绑；它对控制通道的写入从此无效。
     *
     * 可以被同一份注册领取两次（第一次在 `bindService` 返回前，那时无物可解），
     * 但 [Binding.bindReturned] 只让第一次之后的那次真正 `unbindService` —— 解绑恰好一次，
     * 且只清 `activeBinding === entry` 的状态，绝不误清后来新建的注册。
     */
    private fun retire(entry: Binding, reason: String, onlyIfAwaiting: Boolean = false) {
        val unbind = synchronized(bindLock) {
            if (onlyIfAwaiting && (entry.retired || activeBinding !== entry ||
                    !entry.awaitingInitialCallback || control != null)) return
            entry.retired = true
            entry.awaitingInitialCallback = false
            if (activeBinding === entry) {
                activeBinding = null
                control = null
                binding.set(false)
                pushRegistered = false
                callbackRegisteredOn = null
                pushRegistration = null
            }
            entry.bindReturned.also { entry.bindReturned = false }
        }
        if (onlyIfAwaiting) Log.w(TAG, "control service bind timed out; will retry on the next tap")
        if (unbind) {
            runCatching { entry.context.unbindService(entry) }
                .onFailure { Log.d(TAG, "control unbind skipped: ${it.javaClass.simpleName}") }
        }
        Log.i(TAG, "control registration retired ($reason)")
    }

    /** 绑定用 Application context：卡片由 Service addView，这里绝不长时间持有 Activity。 */
    private fun appContext(context: Context): Context = context.applicationContext ?: context

    private fun isHeadsetScreen(className: String): Boolean {
        if (className == HOST_ACTIVITY) return true
        val lower = className.lowercase()
        return lower.contains("circulateworld") || lower.contains("headset")
    }

    fun install(classLoader: ClassLoader? = null) {
        classLoader?.let { runCatching { NativeHubArt.install(it, { control }, ::ensureControl) }
            .onFailure { Log.d(TAG, "hub art hook deferred: ${it.javaClass.simpleName}") } }
        if (!installed.compareAndSet(false, true)) return
        var ok = 0
        try {
            XposedHelpers.findAndHookMethod(Activity::class.java, "onPostResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.packageName != HOST_PACKAGE) return
                    val name = activity.javaClass.name
                    if (seenSurfaces.add(name)) Log.i(TAG, "hub activity seen: $name")
                    if (!isHeadsetScreen(name)) return
                    val decor = activity.window?.decorView ?: return
                    runCatching { ensureWatcher(decor, activity, "activity") }
                        .onFailure { Log.d(TAG, "layout watcher unavailable: ${it.message}") }
                }
            })
            ok++
            Log.i(TAG, "hook=ok Activity.onPostResume")
        } catch (t: Throwable) {
            Log.i(TAG, "hook=miss Activity.onPostResume (${t.javaClass.simpleName})")
        }
        // 卡片窗口（Service 直接 addView，没有 Activity）—— 这是真机上的主要一页。
        ok += installWindowHooks()
        if (ok == 0) {
            installed.set(false)
            Log.w(TAG, "circulate injector skipped (no hook available)")
        } else {
            Log.i(TAG, "hub noise takeover installed build=" + FeatureUiInjector.BUILD_MARK)
        }
    }

    private fun installWindowHooks(): Int {
        val clazz = try {
            XposedHelpers.findClass("android.view.WindowManagerImpl", null)
        } catch (t: Throwable) {
            Log.i(TAG, "hook=miss WindowManagerImpl.addView (class not found: ${t.javaClass.simpleName})")
            return 0
        }
        var ok = 0
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val view = param.args.firstOrNull() as? View ?: return
                val context = view.context ?: return
                if (context.packageName != HOST_PACKAGE) return
                val cls = view.javaClass.name
                if (seenSurfaces.add("window:" + cls)) Log.i(TAG, "hub window seen: $cls")
                runCatching { ensureWatcher(view, context, "window") }
                    .onFailure { Log.d(TAG, "window watcher unavailable: ${it.message}") }
            }
        }
        for (types in listOf(
            arrayOf<Class<*>>(View::class.java, ViewGroup.LayoutParams::class.java),
            arrayOf<Class<*>>(
                View::class.java,
                ViewGroup.LayoutParams::class.java,
                android.view.Display::class.java
            )
        )) {
            val sig = types.joinToString(", ") { it.simpleName }
            try {
                XposedHelpers.findAndHookMethod(clazz, "addView", *types, hook)
                ok++
                Log.i(TAG, "hook=ok WindowManagerImpl.addView ($sig)")
            } catch (t: Throwable) {
                Log.i(TAG, "hook=miss WindowManagerImpl.addView ($sig) (${t.javaClass.simpleName})")
            }
        }
        return ok
    }

    /**
     * 在宿主画字/画图标的入口把内容换掉：
     * - `setToolText(text)`：把「降噪」改成「自适应」、把「关闭」改成「降噪」（**中格=自适应、右格=降噪**）；
     * - `setToolIcon(icon)`：先只记日志（图标是宿主按自己的类型字段选的，下一版再按日志换）。
     *
     * 为什么必须在源头改：宿主每次刷新都会重新调 `setToolText`，直接改 TextView 会被覆盖 ——
     * 用户看到的就是"关闭的字没变"。
     */
    private fun ensureCellHooks(classLoader: ClassLoader) {
        if (!cellHooks.compareAndSet(false, true)) return
        val cls = runCatching { XposedHelpers.findClass(CELL_CLASS, classLoader) }.getOrNull()
        if (cls == null) {
            cellHooks.set(false)
            Log.i(TAG, "cell hook=miss $CELL_CLASS (class not found in this process)")
            return
        }
        var textHooks = 0
        for (m in cls.declaredMethods.filter { it.name == "setToolText" }) {
            runCatching {
                de.robv.android.xposed.XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val raw = param.args.firstOrNull()
                        if (raw !is CharSequence) return
                        val remapped = remapToolText(param.thisObject, raw.toString())
                        if (remapped != null) {
                            param.args[0] = remapped
                            Log.i(TAG, "tool text remapped '$raw' -> '$remapped'")
                        }
                    }

                    /**
                     * 实测这个类的 `setToolText` 是 `(int)`（宿主字符串资源 id），
                     * 不是 CharSequence —— 旧 hook 对真机永远不命中，宿主每刷新一次就把
                     * 「降噪 / 关闭」写回去。这里在它设完字之后按资源原文再改一次。
                     */
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val raw = param.args.firstOrNull() as? Int ?: return
                        val cell = param.thisObject as? View ?: return
                        val ctx = cell.context ?: return
                        val original = runCatching { ctx.resources.getString(raw) }.getOrNull() ?: return
                        val remapped = remapToolText(param.thisObject, original) ?: return
                        setCellLabel(cell, remapped)
                    }
                })
                textHooks++
            }.onFailure { Log.i(TAG, "cell hook=miss setToolText (${it.javaClass.simpleName})") }
        }
        var iconHooks = 0
        for (m in cls.declaredMethods.filter { it.name == "setToolIcon" }) {
            runCatching {
                de.robv.android.xposed.XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val type = intFieldOf(param.thisObject)
                        val arg = param.args.firstOrNull()
                        val ctx = (param.thisObject as? View)?.context
                        val name = if (arg is Int) {
                            runCatching { ctx?.resources?.getResourceEntryName(arg) }.getOrNull()
                        } else null
                        val typeName = runCatching { ctx?.resources?.getResourceEntryName(type) }.getOrNull()
                        Log.i(
                            TAG,
                            "tool icon type=$type($typeName) arg=$arg($name)"
                        )
                    }

                    /**
                     * 宿主每次刷新都会重设图标 —— 设完立刻把我们的那两格改回来，
                     * 否则"自适应"格会退回降噪图标、"降噪"格会退回关闭图标。
                     */
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cell = param.thisObject as? View ?: return
                        val ctx = cell.context ?: return
                        if (!ownsCell(cell)) return
                        val label = labelOf(cell) ?: return
                        applyCellIcon(ctx, label, cell)
                    }
                })
                iconHooks++
            }.onFailure { Log.i(TAG, "cell hook=miss setToolIcon (${it.javaClass.simpleName})") }
        }
        Log.i(TAG, "cell hooks: setToolText=$textHooks setToolIcon=$iconHooks")
        cellHooksActive = textHooks > 0
        if (!cellHooksActive) cellHooks.set(false)
    }

    /** 源头 hook 是否已装上（只影响是否还要额外直接改 TextView；两条路都幂等）。 */
    @Volatile private var cellHooksActive = false

    /** 每个**格子自己**第一次被设置时的原文（按对象记，不能按类型——实测那个 int 字段是图标资源 id）。 */
    private val viewOrigins =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, String>())

    private fun remapToolText(view: Any, text: String): String? {
        if (view !is View || !ownsCell(view)) return null
        if (twoModeModel(view)) HubTwoModeRow.forcedLabel(view)?.let { return it }
        val trimmed = text.trim()
        val original = viewOrigins.getOrPut(view) { trimmed }
        return when (NoiseRowLabels.modeFor(original)) {
            NoiseMode.NOISE_CANCELLATION -> localizedLabel(view.context, "mode_adaptive", LABEL_ADAPTIVE)
            NoiseMode.OFF -> localizedLabel(view.context, "mode_anc", LABEL_ANC)
            else -> null
        }
    }

    /** 只用于日志：那个混淆成单字母的 int 字段实测是**图标资源 id**，不是模式枚举。 */
    private fun intFieldOf(view: Any): Int {
        val f = view.javaClass.declaredFields.firstOrNull { it.type == Int::class.javaPrimitiveType }
            ?: return -1
        return runCatching {
            f.isAccessible = true
            f.getInt(view)
        }.getOrDefault(-1)
    }

    private val cellHooks = AtomicBoolean(false)

    private fun ensureWatcher(root: View, context: Context, source: String) {
        NativeHubTrace.record(root, "watcher", source)
        DeviceSupport.install(context)
        if (removeSupportListener == null) removeSupportListener = DeviceSupport.onChanged {
            ownedRoots.keys.toList().filter { !owns(it) }.forEach(::withdraw)
            // A support-state event can arrive without another layout on this same card.
            watchedRoots.keys.toList().filter(::isVisible).forEach { view ->
                runCatching { attachTo(view, view.context, "support-state") }
                    .onFailure { reportRootMiss(view, "support:${it.javaClass.simpleName}") }
            }
        }
        runCatching { NativeHubArt.install(context.classLoader, { control }, ::ensureControl) }
        // 宿主每格的字是它自己调 setToolText 画的：只改 TextView 会被下一次刷新覆盖，
        // 所以顺手在**源头**把 hook 装上（类拿不到就退回"只改文本"的老路）。
        runCatching { ensureCellHooks(context.classLoader) }
            .onFailure { Log.d(TAG, "cell hooks unavailable: ${it.message}") }
        synchronized(watchedRoots) {
            if (watchedRoots.containsKey(root)) return
            watchedRoots[root] = HubRowRecovery(root,
                recognized = { HubNoiseRow.isHeadsetCard(it) },
                attempt = { view ->
                    val ctx = view.context
                    if (ctx !is Activity || (!ctx.isFinishing && !ctx.isDestroyed)) {
                        runCatching { attachTo(view, ctx, source) }
                            .onFailure { reportRootMiss(view, "attach:${it.javaClass.simpleName}") }
                    }
                },
                detached = { view -> withdraw(view) })
        }
    }

    /** 一次布局之后要做的事：改字、接管点击、按最后下发的模式拉高亮。 */
    private fun attachTo(root: View, context: Context, source: String) {
        // Explicit host preparation before attachment remains valid; hidden live windows wait.
        val wasAttached = root.isAttachedToWindow
        if (wasAttached && !isVisible(root)) return
        // The host never owns a free App control: access must be granted before any capture/mutation.
        if (!SystemEnhancementGate.isEnabled(context)) {
            if (ownedRoots.containsKey(root)) withdraw(root)
            reportRootMiss(root, "entitlement")
            return
        }
        if (ownedRoots.containsKey(root) && !owns(root)) withdraw(root)
        val api = control
        val observedEpoch = ownershipEpochs[root]
        val readTicket = ++nextAdmissionRead
        val admission = readAdmission(root, api)
        // A failed old query cannot withdraw a newer binding or a reentrant admission.
        if (control !== api || ownershipEpochs[root] != observedEpoch ||
            (admissionCommits[root] ?: 0L) > readTicket) return
        if ((wasAttached || root.isAttachedToWindow) && !isVisible(root)) return
        admissionCommits[root] = readTicket
        if (admission == null) { ensureControl(context); return }
        val support = admission.support
        if (ownedRoots[root] != null && ownedRoots[root] != support) withdraw(root)
        HostViewRestore.capture(root)
        if (ownedRoots[root] == null) ownershipEpochs[root] = ++nextOwnershipEpoch
        ownedRoots[root] = support
        val epoch = ownershipEpochs[root]
        admissionReads[root]?.epoch = epoch
        ensurePeerCard(root, support)
        // Peer audio is independent of ANC; non-ANC AirPods keep the host's mode row unchanged.
        if (!me.hyperpods.bridge.protocol.AirPodsModels.of(support.model).supports(
                me.hyperpods.bridge.protocol.Capability.LISTENING_MODE)) return
        HubTwoModeRow.restore(root)
        // 我们自己补的那一行里也有「噪声控制」标题，别把它当成宿主画的（否则会先删再补）。
        val title = findSectionTitle(root)
        var cells: List<Pair<String, View>>
        if (title != null) {
            // 宿主自己画了这一段：用它的；顺手把我们上次补的那一行摘掉，避免出现两组。
            val container = title.parent as? ViewGroup ?: return
            // 两路都做：hook 负责"宿主之后每次重画都改"（根治），restyleCells 立刻改**当前这一帧**
            // —— 否则要等宿主下一次刷新才看到新字。
            restyleCells(container)
            cells = collectModeCells(container)
            if (!HubNoiseRow.complete(cells)) {
                reportWiring(root, false)
                reportRootMiss(root, "host-cells-incomplete")
                return
            }
            removeFallbackSection(root)
            applyCellIcons(context, cells)
        } else {
            // 20261024-hubrow2：这一版宿主不再画「噪声控制」。
            // 补回标题加一条圆角条，三格仍是宿主自己的格子。
            val section = ensureFallbackSection(root, source) ?: run {
                return
            }
            cells = collectModeCells(section)
            if (!HubNoiseRow.complete(cells)) {
                reportWiring(root, false)
                reportRootMiss(root, "fallback-cells-incomplete")
                return
            }
        }
        if (twoModeModel(root)) {
            val off = runCatching { context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
                .getDrawable(R.drawable.ic_mode_off) }.getOrNull()
            cells = HubTwoModeRow.apply(cells, off)
            if (cells.isEmpty()) return
        }
        val freshCells = cells.any { wiredCells[it.second] != NoiseRowLabels.modeFor(it.first) }
        wireCells(root, context, cells, source)
        NativeHubTrace.record(root, "cells", "count=${cells.size} wired=${cells.all { wiredCells.containsKey(it.second) }}")
        reportWiring(root, cells.isNotEmpty() && cells.all { wiredCells.containsKey(it.second) })
        if (admissionCommits[root] != readTicket) return
        if (control !== api || ownershipEpochs[root] != epoch || !owns(root)) {
            if (ownershipEpochs[root] == epoch) withdraw(root)
            return
        }
        // Paint an already authenticated admission; no layout turn waits for a fresh Binder read.
        val withinTapGrace = android.os.SystemClock.elapsedRealtime() - (lastTapAt[root] ?: 0L) < MIRROR_TAP_GRACE_MS
        val initial = if (withinTapGrace || !freshCells) lastMode[root] ?: -1 else initialMode(root, admission.snapshot)
        if (initial in 0..3) {
            lastMode[root] = initial
            mirrorSelection(cells, initial)
        }
        startMirrorPoll(root)
    }

    private fun ensurePeerCard(root: View, support: DeviceSupportRegistry.Lease) {
        val epoch = ownershipEpochs[root] ?: return
        runCatching {
            peerCards.getOrPut(root) {
                NativeHubPeerAudio(root, support,
                    owns = { view -> ownershipEpochs[view] == epoch && owns(view) },
                    control = { control }, reader = peerSnapshotReader)
            }.refresh()
        }.onFailure { reportRootMiss(root, "peer-audio:${it.javaClass.simpleName}") }
    }

    /**
     * 把宿主原来的「通透 / 降噪 / 关闭」改成用户要的「通透 / 自适应 / 降噪」。
     *
     * **关键（真机教训）**：这个容器里其实有**两组**格子（一组可见、一组隐藏/预加载），
     * 早先按标签去重（`associate`）只改到其中一组 → 屏幕上那组没变，用户看到"字没改"。
     * 这里仅接管当前可见的完整一组；预加载组等显示后再接管，不能和可见组混算。
     * 先对快照里的原「降噪」改成「自适应」，再把原「关闭」改成「降噪」。
     */
    private fun restyleCells(container: ViewGroup) {
        val cells = collectModeCells(container)
        if (cells.isEmpty()) return
        // 不用容器级 `any { 自适应 }` 守卫：这个容器里可能"先填一组、之后又补一组"（331 行的注释
        // 自己就记着有两组格子）。已有一格被改成「自适应」就整体 return，会让后补进来的格子保留
        // 宿主的原文案（「关闭」回来了），而 collectModeCells 会把它接成 NoiseMode.OFF ——
        // 点下去下发用户明确要去掉的关闭模式。改为逐格判断：还有『关闭』或『降噪』就继续改。
        val offCells = cells.filter { NoiseRowLabels.modeFor(it.first) == NoiseMode.OFF }.map { it.second }
        val ancCells = cells.filter { NoiseRowLabels.modeFor(it.first) == NoiseMode.NOISE_CANCELLATION }.map { it.second }
        if (offCells.isEmpty() && ancCells.isEmpty()) return // 全都改过了
        if (offCells.isEmpty() || ancCells.isEmpty()) {
            reportMiss("restyle:cells-missing")
            return
        }
        val adaptiveLabel = localizedLabel(container.context, "mode_adaptive", LABEL_ADAPTIVE)
        val ancLabel = localizedLabel(container.context, "mode_anc", LABEL_ANC)
        for (cell in ancCells) setCellLabel(cell, adaptiveLabel)
        for (cell in offCells) setCellLabel(cell, ancLabel)
        Log.i(TAG, "noise row relabelled (${cells.size} cells): 通透 / 自适应 / 降噪")
        (ancCells + offCells).take(2).forEach { dumpCellOnce(it) }
    }

    /** 在格子里找到原来那个文字并替换。返回是否真的改了。 */
    private fun setCellLabel(cell: View, text: String): Boolean {
        val target = findDescendantTextView(cell) ?: return false
        if (target.text?.toString() == text) return true
        target.text = text
        return true
    }

    private fun findDescendantTextView(root: View): TextView? {
        if (root is TextView) {
            val t = root.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && NoiseRowLabels.modeFor(t) != null) return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findDescendantTextView(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    /**
     * 换图标（用户口径 2026-10-19）：中格用**我们自己的"自适应"图标**，右格换成**宿主原生的降噪图标**
     * （原来降噪那格的图标随文字一起挪到右边），左格通透不动。
     *
     * 宿主的图标是 28dp 矢量、主色 #ff3482ff、选中/未选中走 `state_selected` 选择器；
     * 公共包使用自有几何图标，并通过同一 state_selected 取宿主的蓝/白色。
     */
    private fun applyCellIcons(context: Context, cells: List<Pair<String, View>>) {
        for ((label, cell) in cells) applyCellIcon(context, label, cell)
    }

    @Volatile private var cachedModuleContext: Context? = null
    @Volatile private var cachedTransparencyResId = -1
    @Volatile private var cachedNoiseCancelResId = -1
    private val imageFieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Any>()
    private val NO_IMAGE_FIELD = Any()

    private fun moduleContext(context: Context): Context {
        cachedModuleContext?.let { return it }
        return context.createPackageContext(BuildConfig.APPLICATION_ID, 0).also { cachedModuleContext = it }
    }

    private fun applyCellIcon(context: Context, label: String, cell: View) {
        val image = imageViewOf(cell) ?: return
        when (NoiseRowLabels.modeFor(label)) {
            NoiseMode.OFF -> runCatching {
                image.setImageDrawable(moduleContext(context).getDrawable(R.drawable.ic_mode_off))
            }
            NoiseMode.TRANSPARENCY -> {
                val resId = cachedTransparencyResId.takeIf { it >= 0 } ?: runCatching {
                    context.resources.getIdentifier(
                        "headset_transparency_selector", "drawable", HOST_PACKAGE
                    )
                }.getOrDefault(0).also { cachedTransparencyResId = it }
                if (resId != 0) runCatching {
                    image.setImageResource(resId)
                    image.isSelected = cell.isSelected
                    image.refreshDrawableState()
                }
            }
            NoiseMode.ADAPTIVE -> runCatching {
                val moduleContext = moduleContext(context)
                image.setImageDrawable(
                    loadHubAdaptiveIcon(moduleContext, night = NightMode.isNight(context))
                )
                // 新 drawable 立刻按当前选中态取色（子 View 的 state 不会自动跟随格子）。
                image.isSelected = cell.isSelected
                image.refreshDrawableState()
            }.onFailure { Log.d(TAG, "adaptive icon: ${it.message}") }
            NoiseMode.NOISE_CANCELLATION -> {
                val resId = cachedNoiseCancelResId.takeIf { it >= 0 } ?: runCatching {
                    context.resources.getIdentifier(
                        "headset_noise_cancel_selector", "drawable", HOST_PACKAGE
                    )
                }.getOrDefault(0).also { cachedNoiseCancelResId = it }
                if (resId != 0) runCatching {
                    image.setImageResource(resId)
                    image.isSelected = cell.isSelected
                    image.refreshDrawableState()
                }
            }
            else -> Unit // 通透保持宿主原样
        }
    }

    /** 格子里那个图标控件（实测字段名 z，类型 ImageView）。 */
    private fun imageViewOf(cell: View): android.widget.ImageView? {
        val cached = imageFieldCache.computeIfAbsent(cell.javaClass) { clazz ->
            clazz.declaredFields.firstOrNull {
                android.widget.ImageView::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true } ?: NO_IMAGE_FIELD
        }
        val field = cached as? java.lang.reflect.Field ?: return null
        return runCatching {
            field.get(cell) as? android.widget.ImageView
        }.getOrNull()
    }

    private fun labelOf(cell: View): String? =
        findDescendantTextView(cell)?.text?.toString()?.trim()


    private fun wireCells(
        root: View,
        context: Context,
        cells: List<Pair<String, View>>,
        source: String
    ) {
        val support = ownedRoots[root] ?: return
        val epoch = ownershipEpochs[root] ?: return
        var newlyWired = 0
        for ((label, cell) in cells) {
            val mode = NoiseRowLabels.modeFor(label) ?: continue
            // 宿主每次刷新都可能重设自己格子的 OnClickListener（它的文字/图标也是每次重设的）。
            // 原先 `wiredCells[cell] == mode` 就 continue：监听被顶掉后永不重装，三格变回死键。
            // setOnClickListener 是幂等的，每次都装，代价可忽略。
            cell.isClickable = true
            cell.setOnClickListener {
                if (ownershipEpochs[root] == epoch && ownedRoots[root] == support && owns(root))
                    onNativeModeTap(root, context, mode, cells)
            }
            if (wiredCells[cell] != mode) {
                wiredCells[cell] = mode
                newlyWired++
            }
        }
        if (newlyWired > 0) {
            Log.i(
                TAG,
                "native noise row wired ($source): " +
                    cells.joinToString { "${it.first}=${it.second.javaClass.simpleName}" }
            )
        }
        runCatching { ensureControl(context) }
            .onFailure { Log.d(TAG, "control bind deferred: ${it.message}") }
    }

    /** Reuse admission for the first frame; a missing mode retains the existing known value. */
    private fun initialMode(root: View, snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot): Int {
        currentModeWork?.takeIf { currentModeRoot(it) === root }?.let {
            showPendingMode(root, it.mode)
            return it.mode
        }
        val shared = modeOperations.getOrPut(root) { me.hyperpods.bridge.ui.ModeOperationFeedback() }
            .observe(snapshot, android.os.SystemClock.uptimeMillis())
        showPendingMode(root, shared?.mode?.takeIf { shared.pending })
        val live = if (shared != null) shared.mode else snapshot.intValues["noise_mode"]
        if (live != null && live in 0..3) {
            lastKnownMode = live
            return live
        }
        return lastKnownMode
    }

    /** 每次点击递增；延迟重试只认自己那一代，避免旧意图事后覆盖新选择。 */
    @Volatile private var modeTapGeneration = 0

    /** 绑定超时：`bindService` 返回 true 但服务起不来时，onServiceConnected 永远不会来。 */
    private const val BIND_TIMEOUT_MS = 4_000L
    /** 异步接受之后多久去读真值确认（服务端对握手中的请求返回 OK、真实结果走回调）。 */
    private const val MODE_CONFIRM_CHECK_MS = 2_000L

    private fun toast(root: View, context: Context, message: String) {
        postForRoot(root, 0) {
            runCatching { android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }

    private fun onNativeModeTap(
        root: View,
        context: Context,
        mode: Int,
        cells: List<Pair<String, View>>
    ) {
        if (!owns(root)) return
        // A click supersedes this host's old retry even when the Binder is currently gone.
        val generation = ++modeTapGeneration
        cancelModeWork()
        modeConfirmations.remove(root)
        val token = java.util.UUID.randomUUID().toString()
        // 没有控制通道时**不要先把高亮画成选中**：广播按本文件自己的注释会被 MIUI 的用户态
        // 拉起限制挡掉，而唯一能纠正高亮的镜像轮询又因为 control 为空直接 return ——
        // 假选中会永久留着，用户点了既没反应也没提示。
        if (control == null) {
            ensureControl(context)
            fallbackBroadcast(context, mode)
            toast(root, context, UiCopy.modeStandbyRetry(context))
            return
        }
        lastMode[root] = mode
        lastKnownMode = mode
        lastTapAt[root] = android.os.SystemClock.elapsedRealtime()
        mirrorSelection(cells, mode)
        showPendingMode(root, mode)
        // 每次点击是一个新意图。旧的重试链必须作废，否则它会在几秒后把耳机扳回先点的模式。
        applyMode(root, context, mode, generation, token)
    }

    /**
     * 让卡片跟着**别处**的模式变化一起更新（用户 2026-10-19：在设置页/App 里切了，卡片不跟）。
     *
     * 为什么必须轮询：卡片是宿主自己的视图，它只会在自己的点击里改高亮；而"真正的模式"由我们
     * 的 AACP 会话掌握（设置页注入、App、耳机按键都会改它）。宿主那条通道被我们接管后，
     * 它不会再自己刷新，所以由我们每 1.2 秒问一次控制服务再镜像回去。
     *
     * 点卡片后 1.5 秒内不镜像：避免服务状态还没回来时把用户刚点的高亮又拽回去。
     */
    private fun startMirrorPoll(root: View) {
        val mirror = synchronized(mirrorPollers) {
            if (mirrorPollers.containsKey(root)) return
            ModeMirror(root).also { mirrorPollers[root] = it }
        }
        mirror.observe(root)
    }

    /** Visibility owns presentation work; accepted mode requests keep their existing lifetime. */
    private class ModeMirror(root: View) : Runnable {
        private val rootRef = java.lang.ref.WeakReference(root)
        private var pushSubscription: NativeUiSnapshotReader.Subscription? = null
        private var pushApi: IAirPodsControl? = null
        private var pushSupport: DeviceSupportRegistry.Lease? = null
        private var pushEpoch: Long? = null
        private val visibility: PageVisibilityWake = PageVisibilityWake(
            refresh = { handler.removeCallbacks(this); run() },
            hidden = { handler.removeCallbacks(this); clearPushSubscription() })

        fun observe(root: View) = visibility.observe(root)

        private fun clearPushSubscription() {
            pushSubscription?.close()
            pushSubscription = null
            pushApi = null; pushSupport = null; pushEpoch = null
        }

        fun requestFromPush() {
            val view = rootRef.get() ?: run { close(); return }
            if (mirrorPollers[view] !== this) return
            if (!owns(view)) { if (ownedRoots.containsKey(view)) withdraw(view); return }
            if (!isVisible(view)) { clearPushSubscription(); return }
            val api = control ?: run { ensureControl(view.context); return }
            val support = ownedRoots[view] ?: return
            val epoch = ownershipEpochs[view] ?: return
            if (pushApi !== api || pushSupport != support || pushEpoch != epoch) {
                clearPushSubscription()
                pushApi = api; pushSupport = support; pushEpoch = epoch
                // Only immutable Binder data is captured on the worker. This closure holds a
                // weak root and revalidates the entire lifetime on main before touching a View.
                pushSubscription = peerSnapshotReader.subscribe(api) { captured ->
                    val current = rootRef.get()
                    if (current != null && mirrorPollers[current] === this && pushApi === api &&
                        pushSupport == support && pushEpoch == epoch) {
                        val snapshot = matchingSnapshot(captured, support)
                        paintModeSnapshot(current, api, support, epoch, snapshot)
                    }
                }
            }
            // Invalidate a capture already in flight; the reader keeps one bounded dirty follow-up.
            pushSubscription?.changed()
            pushSubscription?.request()
            // The same physical Binder/reader shares this capture with the independent peer card.
            peerCards[view]?.refresh()
        }

        fun close() {
            handler.removeCallbacks(this)
            clearPushSubscription()
            visibility.clear()
            rootRef.get()?.let { view -> synchronized(mirrorPollers) {
                if (mirrorPollers[view] === this) mirrorPollers.remove(view)
            } }
        }

        override fun run() {
            val view = rootRef.get()
            if (view == null || !view.isAttachedToWindow || !owns(view) || mirrorPollers[view] !== this) {
                close()
                return
            }
            if (!isVisible(view)) {
                visibility.resume() // Observe a missed window-hide edge before waiting for recovery.
                return
            }
            runCatching { mirrorOnce(view) }
            if (mirrorPollers[view] === this)
                handler.postDelayed(this, HubMirrorPolicy.pollIntervalMs(pushRegistered))
        }
    }

    private fun mirrorOnce(root: View) {
        if (!owns(root)) { if (ownedRoots.containsKey(root)) withdraw(root); return }
        if (!isVisible(root)) return
        if (HubTwoModeRow.has(root) != twoModeModel(root)) attachTo(root, root.context, "model-profile")
        val api = control
        if (api == null) {
            // 没有控制通道就读不到真值：请服务重绑一次，别让高亮一直停在一个没人能纠正的状态。
            ensureControl(root.context)
            showPendingMode(root, null)
            return
        }
        // Heartbeat and push share the reader's single in-flight capture and bounded dirty bit.
        mirrorPollers[root]?.requestFromPush()
    }

    /** Render only an authenticated capture whose root, binding and ownership epoch still match. */
    private fun paintModeSnapshot(root: View, api: IAirPodsControl, support: DeviceSupportRegistry.Lease,
        epoch: Long, snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot?) {
        if (!owns(root)) {
            if (ownedRoots.containsKey(root)) withdraw(root)
            NativeDeviceArt.restoreHub(root)
            return
        }
        if (control !== api || ownedRoots[root] != support || ownershipEpochs[root] != epoch || !isVisible(root)) return
        val since = android.os.SystemClock.elapsedRealtime() - (lastTapAt[root] ?: 0L)
        if (snapshot == null) NativeDeviceArt.restoreHub(root)
        else NativeDeviceArt.hub(root, api, verified = support)
        if (control !== api || ownershipEpochs[root] != epoch || !owns(root) || !isVisible(root)) return
        val feedback = modeOperations.getOrPut(root) { me.hyperpods.bridge.ui.ModeOperationFeedback() }
        val shared = feedback.observe(snapshot, android.os.SystemClock.uptimeMillis())
        val sending = currentModeWork?.takeIf { currentModeRoot(it) === root }
        showPendingMode(root, sending?.mode ?: shared?.mode?.takeIf { shared.pending })
        confirmModeSnapshot(root, snapshot)
        // A preceding queued write's shared operation cannot undo a newer still-dispatching tap.
        if (sending != null && me.hyperpods.bridge.backend.SharedModeOperation.from(snapshot)?.token != sending.token) return
        if (shared == null && since < MIRROR_TAP_GRACE_MS) return
        feedback.takeFailure()?.let { failure ->
            val reason = when (failure) {
                me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.UNCONFIRMED -> ModeSelectionPolicy.Failure.UNCONFIRMED
                me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.SEND_FAILED -> ModeSelectionPolicy.Failure.SEND_FAILED
            }
            toast(root, root.context, UiCopy.modeFailure(root.context, reason))
        }
        val mode = if (shared != null) shared.mode ?: -1 else snapshot?.intValues?.get("noise_mode") ?: -1
        if (mode !in 0..3) return
        lastKnownMode = mode
        if (lastMode[root] == mode) return
        val cells = mirrorCells(root)
        if (cells.isEmpty()) return
        lastMode[root] = mode
        mirrorSelection(cells, mode)
        Log.i(TAG, "card mirror: mode=$mode (changed elsewhere)")
    }

    /** Preserve read-screen status without changing normal selection or host row height. */
    private fun showPendingMode(root: View, mode: Int?) {
        val previous = modeStatusViews[root]
        val cell = if (mode in 0..3)
            mirrorCells(root).firstOrNull { NoiseRowLabels.modeFor(it.first) == mode }?.second
        else null
        if (previous?.view?.get() !== cell || cell == null) {
            previous?.view?.get()?.let {
                androidx.core.view.ViewCompat.setStateDescription(it, previous.stateDescription)
            }
            modeStatusViews.remove(root)
        }
        if (cell == null) return
        modeStatusViews.getOrPut(root) {
            PendingModeView(java.lang.ref.WeakReference(cell),
                androidx.core.view.ViewCompat.getStateDescription(cell))
        }
        val label = ModuleStrings.resolve(root.context, when (mode) {
            0 -> "mode_off"
            1 -> "mode_anc"
            2 -> "mode_transparency"
            else -> "mode_adaptive"
        })
        val text = ModuleStrings.resolve(root.context, "notification_card_pending", label)
        androidx.core.view.ViewCompat.setStateDescription(cell, text)
    }

    /**
     * 下发模式：**优先直接 Binder 调我们的控制服务**。
     * 广播会被 MIUI 的用户态拉起限制挡掉（`process is not permitted to auto start`），只作兜底。
     */
    private class ModeWork(root: View, val api: IAirPodsControl, val support: DeviceSupportRegistry.Lease,
        val epoch: Long, val mode: Int, val generation: Int, val token: String, val attempt: Int) {
        val root = java.lang.ref.WeakReference(root)
        @Volatile var cancelled = false
        var task: Runnable? = null
        var timeout: Runnable? = null
        fun canCall() = !cancelled && generation == modeTapGeneration && control === api &&
            DeviceSupport.isCurrentEnhanced(support)
    }
    private var currentModeWork: ModeWork? = null
    private const val MODE_BINDER_WAIT_MS = 8_000L
    private class ModeConfirmation(val api: IAirPodsControl, val support: DeviceSupportRegistry.Lease,
        val epoch: Long, val generation: Int, val mode: Int)
    private val modeConfirmations = java.util.WeakHashMap<View, ModeConfirmation>()

    /** Main-thread check, both between capture/write and before any result reaches a card. */
    private fun currentModeRoot(work: ModeWork): View? {
        if (currentModeWork !== work || !work.canCall()) return null
        val root = work.root.get() ?: return null
        return root.takeIf { it.isAttachedToWindow && owns(it) && ownedRoots[it] == work.support &&
            ownershipEpochs[it] == work.epoch }
    }
    private fun cancelModeWork() {
        val work = currentModeWork ?: return
        currentModeWork = null
        work.cancelled = true
        work.task?.let(binderExecutor::remove)
        work.timeout?.let { timeout ->
            handler.removeCallbacks(timeout)
            work.root.get()?.let { pendingRootTasks[it]?.remove(timeout) }
        }
    }

    private fun applyMode(
        root: View,
        context: Context,
        mode: Int,
        generation: Int,
        token: String,
        attempt: Int = 0,
        prior: Int? = null,
        support: DeviceSupportRegistry.Lease? = ownedRoots[root]
    ) {
        if (!owns(root) || support != ownedRoots[root] || generation != modeTapGeneration) {
            Log.i(TAG, "native noise tap: mode=$mode superseded by a newer tap")
            return
        }
        val api = control
        if (api == null) {
            ensureControl(context)
            // An old retry cannot turn into a fresh broadcast intent after Binder loss.
            if (prior == null) fallbackBroadcast(context, mode)
            else {
                lastMode[root] = -1
                toast(root, context, UiCopy.modeStandbyRetry(context))
            }
            return
        }
        val lease = support ?: return
        val epoch = ownershipEpochs[root] ?: return
        cancelModeWork()
        val work = ModeWork(root, api, lease, epoch, mode, generation, token, attempt)
        currentModeWork = work
        admissionReads[root]?.snapshot?.let { cached ->
            modeOperations.getOrPut(root) { me.hyperpods.bridge.ui.ModeOperationFeedback() }
                .begin(cached, token, mode, android.os.SystemClock.uptimeMillis())
        }
        showPendingMode(root, mode)
        // A stuck synchronous transaction cannot be interrupted. Expire only its UI authority;
        // never retry an unknown write outcome or claim success, and drop any eventual old result.
        work.timeout = postForRoot(root, MODE_BINDER_WAIT_MS) {
            finishMode(work, AirPodsResult.ERR_NOT_READY)
        }
        val capture = Runnable {
            if (!work.canCall()) return@Runnable
            val target = DeviceSupport.snapshot(api, lease)
            handler.post captureResult@{
                val current = currentModeRoot(work) ?: return@captureResult
                if (target == null) { finishMode(work, AirPodsResult.ERR_NOT_READY); return@captureResult }
                modeOperations.getOrPut(current) { me.hyperpods.bridge.ui.ModeOperationFeedback() }
                    .begin(target, token, mode, android.os.SystemClock.uptimeMillis())
                // Revalidate the window/card identity on main after the potentially blocked read,
                // before sending the original physical session's scoped command on the worker.
                val send = Runnable {
                    if (!work.canCall()) return@Runnable
                    val code = runCatching {
                        api.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.encode(
                            me.hyperpods.bridge.backend.ScopedNoiseModeEdit(target.deviceAddress, target.sessionId,
                                mode, token, prior != null)))
                    }.getOrDefault(AirPodsResult.ERR_NOT_READY)
                    handler.post { finishMode(work, code) }
                }
                work.task = send
                if (!binderDispatch(send)) finishMode(work, AirPodsResult.ERR_NOT_READY)
            }
        }
        work.task = capture
        if (!binderDispatch(capture)) finishMode(work, AirPodsResult.ERR_NOT_READY)
    }

    private fun finishMode(work: ModeWork, code: Int) {
        val root = currentModeRoot(work) ?: run {
            if (currentModeWork === work) cancelModeWork()
            return
        }
        val context = root.context
        val mode = work.mode; val generation = work.generation; val token = work.token
        val attempt = work.attempt; val support = work.support
        cancelModeWork()
        val feedback = modeOperations.getOrPut(root) { me.hyperpods.bridge.ui.ModeOperationFeedback() }
        Log.i(TAG, "native noise tap: mode=$mode binder code=$code attempt=$attempt")
        val delay = ModeRetryPolicy.nextDelayMs(attempt, code)
        feedback.complete(token, code == AirPodsResult.OK)
        if (delay != null) {
            postForRoot(root, delay) {
                applyMode(root, context, mode, generation, token, attempt + 1, code, support)
            }
        } else if (code == AirPodsResult.OK) {
            // 服务端对"已连接但握手未完成"的请求是**异步接受**的（返回 OK、真实结果走状态回调），
            // 不能把 OK 当终态。宽限期后读一次真值，不一致就明说 —— 否则用户只看到
            // "闪一下又变回去"，没有任何解释。
            postForRoot(root, MODE_CONFIRM_CHECK_MS) {
                if (!owns(root) || support != ownedRoots[root] || generation != modeTapGeneration) return@postForRoot
                modeConfirmations[root] = ModeConfirmation(work.api, support, work.epoch, generation, mode)
                mirrorOnce(root)
            }
        } else {
            // 重试用尽：高亮已经先画上去了，这里让镜像轮询立刻按真实模式纠正，并说明原因。
            Log.w(TAG, "native noise tap failed: mode=$mode code=$code")
            // The snapshot channel may be blocked behind the same write. Revert to this binding's
            // last authenticated physical reading (or no selection), never leave a failed intent
            // looking confirmed while waiting for another Binder result.
            val confirmed = admissionReads[root]?.takeIf { it.api === work.api && it.support == support &&
                it.epoch == work.epoch }?.snapshot?.intValues?.get("noise_mode")?.takeIf { it in 0..3 }
            lastMode[root] = confirmed ?: -1
            lastKnownMode = confirmed ?: -1
            lastTapAt[root] = 0L
            showPendingMode(root, null)
            mirrorSelection(mirrorCells(root), confirmed ?: -1)
            mirrorOnce(root)
            val message = when (code) {
                AirPodsResult.ERR_NOT_CONNECTED, AirPodsResult.ERR_NOT_READY -> UiCopy.modeStandbyRetry(context)
                else -> UiCopy.scopedFailure(context, code)
            }
            toast(root, context, message)
        }
    }

    private fun confirmModeSnapshot(root: View, snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot?) {
        val confirmation = modeConfirmations[root] ?: return
        if (control !== confirmation.api || ownedRoots[root] != confirmation.support ||
            ownershipEpochs[root] != confirmation.epoch || modeTapGeneration != confirmation.generation) {
            modeConfirmations.remove(root); return
        }
        if (snapshot == null) return
        modeConfirmations.remove(root)
        if (me.hyperpods.bridge.backend.SharedModeOperation.from(snapshot) != null) return
        val confirmed = snapshot.intValues["noise_mode"] ?: return
        if (confirmed in 0..3 && confirmed != confirmation.mode) {
            val context = root.context
            Log.w(TAG, "native noise tap unconfirmed: asked=${confirmation.mode} confirmed=$confirmed")
            toast(root, context, UiCopy.modeUnconfirmed(context))
        }
    }

    private fun fallbackBroadcast(context: Context, mode: Int) {
        ensureControl(context)
    }

    /**
     * 注册状态推送（阶段 1B）。失败不抛：`pushRegistered` 保持 false，
     * 心跳就继续走 1.2 秒的老节奏 —— 降级路径与改动前完全一致。
     *
     * Binder 调用（`registerCallback`）必须在锁外做，但**结果写回要在 `bindLock` 里复核**：
     * 这次调用期间宿主可能已经退休了 [entry] 并新建了另一份注册，旧结果不许覆盖新状态。
     */
    private class PushRegistration(val api: IAirPodsControl, val entry: Binding)
    private var pushRegistration: PushRegistration? = null
    private fun registerPush(api: IAirPodsControl, entry: Binding) {
        if (callbackRegisteredOn === api && pushRegistered) return
        if (pushRegistration?.let { it.api === api && it.entry === entry } == true) return
        val registration = PushRegistration(api, entry)
        pushRegistration = registration
        if (!binderDispatch(Runnable {
            if (entry.retired || activeBinding !== entry || control !== api) return@Runnable
            val ok = runCatching { api.registerCallback(stateCallback); true }.getOrDefault(false)
            handler.post { completePushRegistration(registration, ok) }
        })) completePushRegistration(registration, false)
    }
    private fun completePushRegistration(registration: PushRegistration, ok: Boolean) {
        val api = registration.api; val entry = registration.entry
        // ⚠️ 状态从 HubMirrorPolicy.fromAttempt() 派生，注入器只做赋值：
        // 任何分支都无法"假装注册成功"（第一版 if/else 各赋一次，变异逃过了守卫）。
        val state = HubMirrorPolicy.fromAttempt(ok)
        val current = synchronized(bindLock) {
            if (entry.retired || activeBinding !== entry || control !== api || pushRegistration !== registration) false
            else {
                pushRegistration = null
                pushRegistered = state.registered
                callbackRegisteredOn = if (state.callbackBound) api else null
                true
            }
        }
        if (!current) {
            // The shared callback carries no View/context; remove a late registration from a
            // replaced physical channel on the same bounded worker, not from the host main.
            if (ok && control?.asBinder() !== api.asBinder()) binderDispatch(Runnable {
                // Reconnects can create a new proxy for the same physical Binder/callback slot.
                if (control?.asBinder() !== api.asBinder()) runCatching { api.unregisterCallback(stateCallback) }
            })
            Log.w(TAG, "state push result dropped: control channel was replaced while registering")
            return
        }
        if (ok) {
            Log.i(TAG, "state push registered; mirror heartbeat relaxed to " + HubMirrorPolicy.POLL_WITH_PUSH_MS + "ms")
        } else {
            Log.w(TAG, "state push unavailable; mirror keeps " + HubMirrorPolicy.POLL_WITHOUT_PUSH_MS + "ms polling")
        }
    }

    /**
     * 把选中态镜像到宿主自己的格子上（两个状态位都设，覆盖不同 selector 写法）。
     *
     * **图标是子 View**：`isSelected` 不会自动下发到子 View，所以还要把格子里的 ImageView
     * 也设上 —— 否则我们那个"选中蓝 / 未选中白"的选择器永远停在白色。
     */
    private fun mirrorSelection(cells: List<Pair<String, View>>, mode: Int) {
        for ((label, cell) in cells) {
            val selected = NoiseRowLabels.modeFor(label) == mode
            if (cell.isSelected != selected || cell.isActivated != selected) {
                cell.isSelected = selected
                cell.isActivated = selected
                runCatching { cell.refreshDrawableState() }
            }
            imageViewOf(cell)?.let { image ->
                if (image.isSelected != selected) {
                    image.isSelected = selected
                    runCatching { image.refreshDrawableState() }
                }
            }
        }
    }

    private fun findSectionTitle(root: View): View? =
        HubNoiseRow.findHostSectionTitle(root, TAG_FALLBACK_SECTION)

    /**
     * 推送与心跳镜像共用的找格子入口（20261028-hubmirror1）。
     *
     * [findSectionTitle] 会跳过我们补的那一行，而当前宿主恰好不画「噪声控制」——
     * 只认宿主标题的话，补行场景下镜像永远找不到格子，卡片高亮不再跟随别处的切换。
     */
    private fun mirrorCells(root: View): List<Pair<String, View>> {
        if (twoModeModel(root)) HubTwoModeRow.cells(root).takeIf { it.isNotEmpty() }?.let { return it }
        val hostTitle = findSectionTitle(root)
        val fallback = (root as? ViewGroup)?.findViewWithTag<View>(TAG_FALLBACK_SECTION) as? ViewGroup
        val container = when (HubMirrorPolicy.mirrorTarget(hostTitle != null, fallback != null)) {
            HubMirrorPolicy.MirrorTarget.HOST -> hostTitle?.parent as? ViewGroup
            HubMirrorPolicy.MirrorTarget.FALLBACK -> fallback
            HubMirrorPolicy.MirrorTarget.NONE -> null
        } ?: return emptyList()
        return collectModeCells(container)
    }

    private fun ownedModel(root: View): me.hyperpods.bridge.protocol.AirPodsModel? {
        var view: View? = root
        while (view != null) {
            val support = ownedRoots[view]
            if (support != null) return me.hyperpods.bridge.protocol.AirPodsModels.of(support.model)
            view = view.parent as? View
        }
        return null
    }

    private fun twoModeModel(root: View): Boolean = ownedModel(root)?.transparency == false

    private fun collectModeCells(container: ViewGroup): List<Pair<String, View>> {
        return HubNoiseRow.modeCells(container, if (container.tag == TAG_FALLBACK_SECTION) null else TAG_FALLBACK_SECTION)
    }

    private fun localizedLabel(context: Context, key: String, fallback: String): String {
        val resolved = ModuleStrings.resolve(context, key)
        return if (resolved.isBlank() || resolved == key) fallback else resolved
    }

    /**
     * 宿主不再画「噪声控制」时，把原来那一条补在「更多设置」上方。
     * 格子必须用宿主自己的 [CELL_CLASS]；造不出来就整行不插。
     */
    private fun ensureFallbackSection(root: View, source: String): ViewGroup? {
        val ctx = root.context
        val defaultOrder = listOf(LABEL_TRANSPARENCY, LABEL_ADAPTIVE, LABEL_ANC)
        val labels = listOf(
            localizedLabel(ctx, "hub_mode_transparency", defaultOrder[0]),
            localizedLabel(ctx, "mode_adaptive", defaultOrder[1]),
            localizedLabel(ctx, "mode_anc", defaultOrder[2]),
        )
        val placed = HubNoiseRow.place(
            root = root,
            sectionTitle = localizedLabel(ctx, "sec_noise_control", SECTION_TITLE),
            moreSettings = localizedLabel(ctx, "sec_more", MORE_SETTINGS),
            volumeLabel = localizedLabel(ctx, "row_volume", "音量"),
            labels = labels,
            tag = TAG_FALLBACK_SECTION,
            onMiss = { reportRootMiss(root, it) },
        ) { cellContext, label ->
            val cell = newHostCell(cellContext) ?: return@place null
            val labelView = labelTextViewOf(cell) ?: return@place null
            labelView.text = label
            applyCellIcon(cellContext, label, cell)
            cell.isClickable = true
            cell.isSelected = false
            cell
        } ?: return null
        if (placed.created) {
            Log.i(TAG, "noise row injected ($source): ${labels.joinToString(" / ")} above more-settings")
        }
        return placed.section
    }

    /** 宿主又画了原生那一段时，把我们补的行摘掉，避免同一张卡出现两组模式按钮。 */
    private fun removeFallbackSection(root: View) {
        if (HubNoiseRow.remove(root, TAG_FALLBACK_SECTION)) {
            Log.i(TAG, "host rendered its own noise row; fallback removed")
        }
    }

    /**
     * 用宿主自己的格子类构造一个空格子（图标 + 文字由我们填）。
     * 依次尝试 (Context)、(Context, AttributeSet)、(Context, AttributeSet, int)。
     */
    private fun newHostCell(context: Context): View? {
        val cls = runCatching {
            XposedHelpers.findClass(CELL_CLASS, context.classLoader)
        }.getOrNull() ?: return null
        val signatures = arrayOf(
            arrayOf(Context::class.java),
            arrayOf(Context::class.java, android.util.AttributeSet::class.java),
            arrayOf(
                Context::class.java,
                android.util.AttributeSet::class.java,
                Int::class.javaPrimitiveType
            ),
        )
        val arguments = arrayOf(
            arrayOf<Any?>(context),
            arrayOf(context, null),
            arrayOf(context, null, 0),
        )
        for (i in signatures.indices) {
            val ctor = runCatching { cls.getConstructor(*signatures[i]) }.getOrNull() ?: continue
            val view = runCatching { ctor.newInstance(*arguments[i]) as View }.getOrNull()
            if (view != null) return view
        }
        Log.w(TAG, "fallback cell unavailable")
        return null
    }

    /** 宿主格子里的文字控件（实测字段名 A）。 */
    private fun labelTextViewOf(cell: View): TextView? = runCatching {
        val field = cell.javaClass.declaredFields.firstOrNull {
            TextView::class.java.isAssignableFrom(it.type)
        } ?: return@runCatching null
        field.isAccessible = true
        field.get(cell) as? TextView
    }.getOrNull()

    /**
     * 一次性把格子类的字段/方法打进日志：图标是宿主自定义 View 自己画的，
     * 想连图标一起换（"自适应"目前还是降噪图标）需要知道它按哪个字段选图。
     */
    private fun dumpCellOnce(cell: View) {
        val cls = cell.javaClass
        if (!dumpedClasses.add(cls.name)) return
        val fields = runCatching {
            cls.declaredFields.joinToString { "${it.name}:${it.type.simpleName}" }
        }.getOrDefault("?")
        val methods = runCatching {
            cls.declaredMethods.map { it.name }.distinct().joinToString(",")
        }.getOrDefault("?")
        Log.i(TAG, "cell ${cls.simpleName} fields=[$fields] methods=[$methods]")
    }

    private fun reportMiss(why: String) {
        if (reportedMiss.add(why)) Log.i(TAG, "noise row: miss ($why)")
    }

    private fun reportRootMiss(root: View, why: String) {
        NativeHubTrace.record(root, "miss", why)
        if (rootMisses.getOrPut(root) { mutableSetOf() }.add(why)) {
            Log.i(TAG, "noise row: miss root=${System.identityHashCode(root)} ($why)")
        }
    }
    // 阶段 1B：间隔与宽限期搬到 HubMirrorPolicy（纯判据，单测覆盖）。
    // 老常量保留成别名，免得别处引用断掉 —— 但真正的判据只在那一个地方。
    private const val MIRROR_POLL_MS = HubMirrorPolicy.POLL_WITHOUT_PUSH_MS
    private const val MIRROR_TAP_GRACE_MS = HubMirrorPolicy.TAP_GRACE_MS
}

internal const val HUB_ADAPTIVE_SELECTED_COLOR: Int = 0xff3482ff.toInt()
internal const val HUB_ADAPTIVE_UNSELECTED_DARK: Int = 0xffffffff.toInt()
internal const val HUB_ADAPTIVE_UNSELECTED_LIGHT: Int = 0x99000000.toInt()

internal fun hubAdaptiveUnselectedColor(night: Boolean): Int =
    if (night) HUB_ADAPTIVE_UNSELECTED_DARK else HUB_ADAPTIVE_UNSELECTED_LIGHT

/** Keep the adaptive glyph legible on both dark and light host cards and mirror its selected colour. */
internal fun loadHubAdaptiveIcon(
    moduleContext: Context,
    night: Boolean = NightMode.isNight(moduleContext)
): Drawable? =
    moduleContext.getDrawable(R.drawable.hp_hub_adaptive_selector)?.mutate()?.apply {
        if (!night) setTintList(ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(HUB_ADAPTIVE_SELECTED_COLOR, hubAdaptiveUnselectedColor(night))
        ))
    }
