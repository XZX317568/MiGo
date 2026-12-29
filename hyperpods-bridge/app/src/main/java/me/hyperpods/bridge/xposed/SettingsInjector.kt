package me.hyperpods.bridge.xposed

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.service.HostWiringReportPolicy
import me.hyperpods.bridge.xposed.HostViewQuery.activityDecor
import me.hyperpods.bridge.xposed.HostViewQuery.collectText
import me.hyperpods.bridge.xposed.HostViewQuery.findByTag
import me.hyperpods.bridge.xposed.HostViewQuery.findContextFrom
import me.hyperpods.bridge.xposed.HostViewQuery.findField
import me.hyperpods.bridge.xposed.HostViewQuery.findFirstImageView
import me.hyperpods.bridge.xposed.HostViewQuery.findFirstTextView
import me.hyperpods.bridge.xposed.HostViewQuery.findViewByIdName
import me.hyperpods.bridge.xposed.HostViewQuery.findViewByIdNameRec
import me.hyperpods.bridge.xposed.HostViewQuery.getFieldAny
import me.hyperpods.bridge.xposed.HostViewQuery.getFieldView
import me.hyperpods.bridge.xposed.NativeModeRowPainter.applyAdaptiveLabel
import me.hyperpods.bridge.xposed.NativeModeRowPainter.cloneNativeModeItem
import me.hyperpods.bridge.xposed.NativeModeRowPainter.copyViewBasics
import me.hyperpods.bridge.xposed.NativeModeRowPainter.createFallbackItem
import me.hyperpods.bridge.xposed.NativeModeRowPainter.deepCloneView
import me.hyperpods.bridge.xposed.NativeModeRowPainter.dp
import me.hyperpods.bridge.xposed.NativeModeRowPainter.reorderToAppleLayout
import me.hyperpods.bridge.xposed.NativeModeRowPainter.resetRowAlpha
import me.hyperpods.bridge.xposed.NativeModeRowPainter.resetViewAlpha
import me.hyperpods.bridge.xposed.NativeModeRowPainter.resolveAdaptiveLabel
import me.hyperpods.bridge.xposed.NativeModeRowPainter.resolvePluginColor
import me.hyperpods.bridge.xposed.NativeModeRowPainter.resolvePluginInteger
import me.hyperpods.bridge.xposed.NativeModeRowPainter.setSystemDrawable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HyperOS AirPods 功能页（plugin JavaActivity / MiuiAirpodsFragment）已-3 个原生模式：
 * closeAnc / openAnc / transport- *
 * 补第 4 项「自适应」，并把 **4 个模式点-* 全部-HyperPods AACP（系统原生命令对 AirPods 往往无效）- */
object SettingsInjector {

    private const val TAG = "HyperPods/Xposed"
    private const val JAVA_ACTIVITY = HostAnchors.JAVA_ACTIVITY
    private const val AIRPODS_FRAGMENT = HostAnchors.AIRPODS_FRAGMENT
    private const val ANC_CONTROLLER = HostAnchors.ANC_CONTROLLER

    private const val ADAPTIVE_TAG = "hyperpods_native_adaptive_v2"
    private const val WIRED_TAG = "hyperpods_mode_wired_v1"

    // 2026-10-10 setTag 的 key 具名化（原为字面量 0x20A10001 / 0x20A10002，非颜色）
    private const val TAG_WIRED = 0x20A10001
    private const val TAG_SELECTED = 0x20A10002
    private const val TAG_STRENGTH_LAYOUT = 0x20A10003

    // 2026-10-10 深色选中外环色具名化（原为字面量 0xFF0073DD.toInt()）
    private val NIGHT_RING_COLOR = 0xFF0073DD.toInt()

    /** How many distinct id names the fromRoot diagnostic prints, and it prints them once only. */
    private const val ID_NAME_SAMPLE = 40

    @Volatile
    private var fromRootDiagDone = false
    private const val SERVICE_CLASS = "me.hyperpods.bridge.service.AirPodsControlService"
    private const val SERVICE_ACTION = "me.hyperpods.bridge.action.BIND_CONTROL"

    /**
     * AncController native codes (from decompile) -ONLY pass 0/1/2/3 to system updateView.
     * NEVER use NoiseMode constants (0..3) interchangeably: NoiseMode.ADAPTIVE=3 == ANC_TRANSPARENT!
     */
    private const val ANC_ON = 1           // 降噪
    private const val ANC_OFF = 2          // 关闭
    private const val ANC_TRANSPARENT = 3  // 通-    /** Our 4th mode -must NOT be passed to AncController.updateView */
    private const val UI_ADAPTIVE = 100

    /**
     * UI optimism is bounded: one debounce window plus the protocol confirmation timeout.
     * No report, including Transparency, may keep a failed selection pending forever.
     */
    private const val PENDING_GIVE_UP_MS = me.hyperpods.bridge.ListeningModePresentation.GRACE_MS

    /** Delay before re-asserting our painted mode after a system repaint. */
    private const val REASSERT_DELAY_MS = 120L

    /** Resolve the package that owns this injected build; never cross-bind an older install. */
    private val servicePackages = listOf(me.hyperpods.bridge.ModuleContract.APPLICATION_ID)

    /** Guard: our callUpdateView must not re-enter inject -applySelectionUi (ANR). */
    private val paintingUi = AtomicBoolean(false)

    @Volatile
    private var control: IAirPodsControl? = null

    @Volatile private var snapshotSubscription: NativeUiSnapshotReader.Subscription? = null
    private var snapshotReader = NativeUiSnapshotReader.shared
    private val uiSnapshot get() = snapshotSubscription?.snapshot

    private var pageSupport: DeviceSupportRegistry.Lease? = null
    private data class StrengthWriteAccess(
        val epoch: Long, val support: DeviceSupportRegistry.Lease, val api: IAirPodsControl
    )
    @Volatile private var strengthWriteAccess: StrengthWriteAccess? = null
    private var removeSupportListener: (() -> Unit)? = null
    private val ownedRows = java.util.WeakHashMap<ViewGroup, DeviceSupportRegistry.Lease>()
    private val controllerSupports = java.util.WeakHashMap<Any, DeviceSupportRegistry.Lease>()
    private val pageControllers = java.util.WeakHashMap<android.app.Activity, java.lang.ref.WeakReference<Any>>()
    private val loggedMissingAncLoaders = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    private fun bindSupport(ctx: Context) {
        DeviceSupport.install(ctx)
        if (removeSupportListener == null) removeSupportListener = DeviceSupport.onChanged {
            if (!DeviceSupport.isCurrentEnhanced(pageSupport)) {
                val hadAdaptiveState = pageSupport != null || ownedRows.isNotEmpty() ||
                    controllerSupports.isNotEmpty() || strengthWriteAccess != null
                pageSupport = null
                if (hadAdaptiveState) withdrawAdaptive()
            }
            snapshotSubscription?.request()
            refreshCurrentPage()
            val reportCtx = boundContext?.applicationContext
            if (reportCtx != null && control != null &&
                SystemEnhancementGate.isEnabled(reportCtx)
            ) {
                runCatching { reportHostWiringToService(reportCtx) }
            }
        }
    }
    private fun withdrawAdaptive() {
        strengthWriteAccess = null
        strengthEpoch++; selectionSeq++
        adaptiveStrength.release(); clearPendingMode()
        ownedRows.keys.toList().forEach { row ->
            findByTag(row, ADAPTIVE_TAG)?.let { (it.parent as? ViewGroup)?.removeView(it) }
            HostViewRestore.restore(row)
            row.setTag(TAG_STRENGTH_LAYOUT, null)
        }
        ownedRows.clear()
        controllerSupports.clear()
        mainHandler.removeCallbacksAndMessages(null)
        pendingEnsureAdaptive = null
        deferredPageRefresh = null
        lastUiAncCode = -1; lastSyncedNoiseMode = -1
    }
    private fun authorized(controller: Any? = lastController): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        if (pagePaused) return false
        val activity = pageActivity?.takeUnless { it.isDestroyed || it.isFinishing } ?: return false
        if (controller != null && (controller !== lastController || !controllerOnPage(controller, activity))) return false
        val address = (if (controller != null) controllerTarget(controller) else DeviceSupport.target(activity))
            ?: return false
        val support = DeviceSupport.enhancedLease(address) ?: return false
        val captured = controller?.let { controllerSupports[it] }
        if (captured != null && captured != support) return false
        if (pageSupport != null && pageSupport != support) return false
        if (!hasCurrentSnapshot(support)) return false
        pageSupport = support
        strengthWriteAccess = control?.let { StrengthWriteAccess(strengthEpoch, support, it) }
        if (controller != null) controllerSupports[controller] = support
        return true
    }
    private fun hasCurrentSnapshot(support: DeviceSupportRegistry.Lease): Boolean {
        val state = uiSnapshot ?: return false
        return state.connected && state.deviceAddress.equals(support.address, true) &&
            state.sessionId == support.session && state.textValues["model_number"] == support.model &&
            AirPodsModels.of(support.model).supports(Capability.LISTENING_MODE)
    }
    /** Drag writes run off-main; only the main thread may grant page/view ownership. */
    private fun strengthControl(): IAirPodsControl? {
        val access = strengthWriteAccess ?: return null
        if (access.epoch != strengthEpoch || !DeviceSupport.isCurrentEnhanced(access.support) ||
            !hasCurrentSnapshot(access.support)) return null
        return access.api
    }
    private fun captureRow(row: ViewGroup) {
        val support = pageSupport ?: return
        HostViewRestore.capture(row, restoreChildOrder = true); ownedRows[row] = support
    }
    /** Retain the native candidate before readiness; authorization checks its target later. */
    private fun observeController(controller: Any): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val candidate = java.lang.ref.WeakReference(controller)
            controllerHandler.post {
                val current = candidate.get() ?: return@post
                if (observeController(current) && current === lastController) refreshCurrentPage()
            }
            // The native invocation has returned by delivery time. Never defer its args
            // or continue any of the hook's page/UI work on the constructor's worker.
            return false
        }
        val ctx = findContextFrom(controller) ?: return false
        val activity = controllerActivity(controller) ?: (ctx as? android.app.Activity) ?: pageActivity ?: return false
        if (activity.isDestroyed || activity.isFinishing) return false
        val previous = pageControllers[activity]?.get()
        // A late callback from the old, detached tree must not replace the current controller.
        if (previous !== controller && previous != null && controllerOnPage(previous, activity) &&
            !controllerOnPage(controller, activity)) return false
        pageControllers[activity] = java.lang.ref.WeakReference(controller)
        // Constructors can precede onResume. Keep the candidate, but only the page lifecycle
        // can switch the active Activity; a controller callback cannot resurrect an old page.
        if (activity !== pageActivity) return false
        bindSupport(ctx)
        if (lastController !== controller) {
            withdrawAdaptive()
            pageSupport = null
            lastController = controller
            scheduleInjectFromController(controller)
        }
        ensureService(ctx.applicationContext)
        return true
    }

    private fun controllerActivity(controller: Any): android.app.Activity? =
        getFieldAny(controller, "mActivity") as? android.app.Activity

    /** The real controller stores its target in mActivity's Intent. Conflicts fail closed. */
    private fun controllerTarget(controller: Any): String? {
        val direct = listOf("mDevice", "mBluetoothDevice", "mDeviceMacAddress", "mAddress", "address")
            .mapNotNull { name ->
                val value = getFieldAny(controller, name)
                DeviceSupportRegistry.address(if (value is String) value else DeviceSupport.target(value))
            }.toSet()
        if (direct.size > 1) return null
        val activity = controllerActivity(controller) ?: return direct.singleOrNull()
        val target = DeviceSupport.target(activity) ?: return null
        return target.takeIf { direct.isEmpty() || direct.single() == it }
    }

    private fun controllerOnPage(controller: Any, activity: android.app.Activity): Boolean {
        val owner = controllerActivity(controller)
        if (owner != null && owner !== activity) return false
        val view = getFieldView(controller, "mAncOff") ?: getFieldView(controller, "mAncOn")
            ?: getFieldView(controller, "mAncTransparent") ?: return false
        return view.isAttachedToWindow && view.rootView === activity.window?.decorView
    }

    private fun refreshCurrentPage() {
        if (pageActivity == null) return
        val controller = lastController
        if (controller != null) {
            if (authorized(controller)) injectAdaptiveFromController(controller, allowSync = true)
        } else {
            val decor = currentDecorView() ?: return
            if (authorized(null)) injectAdaptiveFromRoot(decor, pageActivity ?: return)
        }
    }

    @Volatile private var strengthEpoch = 0L
    private val adaptiveStrength = NativeAdaptiveStrength(
        control = { strengthControl() }, mode = { currentDisplayNoiseMode() },
        session = { strengthEpoch to uiSnapshot?.deviceAddress.orEmpty() },
        snapshot = { uiSnapshot },
        beforeWrite = { snapshotSubscription?.changed() },
        afterWrite = { snapshotSubscription?.request() },
        // 三态：确认不允许才收起「关闭」格（OI-K82/K173）。缓存由 allowOffTriState 负责。
        offAllowed = { allowOffTriState() },
        modePending = { currentDisplayNoiseModePending() }
    )

    /**
     * Last link state the service reported. Disconnection cancels optimistic UI state;
     * device operations are never queued for a future connection.
     */
    @Volatile
    private var lastConnected: Boolean = false
    /** 0 = 控制在线，1 = 仅系统连接（控制待命），2 = 真未连接。 */
    @Volatile private var linkState: Int = 2
    /** 这个进程是否已经为"设置页在前台"记过一次（配对调用，防漏减）。 */
    @Volatile private var uiSurfaceTracked = false

    @Volatile
    private var bound = false
    private var boundContext: Context? = null
    private var rebindAttempts = 0
    private var pendingRebind: Runnable? = null
    @Volatile private var pagePaused = false
    /**
     * 这个进程还要不要控制通道。**回调是否有效只由它决定**（见 [connection]）。
     *
     * 原来 onServiceConnected 的第一句是「boundContext 为空就直接 return」—— 而
     * 旧版 onServiceDisconnected 会先把 boundContext 置 null：服务进程重启后，框架自己补的那次
     * onServiceConnected 就被当成"已经释放"丢掉，可 500ms 重试又把 bound 置回 true，
     * 于是 `control == null && bound == true` 卡死，ensureService 首行直接 return，
     * 用户点模式只会看到一句「控制连接中」，直到退出重进设置页。
     */
    @Volatile private var bindingActive = false
    private var pageActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    /**
     * 当前注入页的 Activity —— **弱引用**（2026-10-17 daily11，OI-K28）。
     *
     * 注入代码常驻在 `com.android.settings` 进程里，强持有 Activity 等于把那棵视图树
     * （含所有 ImageView / RecyclerView / drawable）钉在静态字段上，页面退出后要等进程结束才放。
     * 弱引用不会延长生命周期：可见时框架自己持有强引用，读出来就是活的；页面销毁后自动变 null。
     */
    private val pageActivity: android.app.Activity?
        get() = pageActivityRef?.get()

    private fun setPageActivity(activity: android.app.Activity?) {
        pageActivityRef = activity?.let { java.lang.ref.WeakReference(it) }
    }

    /**
     * Last AncController instance for re-inject after UI refresh.
     *
     * ⚠ 2026-10-20 审查 S3：这里原来是**强引用**。注入代码常驻在 `com.android.settings` 进程里，
     * 强持有 AncController 等于把它背后的那棵视图树（所有 ImageView / RecyclerView / drawable）
     * 钉死在静态字段上 —— 退出页面后要等**进程结束**才释放。
     * 同一个文件里的 `pageActivity` 早就是弱引用了（见上方 :120-130 的注释），这里当初漏了。
     *
     * 弱引用不改变任何判据语义：所有用到它的地方（含 `lastController === controller` 这种
     * 对象同一性比较）读出来的仍是同一个实例；页面销毁后自动变 null，与 `:2244` 的显式清理一致。
     */
    @Volatile
    private var lastControllerRef: java.lang.ref.WeakReference<Any>? = null

    private var lastController: Any?
        get() = lastControllerRef?.get()
        set(value) {
            lastControllerRef = value?.let { java.lang.ref.WeakReference(it) }
        }

    @Volatile
    private var lastEnsureAt = 0L

    /** OI-K167：宿主接线上报的节流（60 秒），避免每次页面恢复都打 Binder/写盘。 */
    @Volatile
    private var lastHostWiringReportAt = 0L
    /** OI-K167：上一次上报的 wired（状态变化要立刻纠正，不受 60 秒节流限制）。 */
    @Volatile
    private var lastHostWiringReportedOk: Boolean? = null

    /** Bumps on every mode click; stale delayed UI updates must no-op. */
    @Volatile
    private var selectionSeq: Int = 0

    /** Last UI selection (ANC code): 1/2/3 native, 4 adaptive. */
    @Volatile
    private var lastUiAncCode: Int = -1

    /** Cached from live native mode TextViews so Adaptive matches them exactly. */
    @Volatile
    private var cachedTextColorSelected: Int = 0xFF0D84FF.toInt()

    @Volatile
    private var cachedTextColorUnselected: Int = 0xFF8C93B0.toInt()

    /** Last noise mode we applied to AncController UI (from headset or user). */
    @Volatile
    private var lastSyncedNoiseMode: Int = -1

    /** Last mode the service actually reported; a repeated value is not news. */
    @Volatile
    private var lastReportedNoiseMode: Int = -1

    /** Latest mode from a generation-checked background snapshot. */
    @Volatile
    private var latestReportedNoiseMode: Int = -1

    /**
     * Optimistic user selection the headset has not confirmed yet. While it is set an
     * unchanged service report must not repaint the row - that snap-back is exactly what
     * made fast taps look like "no response".
     */
    @Volatile
    private var pendingNoiseMode: Int? = null
    private var pendingNoiseModeAt = 0L
    private val modeOperations = me.hyperpods.bridge.ui.ModeOperationFeedback()

    private val mainHandler = Handler(Looper.getMainLooper())
    // Native controller events survive withdrawal of the previous page's paint work.
    private val controllerHandler = Handler(Looper.getMainLooper())

    private val pendingExpiry = Runnable {
        if (pageActivity != null && pendingNoiseMode != null) consumeServiceState()
    }

    private fun beginPendingMode(mode: Int) {
        pendingNoiseMode = mode
        pendingNoiseModeAt = android.os.SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(pendingExpiry)
        mainHandler.postDelayed(pendingExpiry, PENDING_GIVE_UP_MS)
        FeatureUiInjector.refreshListeningPresentation()
    }

    private fun clearPendingMode() = clearPendingMode(true)

    private fun clearPendingMode(clearOperation: Boolean) {
        pendingNoiseMode = null
        if (clearOperation) modeOperations.clear()
        mainHandler.removeCallbacks(pendingExpiry)
        FeatureUiInjector.refreshListeningPresentation()
    }

    /** Coalesced re-assert after the system repainted the row from stale HFP state. */
    private val reassertPainted = Runnable { reassertPaintedMode() }

    /** 状态回调到底有没有注册上（null control / DeadObject 时会是 false，见 onServiceConnected）。 */
    private var stateCallbackRegistered = false
    private var callbackRegistrationPending: IAirPodsCallback? = null
    private val serviceWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-settings-subscribe").apply { isDaemon = true }
    }
    // Lifecycle teardown cancels UI jobs; acknowledgements still need their identity check.
    private val serviceResultHandler = Handler(Looper.getMainLooper())
    @Volatile private var hostReportSequence = 0L
    private var pendingHostReport: Triple<IAirPodsControl, IAirPodsCallback?, Boolean>? = null

    private fun registerStateCallbackAsync() {
        val api = control ?: return
        val callback = stateCallback ?: return
        if (stateCallbackRegistered || callbackRegistrationPending === callback) return
        callbackRegistrationPending = callback
        serviceWorker.execute {
            if (control !== api || stateCallback !== callback) return@execute
            val result = runCatching { api.registerCallback(callback) }
            if (control !== api || stateCallback !== callback) {
                runCatching { api.unregisterCallback(callback) }
                return@execute
            }
            if (result.isSuccess) runCatching { api.notifyUiSurfaceOwned(callback, uiSurfaceTracked) }
            serviceResultHandler.post {
                if (control !== api || stateCallback !== callback) return@post
                callbackRegistrationPending = null
                stateCallbackRegistered = result.isSuccess
                result.exceptionOrNull()?.let { log("state callback registration FAILED: ${it.javaClass.simpleName} ${it.message}") }
            }
        }
    }

    private fun notifySurfaceAsync(active: Boolean) {
        val api = control ?: return
        val callback = stateCallback ?: return
        serviceWorker.execute {
            if (active && (control !== api || stateCallback !== callback || !uiSurfaceTracked)) return@execute
            runCatching { api.notifyUiSurfaceOwned(callback, active) }
        }
    }

    private fun unregisterStateCallbackAsync() {
        val api = control ?: return
        val callback = stateCallback ?: return
        callbackRegistrationPending = null
        serviceWorker.execute { runCatching { api.unregisterCallback(callback) } }
    }

    /** Push headset-side mode changes into the native noise-control row. */
    @Volatile private var stateCallback: IAirPodsCallback? = null
    private fun newStateCallback(api: IAirPodsControl) = object : IAirPodsCallback.Stub() {
        private fun current() = control === api && stateCallback === this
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
            if (!current() || pageActivity == null) return
            val page = pageActivity
            val wasConnected = lastConnected
            lastConnected = connected
            if (!connected) {
                snapshotSubscription?.invalidate()
                snapshotSubscription?.request()
                strengthEpoch++
                mainHandler.post {
                    if (!current() || page !== pageActivity) return@post
                    withdrawAdaptive()
                    adaptiveStrength.refresh()
                    clearPendingMode()
                    selectionSeq++
                    if (!lastConnected) {
                        latestReportedNoiseMode = -1
                    }
                }
                if (wasConnected) log("headset link down; pending mode cancelled")
                return
            }
            // The service pushes a snapshot on every battery/status tick. Repainting each
            // one on the UI thread is what made the page unresponsive during fast taps.
            snapshotSubscription?.changed()
            snapshotSubscription?.request()
        }

        /**
         * connect1：连接真值三态。设置页不单独画状态行，但「控制待命 / 真未连接」会影响
         * 摘要与可操作性，所以只要变了就让页面重算一次。
         */
        override fun onLinkState(state: Int) {
            if (!current() || pageActivity == null) return
            linkState = state
            snapshotSubscription?.request()
            mainHandler.post { if (current()) runCatching { FeatureUiInjector.refreshListeningPresentation() } }
        }
    }

    /**
     * Apply one coalesced service snapshot.
     *
     * A report that repeats the previous mode is not news: the row is already painted for
     * it (or a newer optimistic tap is), so repainting is wasted work that also reset the
     * selection back to the previous mode.
     */
    private fun consumeServiceState() {
        val activity = pageActivity ?: return
        if (!lastConnected || !authorized()) return
        // 注册失败时这个函数就是**唯一**还活着的刷新入口：补注册一次（成功就打一行，失败不刷屏）。
        if (!stateCallbackRegistered) registerStateCallbackAsync()
        // 手指正按着强度时不重排/回填；状态已在后台采集，松手后仍按原反馈保护绘制。
        if (adaptiveStrength.isDraggingStrength) return
        syncOffModeAvailability()
        adaptiveStrength.refresh()
        modeOperations.observe(uiSnapshot, android.os.SystemClock.uptimeMillis())?.let { shared ->
            modeOperations.takeFailure()?.let { failure ->
                val reason = when (failure) {
                    me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.UNCONFIRMED -> ModeSelectionPolicy.Failure.UNCONFIRMED
                    me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.SEND_FAILED -> ModeSelectionPolicy.Failure.SEND_FAILED
                }
                // 模式行挂上时同一句话由顶部悬浮横幅显示（见 ModeStatusBanner），
                // 这里只在没有挂上模式行时兜底 Toast，避免一次失败弹两遍。
                if (!adaptiveStrength.isMounted) {
                    toast(activity, UiCopy.modeFailure(activity, reason))
                }
            }
            if (!shared.pending) clearPendingMode(clearOperation = false)
            val mode = shared.mode ?: return
            if (lastReportedNoiseMode != mode || lastUiAncCode != noiseToUiCode(mode)) {
                selectionSeq++
                lastReportedNoiseMode = mode
                syncNativeUiToNoiseMode(mode)
            }
            return
        }
        val status = uiSnapshot?.textValues?.get("status")
        val failed = me.hyperpods.bridge.ListeningModePresentation.requestFailed(status)
        // 服务已经明确判这次切换失败时，下面这一格马上会被回读覆盖回去。App 侧会弹一句提示，
        // 系统设置页以前什么都不说 —— 在用户看来就是"点完自己弹回去了"。这里补上同一句话。
        //
        // 操作前作废在途读取；这里的状态来自操作代次通过校验后的后台快照。
        ModeSelectionPolicy.failureToAnnounce(status, pendingNoiseMode)?.let { failure ->
            // 同上一处：模式行挂上时由悬浮横幅提示，避免重复弹窗。
            if (!adaptiveStrength.isMounted) {
                toast(activity.applicationContext ?: activity, UiCopy.modeFailure(activity.applicationContext ?: activity, failure))
            }
        }
        if (failed) clearPendingMode()
        val reported = latestReportedNoiseMode
        if (reported !in NoiseMode.OFF..NoiseMode.ADAPTIVE) return
        val pending = pendingNoiseMode
        if (pending != null) {
            if (ModeSelectionPolicy.deferReport(pending, pendingNoiseModeAt, reported,
                    android.os.SystemClock.uptimeMillis(), PENDING_GIVE_UP_MS)) return
            clearPendingMode()
            if (reported != pending) {
                log("headset news noise=$reported overrides pending=$pending")
            }
        }
        // A snapshot ignored during the grace period must still be consumed on expiry,
        // even when no new packet arrived and its value has not changed.
        val changed = reported != lastReportedNoiseMode || lastUiAncCode != noiseToUiCode(reported)
        lastReportedNoiseMode = reported
        if (!changed) return
        selectionSeq++ // Confirmed state supersedes queued page-open paints.
        log("callback noiseMode=$reported")
        syncNativeUiToNoiseMode(reported)
    }

    internal fun log(msg: String) {
        Log.i(TAG, msg)
        XposedBridge.log("$TAG: $msg")
    }

    /**
     * 按名字在宿主包里找资源失败时的**可诊断**日志（2026-10-17 daily8，OI-K27）。
     *
     * 注入页的配色 / 图标 / 「自适应」文案全靠 `getIdentifier(name, type, pkg)` 按名字找，
     * 宿主改名或换包名就返回 0 → 静默走 fallback（硬编码色、图标消失、文案退回硬编码）。
     * 判据不动，只让这条失效路径**至少有一条日志**；同一个 (type,name) 只报一次，避免每次开页刷屏。
     */
    internal fun reportHostResourceMiss(type: String, name: String) {
        if (reportedHostResourceMisses.add("$type:$name")) {
            log("宿主资源缺失 $type/$name —— 已按 fallback 继续（HyperOS 改名/换包名时会这样）")
        }
    }

    private val reportedHostResourceMisses =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun installWithClassLoader(packageName: String, classLoader: ClassLoader) {
        if (packageName != "com.android.settings") {
            log("SettingsInjector skip $packageName")
            return
        }
        log("SettingsInjector install (adaptive + battery + route all modes) build=${FeatureUiInjector.BUILD_MARK}")
        // 1) Try default CL immediately (may miss qigsaw plugin classes)
        tryHookPluginClasses(classLoader)

        // 2) Watch ClassLoader.loadClass for late plugin load (qigsaw java-master)
        installPluginClassWatch(classLoader)

        // 3) When JavaActivity resumes, re-try hooks with activity ClassLoader + inject
        hookActivityLifecycle(classLoader)

        // 4) Precise AACP battery % over system 10%-step UI
        BatteryUiInjector.installWithClassLoader(packageName, classLoader)

        // 5) Ear detection / conversation / adaptive volume
        FeatureUiInjector.installWithClassLoader(packageName, classLoader)
    }

    private fun installPluginClassWatch(hostCl: ClassLoader) {
        try {
            HookRegistration.findAndHookMethod("SettingsInjector",
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val name = param.args[0] as? String ?: return
                        if (name != ANC_CONTROLLER && name != JAVA_ACTIVITY && name != AIRPODS_FRAGMENT) {
                            return
                        }
                        val loaded = param.result as? Class<*> ?: return
                        log("plugin loadClass $name via ${loaded.classLoader}")
                        tryHookPluginClasses(loaded.classLoader ?: hostCl)
                    }
                }
            )
            log("ClassLoader.loadClass watch installed")
        } catch (t: Throwable) {
            log("loadClass watch fail: $t")
        }
    }

    /**
     * OI-K167：把「宿主是否真的接上」上报给 App 自检页（K167 的可见降级）。
     *
     * 节流走 [HostWiringReportPolicy]：同一状态 60 秒内不重复；**状态一变立刻报** ——
     * 页面注入成功后能马上把可能先报的「未接线」纠正回来。
     * 没拿到控制代理就静默返回（下页恢复/注入成功会再试），失败不假装报过。
     */
    private fun reportHostWiringToService(ctx: Context? = null, okOverride: Boolean? = null) {
        val now = System.currentTimeMillis()
        val c = control ?: run {
            if (ctx != null) log("host wiring report skipped: control still null")
            return
        }
        // 授权闸门关闭 = 增强本来就不注入：报 wired=false + detail=gated，App 显示第 3 态，
        // 不能归因成「宿主版本可能变了」（OI-K167 复核 M4）。
        val gated = ctx != null && !SystemEnhancementGate.isEnabled(ctx)
        val ok = !gated && (okOverride ?: FeatureUiInjector.hostWiringOk())
        if (pendingHostReport == null &&
            !HostWiringReportPolicy.shouldSend(lastHostWiringReportAt, lastHostWiringReportedOk, now, ok)) {
            return
        }
        val detail = if (gated) "gated" else FeatureUiInjector.hostWiringDetail()
        val callback = stateCallback
        val pending = Triple(c, callback, ok)
        if (pendingHostReport == pending) return
        pendingHostReport = pending
        val sequence = ++hostReportSequence
        val report = me.hyperpods.bridge.service.HostCapabilityEvidence.settingsReport(
            android.os.SystemClock.elapsedRealtime(), detail)
        // OI-K176/L3：只有服务确认落盘才记节流/打 reported；旧服务返回 false 不再假成功。
        serviceWorker.execute {
            if (control !== c || stateCallback !== callback || sequence != hostReportSequence) return@execute
            val result = runCatching { c.reportHostWiring(ok, report) }
            serviceResultHandler.post {
                if (control !== c || stateCallback !== callback || sequence != hostReportSequence) return@post
                pendingHostReport = null
                if (result.getOrNull() == true) {
                    lastHostWiringReportAt = now
                    lastHostWiringReportedOk = ok
                    log("host wiring reported: wired=$ok $detail")
                } else {
                    log("host wiring report NOT stored — will retry later: ${result.exceptionOrNull()?.javaClass?.simpleName}")
                }
            }
        }
    }

    private fun tryHookPluginClasses(cl: ClassLoader) {
        // 电量卡片注入器只有在这里才拿得到插件 loader：
        // 宿主 loader 解析不到 plugin.settings.java.tws.*（2026-10-03 实测三个类全 miss）。
        if (canResolvePlugin(cl, JAVA_ACTIVITY)) BatteryUiInjector.onPluginClassLoader(cl)
        // hookAncController 里四处 `clazz.declaredMethods` 都在 try 外：一抛就连带跳过下面
        // Fragment/Activity 的 hook。单独兜住，失败留一行（下一次 loadClass 仍会再来）。
        runCatching { hookAncController(cl) }
            .onFailure { log("hookAncController failed: ${it.javaClass.simpleName} ${it.message}") }
        // Fragment/Activity only for re-schedule inject (not floating UI)
        for (cn in listOf(JAVA_ACTIVITY, AIRPODS_FRAGMENT)) {
            try {
                val clazz = XposedHelpers.findClass(cn, cl)
                for (m in listOf("onResume", "onStart")) {
                    try {
                        HookRegistration.findAndHookMethod("SettingsInjector",
                            clazz, m,
                            object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    if (cn == JAVA_ACTIVITY) {
                                        val cl = param.thisObject.javaClass.classLoader ?: cl
                                        tryHookPluginClasses(cl)
                                    }
                                    val ctx = findContextFrom(param.thisObject) ?: return
                                    ensureService(ctx.applicationContext)
                                    // OI-K167：等服务绑定后上报一次「宿主接线是否真的接上」。
                                    mainHandler.postDelayed({
                                        runCatching { reportHostWiringToService(ctx.applicationContext) }
                                            .onFailure { log("host wiring report fail: ${it.javaClass.simpleName}") }
                                    }, 1_500L)
                                    lastController?.let { scheduleInjectFromController(it) }
                                    activityDecor(ctx)?.let { scheduleInjectFromRoot(it, ctx) }
                                }
                            }
                        )
                    } catch (_: Throwable) {
                    }
                }
                log("lifecycle hooks on $cn")
            } catch (_: Throwable) {
            }
        }
    }

    /** 只把"确实能解析插件类"的 loader 报给插件侧注入器，避免把宿主 loader 当插件 loader 缓存住。 */
    private fun canResolvePlugin(cl: ClassLoader, name: String): Boolean =
        try {
            XposedHelpers.findClass(name, cl) != null
        } catch (_: Throwable) {
            false
        }

    private fun hookActivityLifecycle(cl: ClassLoader) {
        try {
            val activityClass = XposedHelpers.findClass("android.app.Activity", cl)
            HookRegistration.findAndHookMethod("SettingsInjector.adaptiveTouch", activityClass,
                "dispatchTouchEvent", android.view.MotionEvent::class.java, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ev = param.args[0] as android.view.MotionEvent
                        if (param.thisObject === pageActivity &&
                            adaptiveStrength.mayHandleTouch(ev) &&
                            authorized() &&
                            adaptiveStrength.routeTouch(ev)
                        ) {
                            param.result = true
                        }
                    }
                })
            HookRegistration.findAndHookMethod("SettingsInjector.adaptivePause", activityClass, "onPause",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.thisObject === pageActivity) {
                            pausePageForActivity(param.thisObject as android.app.Activity)
                            BatteryUiInjector.onPagePaused()
                        }
                    }
                })
            HookRegistration.findAndHookMethod("SettingsInjector", activityClass, "onDestroy",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.thisObject !== pageActivity) return
                        releasePage()
                    }
                }
            )
            HookRegistration.findAndHookMethod("SettingsInjector",
                activityClass, "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject
                        val name = act.javaClass.name
                        val isAirpodsActivity = name.contains("JavaActivity") ||
                            name.contains("MiuiAirpods") || name.contains("Headset")
                        if (!isAirpodsActivity && !name.contains("SubSettings")) {
                            return
                        }
                        // 普通 SubSettings（Wi-Fi/电池/显示/关于手机等）不含蓝牙设备目标，直接静默跳过，
                        // 不再对每个无关设置子页反复尝试加载插件类并刷屏「找不到 AncController」。
                        if (!isAirpodsActivity && DeviceSupport.target(act) == null) {
                            return
                        }
                        log("activity onResume $name")
                        tryHookPluginClasses(act.javaClass.classLoader ?: cl)
                        val ctx = act as Context
                        bindSupport(ctx)
                        if (DeviceSupport.target(act) == null) return
                        trackPageActivity(act as android.app.Activity)
                        BatteryUiInjector.onPageResumed()
                        ensureService(ctx.applicationContext)
                        // OI-K167 复核 M2：这条钩子不依赖插件锚点。锚点全改名时上面那几个 lifecycle
                        // 钩子根本装不上，只有这里还能把「未接线」报给 App。
                        // 但只对**插件页**上报：普通设置子页（SubSettings）里 fragment 可能还没加载，
                        // 报了就是假红。
                        if (name.contains("JavaActivity") || name.contains("MiuiAirpods") ||
                            name.contains("Headset")
                        ) {
                            mainHandler.postDelayed({
                                runCatching { reportHostWiringToService(ctx.applicationContext) }
                                    .onFailure { log("host wiring report fail: ${it.javaClass.simpleName}") }
                            }, 1_500L)
                        }
                        // Always full sync on resume (settle CA stuck transparency)
                        lastController?.let { scheduleInjectFromController(it) }
                        activityDecor(ctx)?.let { scheduleInjectFromRoot(it, ctx) }
                        // A late host repaint only needs repair if the replacement was lost.
                        val page = pageActivity
                        lastController?.let { c ->
                            mainHandler.postDelayed({
                                if (pagePaused || pageActivity !== page || lastController !== c) return@postDelayed
                                try {
                                    injectAdaptiveFromController(c, allowSync = true)
                                } catch (t: Throwable) {
                                    log("resume late sync fail: $t")
                                }
                            }, 500L)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            log("Activity.onResume hook fail: $t")
        }
    }

    private fun hookAncController(cl: ClassLoader) {
        val clazz = try {
            XposedHelpers.findClass(ANC_CONTROLLER, cl)
        } catch (t: Throwable) {
            // 挑刺第 1 轮：原先是静默 return，一行日志都不打 —— 换 HyperOS 版本导致类名失配时，
            // 模式控制整块失效，而日志里看不到任何原因（"装上了但点了没反应"的典型）。
            // 按 ClassLoader 去重，保留诊断价值但不重复刷屏。
            if (loggedMissingAncLoaders.add(System.identityHashCode(cl))) {
                log("找不到 $ANC_CONTROLLER（换版本后类名可能变了）：${t.javaClass.simpleName} ${t.message}")
            }
            return
        }
        log("hooking AncController methods")

        // Native updateView sets the drawable and then its image parameters synchronously.
        // Correct the unselected glyph before that first frame, without waiting for Binder
        // state or the delayed adaptive-row injection. Selected transparency stays native.
        for (method in clazz.declaredMethods.filter { it.name == "updateImageParament" }) {
            try {
                HookRegistration.hookMethod("SettingsInjector", method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!observeController(param.thisObject)) return
                        if (!authorized(param.thisObject)) return
                        val image = param.args.getOrNull(0) as? ImageView ?: return
                        (getFieldView(param.thisObject, "mAncOff")?.parent as? ViewGroup)?.let(::captureRow)
                        val selected = param.args.getOrNull(1) as? Boolean ?: return
                        if (selected || image !== getFieldView(param.thisObject, "mAncTransparentImage")) return
                        val ctx = param.args.getOrNull(2) as? Context ?: image.context
                        if (NightMode.isNight(ctx)) {
                            setModuleDrawable(image, ctx, "ic_native_transparent_off_night")
                        }
                    }
                })
            } catch (t: Throwable) {
                log("transparency first-frame hook failed: $t")
            }
        }

        for (ctor in clazz.declaredConstructors) {
            try {
                HookRegistration.hookMethod("SettingsInjector", ctor, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!observeController(param.thisObject)) return
                        if (!authorized(param.thisObject)) return
                        log("AncController.<init> done")
                        lastController = param.thisObject
                        paintCurrentModeBeforeFrame(param.thisObject)
                        scheduleInjectFromController(param.thisObject)
                    }
                })
            } catch (t: Throwable) {
                log("ctor hook fail: $t")
            }
        }

        // UI refresh -only ensure adaptive exists; never full re-paint (avoids ANR loop)
        for (methodName in listOf(
            "updateView", "updateAncState", "updateCardViewParams", "onHfpServiceConnected"
        )) {
            for (method in clazz.declaredMethods) {
                if (method.name != methodName) continue
                try {
                    HookRegistration.hookMethod("SettingsInjector", method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!observeController(param.thisObject)) return
                            if (!authorized(param.thisObject)) return
                            (getFieldView(param.thisObject, "mAncOff")?.parent as? ViewGroup)?.let(::captureRow)
                            if (methodName != "updateView" || paintingUi.get()) return
                            val index = param.args.indexOfFirst { it is Int }
                            if (index < 0) return
                            // HFP's cached mode is not the AACP state. Never flash that
                            // selection while waiting for the service on a newly opened page.
                            val ui = currentDisplayNoiseMode()?.let { noiseToUiCode(it) }
                            param.args[index] = if (ui != null && ui in 1..3) ui else 0
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!observeController(param.thisObject)) return
                            if (!authorized(param.thisObject)) return
                            if (paintingUi.get()) return
                            val ctl = param.thisObject
                            lastController = ctl
                            if (methodName == "updateView") {
                                paintCurrentModeBeforeFrame(ctl)
                                scheduleEnsureAdaptiveOnly(ctl)
                                return
                            }
                            val sysCode = param.args.firstOrNull { it is Int } as? Int
                            if (lastUiAncCode < 0 || (sysCode != null && sysCode == paintedSystemAnc())) {
                                // Nothing painted yet, or the system agrees with our paint:
                                // only make sure the 4th cell exists (no selection churn).
                                scheduleEnsureAdaptiveOnly(ctl)
                            } else {
                                // System repainted from stale HFP/mCurrentAnc - restore ours once.
                                log("system repaint anc=$$sysCode -> reassert ui=$$lastUiAncCode")
                                scheduleReassertPaintedMode()
                            }
                        }
                    })
                    log("hooked AncController.$methodName")
                } catch (_: Throwable) {
                }
            }
        }

        // Route ALL modes through HyperPods (system path for AirPods is often a no-op)
        for (method in clazz.declaredMethods) {
            if (method.name != "setAncForUser") continue
            if (method.returnType != Void.TYPE) continue
            try {
                HookRegistration.hookMethod("SettingsInjector", method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!authorized(param.thisObject)) return
                        val mode = (param.args.getOrNull(0) as? Int) ?: return
                        val noise = ancCodeToNoise(mode) ?: return
                        val ctx = findContextFrom(param.thisObject) ?: return
                        // This AirPods controller is owned by Bridge. Do not also execute the
                        // host's native setter, including during a programmatic repaint.
                        param.result = null
                        log("setAncForUser($mode) -HyperPods noise=$noise")
                        if (paintingUi.get()) return
                        // 先画乐观选中态，再把设备写入放到后台单线程：
                        // 跨进程 Binder 不再落在点击那一帧（实测 7–10ms）。
                        dispatchNoiseMode(ctx, noise, showToast = false) {
                            paintOptimistic(ctx, param.thisObject, noise)
                        }
                    }
                })
                log("hooked AncController.setAncForUser -HyperPods")
            } catch (t: Throwable) {
                log("setAncForUser hook fail: $t")
            }
        }
    }

    private fun ancCodeToNoise(ancCode: Int): Int? = when (ancCode) {
        ANC_OFF -> NoiseMode.OFF
        ANC_ON -> NoiseMode.NOISE_CANCELLATION
        ANC_TRANSPARENT -> NoiseMode.TRANSPARENCY
        UI_ADAPTIVE -> NoiseMode.ADAPTIVE
        else -> null
    }

    /** AACP / service intent: 1=off 2=anc 3=transparency 4=adaptive */
    private fun noiseToAacpIntent(noise: Int): Int = when (noise) {
        NoiseMode.OFF -> 1
        NoiseMode.NOISE_CANCELLATION -> 2
        NoiseMode.TRANSPARENCY -> 3
        NoiseMode.ADAPTIVE -> 4
        else -> -1
    }

    /**
     * Cross-process mode writes leave the Settings UI thread.
     *
     * 主屏实测（2026-11-12）：一次点击里 Settings 主线程有 7–10ms 的同步 Binder 往返
     * （isConnected + setExtendedConfigJson 到控制服务），正好落在动画起手那一帧，
     * 在 120Hz 上每次点击必掉 1–2 帧。这里改成"先画乐观选中态，再在单线程队列里发"，
     * 单线程保证连点顺序与原来一致；失败由 [revertOptimisticMode] 回读修正。
     */
    private val modeWriteExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperPods-mode-write").apply { isDaemon = true }
    }

    /** 最近一次派发的写入 token（主线程写、任意线程读）；旧写入的失败不得回滚更新的点击。 */
    @Volatile private var lastDispatchedModeToken: String? = null

    /**
     * 点击模式后的短暂窗口：状态推送触发的逐行跨进程重读推迟到动画结束后，只补一次。
     * 实测一次点击后的几次推送会在主线程产生 10+ 次同步 AIDL（服务忙时每次 3–10ms），
     * 正好压在 280ms 的展开动画上；乐观选中态已经画好，逐行重读晚 0.3 秒没有可见代价。
     */
    private var modeDispatchedAtMs = 0L
    private var deferredPageRefresh: Runnable? = null
    private const val MODE_SETTLE_MS = 400L

    private data class NoiseWrite(
        val control: IAirPodsControl,
        val target: me.hyperpods.bridge.backend.ControlUiSnapshot,
        val edit: me.hyperpods.bridge.backend.ScopedNoiseModeEdit,
        val access: StrengthWriteAccess,
        val subscription: NativeUiSnapshotReader.Subscription
    )

    /**
     * One accepted AIDL action, never a fallback replay of an uncertain write.
     *
     * 主线程部分：确认当前页与会话仍有效，并捕获写入范围。失败时保持原行为（不画、提示原因）。
     */
    private fun beginNoiseMode(ctx: Context, noiseMode: Int): NoiseWrite? {
        if (!authorized()) return null
        val target = uiSnapshot?.takeIf { it.connected && it.sessionId > 0 } ?: return null
        val c = control
        if (c == null) {
            ensureService(ctx.applicationContext)
            toast(ctx, UiCopy.controlConnecting(ctx))
            return null
        }
        val access = strengthWriteAccess?.takeIf { it.api === c && it.epoch == strengthEpoch }
            ?: return null
        val subscription = snapshotSubscription ?: return null
        return NoiseWrite(
            c, target,
            me.hyperpods.bridge.backend.ScopedNoiseModeEdit(
                target.deviceAddress, target.sessionId, noiseMode), access, subscription
        )
    }

    /**
     * 主线程：先画 [paintFirst]，再把写入交给后台单线程。返回 false 表示没有派发（也不该画）。
     */
    private fun dispatchNoiseMode(ctx: Context, noiseMode: Int, showToast: Boolean,
        paintFirst: (() -> Unit)? = null): Boolean {
        val write = beginNoiseMode(ctx, noiseMode) ?: return false
        lastDispatchedModeToken = write.edit.token
        modeDispatchedAtMs = android.os.SystemClock.uptimeMillis()
        paintFirst?.invoke()
        val appContext = ctx.applicationContext ?: ctx
        modeWriteExecutor.execute { applyNoiseMode(appContext, write, write.access.epoch, showToast) }
        return true
    }

    /**
     * 后台线程：只做 Binder 调用与状态记录，不碰视图；所有界面效果都 post 回主线程。
     */
    private fun applyNoiseMode(ctx: Context, write: NoiseWrite, epoch: Long, showToast: Boolean) {
        val c = write.control
        val edit = write.edit
        if (!noiseWriteIsCurrent(write)) return
        try {
            val connected = c.isConnected
            // Even this getter can block while the page closes or the Binder/session changes.
            if (!noiseWriteIsCurrent(write)) return
            if (!connected) {
                toastNoiseWrite(ctx, write,
                    c.statusMessage?.takeIf { it.isNotBlank() } ?: UiCopy.controlDisconnected(ctx))
                revertOptimisticMode(epoch, edit.token)
                return
            }
            write.subscription.changed()
            modeOperations.begin(write.target, edit.token, edit.mode, android.os.SystemClock.uptimeMillis())
            val code = try {
                // The queue owns no views. Revalidate the main-thread grant immediately before
                // transport, and never transfer an old command to a new page or service Binder.
                if (!noiseWriteIsCurrent(write)) {
                    modeOperations.complete(edit.token, false)
                    return
                }
                c.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.encode(
                    edit))
            } catch (error: Throwable) {
                modeOperations.complete(edit.token, false)
                throw error
            } finally { if (noiseWriteIsCurrent(write)) write.subscription.request() }
            modeOperations.complete(edit.token, code == 0)
            log("AIDL setNoiseMode(${edit.mode}) -> $code")
            if (code != 0 || showToast) {
                toastNoiseWrite(
                    ctx, write,
                    if (code == 0) modeLabel(ctx, edit.mode)
                    else UiCopy.scopedFailure(ctx, code, "inject_mode_switch_failed")
                )
            }
            if (code != 0) revertOptimisticMode(epoch, edit.token)
        } catch (t: Throwable) {
            // The remote call may already have executed. Never replay an uncertain write.
            log("AIDL setNoiseMode failed: $t")
            toastNoiseWrite(ctx, write, ModuleStrings.resolve(ctx, "inject_mode_connection_lost"))
            revertOptimisticMode(epoch, edit.token)
        }
    }

    /** Immutable main-thread ownership, safe to inspect on the serial writer without reading Views. */
    private fun noiseWriteIsCurrent(write: NoiseWrite): Boolean {
        if (pagePaused || strengthEpoch != write.access.epoch || control !== write.control ||
            snapshotSubscription !== write.subscription) return false
        val current = strengthWriteAccess ?: return false
        if (current.epoch != write.access.epoch || current.api !== write.control ||
            current.support != write.access.support ||
            !DeviceSupport.isCurrentEnhanced(write.access.support)) return false
        val state = write.subscription.snapshot ?: return false
        return state.connected && state.sessionId == write.target.sessionId &&
            state.deviceAddress.equals(write.target.deviceAddress, true) &&
            state.textValues["model_number"] == write.target.textValues["model_number"] &&
            hasCurrentSnapshot(write.access.support)
    }

    /** A result from a retired write must not show a toast over a replacement page. */
    private fun toastNoiseWrite(ctx: Context, write: NoiseWrite, message: String) {
        mainHandler.post {
            if (!noiseWriteIsCurrent(write)) return@post
            runCatching { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
        }
    }

    /** 乐观选中态被服务拒绝时，回到最近一次真实回读；更新的点击已经画过就不动。 */
    private fun revertOptimisticMode(epoch: Long, token: String) {
        mainHandler.post {
            if (epoch != strengthEpoch || token != lastDispatchedModeToken) return@post
            clearPendingMode()
            val reported = lastReportedNoiseMode
            if (reported in NoiseMode.OFF..NoiseMode.ADAPTIVE) {
                selectionSeq++
                syncNativeUiToNoiseMode(reported)
            }
        }
    }

    /** Device/config readback controls Off availability without issuing a mode write. */
    private fun syncOffModeAvailability() {
        if (control == null) return
        val controller = lastController ?: return
        if (!authorized(controller)) return
        val off = getFieldView(controller, "mAncOff") ?: return
        // Hide the slot only when the headset explicitly reports allow_off=false.
        // Write-only firmware (e.g. A3049 0x34) stays null and keeps Off enabled by default.
        val allowOff = allowOffTriState()
        val visibility = if (allowOff == false) View.GONE else View.VISIBLE
        if (off.visibility != visibility) {
            (off.parent as? ViewGroup)?.let(::captureRow)
            off.visibility = visibility
            (off.parent as? ViewGroup)?.let { equalizeWeights(it) }
        }
        val model = me.hyperpods.bridge.protocol.AirPodsModels.of(
            uiSnapshot?.textValues?.get("model_number").orEmpty())
        val selectable = model.supports(me.hyperpods.bridge.protocol.Capability.LISTENING_MODE) &&
            (!model.supports(me.hyperpods.bridge.protocol.Capability.OFF_MODE_PERMISSION) || allowOff != false)
        off.isEnabled = selectable
        off.isClickable = selectable
        if (allowOff == false && pendingNoiseMode == NoiseMode.OFF) clearPendingMode(clearOperation = false)
    }
    /** allow_off 三态；无快照或断连时保持未知。 */
    private fun allowOffTriState(): Boolean? = me.hyperpods.bridge.backend.SharedSettingUi.from(uiSnapshot, "allow_off").takeIf { it.settled }?.confirmedBoolean()
    private fun modeLabel(ctx: Context, noise: Int): String = when (noise) {
        NoiseMode.OFF -> ModuleStrings.resolve(ctx, "mode_off")
        NoiseMode.NOISE_CANCELLATION -> ModuleStrings.resolve(ctx, "mode_anc")
        NoiseMode.TRANSPARENCY -> ModuleStrings.resolve(ctx, "mode_transparency")
        NoiseMode.ADAPTIVE -> ModuleStrings.resolve(ctx, "mode_adaptive")
        else -> ModuleStrings.resolve(ctx, "inject_a11y_adaptive") + noise
    }

    private fun toast(ctx: Context, msg: String) {
        mainHandler.post {
            try {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun currentDisplayNoiseModePending(): Boolean {
        val state = uiSnapshot ?: return false
        val now = android.os.SystemClock.uptimeMillis()
        modeOperations.observe(state, now)?.let { return it.pending }
        return state.connected && pendingNoiseMode != null &&
            currentDisplayNoiseMode() == pendingNoiseMode &&
            now - pendingNoiseModeAt in 0 until PENDING_GIVE_UP_MS
    }

    /** Read-only UI choice: valid live state or a still-pending user tap, otherwise neutral. */
    internal fun currentDisplayNoiseMode(): Int? = runCatching {
        val c = uiSnapshot ?: return@runCatching null
        modeOperations.observe(c, android.os.SystemClock.uptimeMillis())?.let { return@runCatching it.mode }
        ModeSelectionPolicy.displayMode(
            c.connected, c.intValues["noise_mode"] ?: -1, pendingNoiseMode, pendingNoiseModeAt,
            android.os.SystemClock.uptimeMillis(), PENDING_GIVE_UP_MS
        )
    }.getOrNull()

    /** Runs in the native draw call, before the frame can expose a stale native selection. */
    private fun paintCurrentModeBeforeFrame(controller: Any) {
        if (!authorized(controller)) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (lastController === controller) paintCurrentModeBeforeFrame(controller)
            }
            return
        }
        if (paintingUi.get()) return
        val off = getFieldView(controller, "mAncOff") ?: return
        val parent = off.parent as? ViewGroup ?: return
        val ctx = off.context
        val ui = currentDisplayNoiseMode()?.let { noiseToUiCode(it) }
        if (ui != null) {
            applySelectionUi(ctx, controller, parent, selectedViewForUi(parent, controller, ui), ui)
            return
        }
        if (!paintingUi.compareAndSet(false, true)) return
        try {
            forceNativeDrawables(controller, ctx, 0)
            findByTag(parent, ADAPTIVE_TAG)?.let {
                styleModeItem(it, ctx, controller, selected = false)
                it.isSelected = false
            }
            lastUiAncCode = -1
            lastSyncedNoiseMode = -1
        } finally {
            paintingUi.set(false)
        }
    }

    private fun scheduleInjectFromController(controller: Any) {
        // Initial open only -do not spam (updateView hooks use scheduleEnsureAdaptiveOnly)
        val page = pageActivity
        listOf(0L, 400L).forEach { delay ->
            mainHandler.postDelayed({
                if (pagePaused || pageActivity !== page || controller !== lastController) return@postDelayed
                if (delay > 0 && adaptiveStrength.isMounted) return@postDelayed
                if (paintingUi.get()) return@postDelayed
                try {
                    injectAdaptiveFromController(controller, allowSync = true)
                } catch (t: Throwable) {
                    log("injectFromController fail: $t")
                }
            }, delay)
        }
    }

    /** After a system repaint: make sure the 4th cell exists; never touch selection. */
    private var pendingEnsureAdaptive: Runnable? = null
    private fun scheduleEnsureAdaptiveOnly(controller: Any) {
        if (pendingEnsureAdaptive != null || pagePaused) return
        val page = pageActivity
        val task = Runnable {
            pendingEnsureAdaptive = null
            if (paintingUi.get() || pagePaused || pageActivity !== page || controller !== lastController) return@Runnable
            try {
                injectAdaptiveFromController(controller, allowSync = false)
            } catch (t: Throwable) {
                log("ensureAdaptive fail: $$t")
            }
        }
        pendingEnsureAdaptive = task
        mainHandler.post(task)
    }

    /** System-side ANC code we last painted: 0 means "adaptive / none". */
    private fun paintedSystemAnc(): Int = if (lastUiAncCode in 1..3) lastUiAncCode else 0

    /** Coalesced: the system can repaint several times per tap. */
    private fun scheduleReassertPaintedMode() {
        mainHandler.removeCallbacks(reassertPainted)
        mainHandler.postDelayed(reassertPainted, REASSERT_DELAY_MS)
    }

    private fun reassertPaintedMode() {
        if (pageActivity == null) return
        if (paintingUi.get()) return
        val ui = lastUiAncCode
        if (ui < 0 || lastSyncedNoiseMode < 0) return
        val controller = lastController ?: return
        val mAncOff = getFieldView(controller, "mAncOff") ?: return
        val parent = mAncOff.parent as? ViewGroup ?: return
        val ctx = mAncOff.context ?: findContextFrom(controller) ?: return
        log("reassert painted ui=$$ui")
        applySelectionUi(ctx, controller, parent, selectedViewForUi(parent, controller, ui), ui)
    }

    /** Paint the tapped mode immediately (headset confirmation may never arrive). */
    private fun paintOptimistic(ctx: Context, controller: Any?, noiseMode: Int) {
        val ui = noiseToUiCode(noiseMode) ?: return
        val ctl = controller ?: lastController ?: return
        val mAncOff = getFieldView(ctl, "mAncOff") ?: return
        val parent = mAncOff.parent as? ViewGroup ?: return
        selectionSeq++
        beginPendingMode(noiseMode)
        if (lastUiAncCode != ui) {
            applySelectionUi(ctx, ctl, parent, selectedViewForUi(parent, ctl, ui), ui)
        }
    }

    private fun scheduleInjectFromRoot(root: View, ctx: Context) {
        listOf(0L, 500L).forEach { delay ->
            mainHandler.postDelayed({
                if (paintingUi.get()) return@postDelayed
                try {
                    injectAdaptiveFromRoot(root, ctx)
                } catch (t: Throwable) {
                    log("injectFromRoot fail: $t")
                }
            }, delay)
        }
    }

    /**
     * Preferred path: use AncController private fields mAncOff/mAncOn/mAncTransparent/mAncView.
     * @param allowSync if true, after inject also sync selection from AACP (page open only).
     */
    private fun injectAdaptiveFromController(controller: Any, allowSync: Boolean) {
        if (!authorized(controller)) return
        if (paintingUi.get()) return
        // 阶段 2D 授权闸门：未解锁 = 不注入自适应格，原生页保持原样。
        val gateCtx = findContextFrom(controller)
        if (gateCtx != null && !SystemEnhancementGate.isEnabled(gateCtx)) {
            log("entitlement gate closed — adaptive cell stays native")
            return
        }

        val mAncOff = getFieldView(controller, "mAncOff")
        val mAncOn = getFieldView(controller, "mAncOn")
        val mAncTransparent = getFieldView(controller, "mAncTransparent")
        val mAncView = getFieldView(controller, "mAncView")
        val mActivity = getFieldAny(controller, "mActivity")

        // Prefer OFF cell as clone template so we never copy a *selected* blue disc
        val template = mAncOff ?: mAncTransparent ?: mAncOn
        if (template == null) {
            log("AncController fields not ready yet")
            return
        }

        val parent = (template.parent as? ViewGroup)
            ?: (mAncView as? ViewGroup)
            ?: return

        val ctx = template.context
            ?: (mActivity as? Context)
            ?: findContextFrom(controller)
            ?: return

        ensureService(ctx.applicationContext)

        // Once mounted the native buttons are hidden. Snapshot pushes and duplicate
        // lifecycle hooks must not rewire, reorder and repaint them while the user scrolls.
        if (ownedRows[parent] == pageSupport && adaptiveStrength.mountedFor(parent) &&
            findByTag(parent, ADAPTIVE_TAG) != null && lastUiAncCode >= 0 &&
            currentDisplayNoiseMode()?.let { noiseToUiCode(it) } == lastUiAncCode) {
            adaptiveStrength.refresh()
            return
        }
        captureRow(parent)
        // Always (re)wire the 3 native buttons -HyperPods
        wireNativeModeClicks(controller, ctx, parent, mAncOff, mAncOn, mAncTransparent)

        val existing = findByTag(parent, ADAPTIVE_TAG)
        if (existing != null) {
            reorderToAppleLayout(parent, mAncOff, mAncOn, mAncTransparent, existing)
            equalizeWeights(parent)
            // OI-K167 自愈：页面注入已成功 = 增强确实在生效，纠正可能先报的「未接线」。
            FeatureUiInjector.notePageInjected()
            reportHostWiringToService(ctx = ctx, okOverride = true)
            if (allowSync) {
                // Page open / late bind: settle the whole row from the confirmed mode.
                styleModeItem(existing, ctx, controller, selected = false)
                existing.isSelected = false
                syncExclusiveFromControl(ctx, controller, parent)
            } else if (lastUiAncCode < 0) {
                // Nothing painted yet: adaptive starts unselected.
                styleModeItem(existing, ctx, controller, selected = false)
                existing.isSelected = false
            }
            // Otherwise keep the selection we already painted. Re-styling it here on every
            // system updateView undid the user's tap (and cost a drawable reload each time).
            return
        }

        // 机型不支持自适应音频（例如 AirPods Pro 一代只有 LISTENING_MODE）时**不要造第 4 格**：
        // 原来照样造并接点击 —— 宿主行仍可见时用户看到一个"点不动的自适应"，点下去只是一次
        // 会被设备拒绝的 AACP 写。型号未知（未连接/还没收到 INFORMATION）时同样延后：
        // 任何一次状态变化都会再走到这里。
        if (!adaptiveAudioSupported()) return

        val adaptive = cloneNativeModeItem(ctx, template, parent)
        adaptive.tag = ADAPTIVE_TAG
        adaptive.contentDescription = ModuleStrings.resolve(ctx, "inject_a11y_adaptive")
        // First paint always unselected — never use lastUiAncCode here
        styleModeItem(adaptive, ctx, controller, selected = false)
        adaptive.isSelected = false
        val clickEpoch = strengthEpoch
        adaptive.setOnClickListener {
            onModeClicked(ctx, controller, parent, adaptive, NoiseMode.ADAPTIVE, UI_ADAPTIVE, clickEpoch)
        }

        if (adaptive.parent == null) {
            parent.addView(adaptive)
        }
        reorderToAppleLayout(parent, mAncOff, mAncOn, mAncTransparent, adaptive)
        equalizeWeights(parent)

        log("adaptive added via AncController parent=${parent.javaClass.simpleName} children=${parent.childCount}")
        // OI-K167 自愈：注入成功 = 增强在生效。
        FeatureUiInjector.notePageInjected()
        reportHostWiringToService(ctx = ctx, okOverride = true)
        if (allowSync) {
            syncExclusiveFromControl(ctx, controller, parent)
        } else {
            styleModeItem(adaptive, ctx, controller, selected = false)
        }
    }

    /**
     * Paint exactly one selected mode.
     * On page open, [control] may still be null — NEVER fall back to stale [lastUiAncCode]
     * (that caused 通透+自适应 dual-select: system had transparency, we painted adaptive).
     *
     * Re-assert the confirmed service mode if HyperOS paints stale HFP state.
     */
    private fun syncExclusiveFromControl(ctx: Context, controller: Any, parent: ViewGroup) {
        if (!authorized(controller)) return
        if (paintingUi.get()) return
        val adaptive = findByTag(parent, ADAPTIVE_TAG)

        val noise = readPresentationNoiseMode()

        if (noise != null) {
            val ui = noiseToUiCode(noise)
            if (ui != null) {
                // 页面打开后的 0/400/500ms 三次迟到同步走的就是这里。如果用户在窗口里已经点了
                // 另一格，Binder 回读到的还是耳机没确认完的旧模式 —— 无条件重画会让刚点的选择
                // 自己弹回去（正是 pendingNoiseMode 存在的理由）。此时什么都不做，留给
                // consumeServiceState 的宽限窗口去判定。
                val pending = pendingNoiseMode
                if (pending != null && pending != noise) {
                    log("skip exclusive sync: pending=$$pending confirmed=$$noise")
                    return
                }
                log("page open exclusive noise=$$noise ui=$$ui")
                lastSyncedNoiseMode = noise
                // Page-open read is the current truth: no optimistic selection pending.
                lastReportedNoiseMode = noise
                pendingNoiseMode = null
                applySelectionUi(
                    ctx,
                    controller,
                    parent,
                    selectedViewForUi(parent, controller, ui),
                    ui
                )
                // Beat HyperOS re-paint from stale HFP/mCurrentAnc transparency
                scheduleReassertSelection(ctx, controller, parent, noise, ui)
                return
            }
        }

        // Service not ready: do NOT trust system mCurrentAnc after CA (often stuck 通透).
        // Gray adaptive only; wait for bind + settle.
        styleModeItem(adaptive, ctx, controller, selected = false)
        adaptive?.isSelected = false
        lastUiAncCode = -1
        log("page open: control not ready, skip system mCurrentAnc fallback")
        // When AIDL binds, stateCallback / delayedRetry will exclusive-sync once
        scheduleSyncWhenBound(ctx, controller, parent)
    }

    /**
     * Opening Settings displays the shared operation or live state without writing a preference.
     */
    private fun readPresentationNoiseMode(): Int? {
        return try {
            val c = uiSnapshot ?: return null
            if (!c.connected) return null
            modeOperations.observe(c, android.os.SystemClock.uptimeMillis())?.let { return it.mode }
            c.intValues["noise_mode"]?.takeIf { it in NoiseMode.OFF..NoiseMode.ADAPTIVE }
        } catch (t: Throwable) {
            log("readPresentationNoiseMode fail: ${t.message}")
            null
        }
    }

    /**
     * HyperOS AncController may re-apply transparency from HFP after we paint preferred.
     * Re-assert the settled mode a few times on page open only.
     */
    private fun scheduleReassertSelection(
        ctx: Context,
        controller: Any,
        parent: ViewGroup,
        noise: Int,
        ui: Int
    ) {
        val seq = ++selectionSeq
        listOf(120L, 350L, 800L, 1600L).forEach { delay ->
            mainHandler.postDelayed({
                if (seq != selectionSeq) return@postDelayed
                if (adaptiveStrength.mountedFor(parent) && lastUiAncCode == ui) return@postDelayed
                if (paintingUi.get()) return@postDelayed
                if (lastController !== controller && lastController != null) return@postDelayed
                // Do not re-settle here — would kill live CA 通透 while still on page speaking.
                // Only re-apply the mode we already settled for this page open.
                log("reassert page selection noise=$noise ui=$ui d=$delay")
                applySelectionUi(
                    ctx,
                    controller,
                    parent,
                    selectedViewForUi(parent, controller, ui),
                    ui
                )
            }, delay)
        }
    }

    private fun scheduleSyncWhenBound(ctx: Context, controller: Any, parent: ViewGroup) {
        val seq = selectionSeq
        listOf(200L, 600L, 1200L).forEach { delay ->
            mainHandler.postDelayed({
                if (seq != selectionSeq || pendingNoiseMode != null) return@postDelayed
                if (paintingUi.get()) return@postDelayed
                // Settle again on late bind — page was opened before service connected
                val noise = readPresentationNoiseMode() ?: return@postDelayed
                val ui = noiseToUiCode(noise) ?: return@postDelayed
                // Only if still on this controller
                if (lastController !== controller && lastController != null) return@postDelayed
                log("late sync after bind noise=$$noise ui=$$ui")
                lastSyncedNoiseMode = noise
                lastReportedNoiseMode = noise
                pendingNoiseMode = null
                applySelectionUi(
                    ctx,
                    controller,
                    parent,
                    selectedViewForUi(parent, controller, ui),
                    ui
                )
                scheduleReassertSelection(ctx, controller, parent, noise, ui)
            }, delay)
        }
    }

    /**
     * Replace native 3-mode clicks so they always drive HyperPods AACP.
     * System setAncForUser for AirPods is often a silent no-op.
     */
    private fun wireNativeModeClicks(
        controller: Any,
        ctx: Context,
        parent: ViewGroup,
        off: View?,
        on: View?,
        transparent: View?
    ) {
        val clickEpoch = strengthEpoch
        fun wire(v: View?, noise: Int, ancCode: Int, name: String) {
            if (v == null) return
            // 2026-10-10 tag key 提为常量 TAG_WIRED
            v.setTag(TAG_WIRED, WIRED_TAG)
            v.isClickable = true
            v.isFocusable = true
            v.setOnClickListener {
                log("native mode click $name -noise=$noise")
                onModeClicked(ctx, controller, parent, v, noise, ancCode, clickEpoch)
            }
            // Child ImageView/TextView often steal touches -let parent receive
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    v.getChildAt(i).isClickable = false
                }
            }
        }
        wire(off, NoiseMode.OFF, ANC_OFF, "off")
        wire(on, NoiseMode.NOISE_CANCELLATION, ANC_ON, "anc")
        wire(transparent, NoiseMode.TRANSPARENCY, ANC_TRANSPARENT, "transparency")
    }

    /**
     * Fallback: find closeAnc/openAnc/transport by resource name, append sibling.
     *
     * Every bail-out below used to be a silent `return`, which is why this path never once showed
     * up in the logs (64 "adaptive added" entries in lsp_hp.txt are all `via AncController`, zero
     * `via root ids`). Each early exit now says which step failed, so the next real-device run
     * tells us exactly what to fix instead of us guessing.
     */
    private fun injectAdaptiveFromRoot(root: View, ctx: Context) {
        if (!root.isAttachedToWindow || root.rootView !== currentDecorView()) return
        if (adaptiveStrength.mountedIn(root)) return
        if (!authorized()) return
        // 阶段 2D 授权闸门（FromRoot 兜底路径同样要拦）。
        if (!SystemEnhancementGate.isEnabled(ctx)) {
            log("entitlement gate closed — root injection skipped")
            return
        }
        val modeRow = findModeRowByText(root)
        if (modeRow != null) {
            // Clone from a cell that actually carries a label — child 0 may be a divider or a bare
            // icon container, and cloning that yields an empty cell with no 自适应 text on it.
            val template = (0 until modeRow.childCount)
                .firstOrNull { collectText(modeRow.getChildAt(it), 2).isNotBlank() }
            if (template == null) {
                log("fromRoot: 放弃 —— 模式行里没有带文字的子 View，当模板")
                return
            }
            injectAdaptiveInto(modeRow, ctx, modeRow.getChildAt(template))
            return
        }
        // The controller path injects into its own container; if it already added one, adding a
        // second would put two 自适应 cells on the page.
        if (findByTag(root, ADAPTIVE_TAG) != null) {
            log("fromRoot: 跳过 —— 页面上已存在自适应格（controller 路径已注入）")
            return
        }

        // Ids are gone on HyperOS 4 (the page has three, none of them the mode cells), so this
        // branch only helps on older layouts. Text matching above is the real path.
        val closeAnc = findViewByIdName(root, "closeAnc")
            ?: findViewByIdName(root, "imageCloseAnc")
        val openAnc = findViewByIdName(root, "openAnc")
            ?: findViewByIdName(root, "imageopenAnc")
        val transport = findViewByIdName(root, "transport")
            ?: findViewByIdName(root, "headsetTransport")
            ?: findViewByIdName(root, "imageTransport")

        val templateRaw = transport ?: openAnc ?: closeAnc ?: run {
            // 只在第一次失败时打完整清单：注入每页会试两次，全量打印会淹没日志。
            if (!fromRootDiagDone) {
                fromRootDiagDone = true
                log("fromRoot: 放弃 —— 文字锚点与 id 锚点都没命中" +
                    "\n  页面里出现过的 id（前 $ID_NAME_SAMPLE 个）：${collectIdNames(root)}")
            }
            return
        }
        val modeItem = if (templateRaw is ImageView || templateRaw is TextView) {
            (templateRaw.parent as? View) ?: templateRaw
        } else {
            templateRaw
        }
        val parent = modeItem.parent as? ViewGroup ?: run {
            log("fromRoot: 放弃 —— 锚点 ${templateRaw.javaClass.simpleName} 没有 ViewGroup 父节点")
            return
        }
        if (parent.childCount < 3) {
            log("fromRoot: 放弃 —— 锚点父节点只有 ${parent.childCount} 个子 View（<3）")
            return
        }
        injectAdaptiveInto(parent, ctx, modeItem)
    }

    /**
     * Find the container holding the 关闭 / 降噪 / 通透 cells by their labels.
     *
     * Three things this must get right, all learned the hard way:
     *  - **Score only shallow text.** Reading the whole subtree makes an outer container (the page
     *    itself) score as high as the row, and since the walk starts at the root with a strict
     *    comparison, the outer container used to win every time — 自适应 would have been injected
     *    into the whole page.
     *  - **Do not stop early.** Bailing at the first 2-point node meant a 3-point real row further
     *    down could never win. The tree is small (depth ≪ 24), so just walk all of it.
     *  - **On a tie prefer the smaller container**: a row has few children, a page has many.
     */
    private fun findModeRowByText(root: View): ViewGroup? {
        var best: ViewGroup? = null
        var bestScore = 0
        var bestTexts: List<String> = emptyList()
        var visited = 0
        fun walk(v: View, depth: Int) {
            if (adaptiveStrength.owns(v)) return
            // Bounded on purpose: this runs on the main thread twice per page, and a settings page
            // with a filled RecyclerView can hold thousands of nodes.
            if (depth > 24 || visited++ > MODE_ROW_VISIT_LIMIT) return
            if (v is ViewGroup) {
                if (v.childCount in 3..32) {
                    // depth 2 covers both "TextView" and "LinearLayout > TextView" cells
                    val texts = (0 until v.childCount).map { collectText(v.getChildAt(it), 2) }
                    val s = ModeRowMatcher.score(texts)
                    val b = best
                    val smaller = b == null || v.childCount < b.childCount
                    if (s > bestScore || (s == bestScore && s > 0 && smaller)) {
                        bestScore = s
                        best = v
                        bestTexts = texts
                    }
                }
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        if (best == null || bestScore < ModeRowMatcher.MIN_HITS) return null
        log("fromRoot: 文字锚点命中 score=$bestScore texts=$bestTexts")
        return best
    }

    /** How many view nodes the mode-row search may visit before giving up. */
    private const val MODE_ROW_VISIT_LIMIT = 1500

    /**
     * Wire the native cells and append 自适应 to [parent].
     *
     * @param template the native cell we clone from and insert next to
     */
    private fun injectAdaptiveInto(parent: ViewGroup, ctx: Context, template: View) {
        if (!authorized()) return
        captureRow(parent)
        val clickEpoch = strengthEpoch
        // Same shallow read the matcher uses: an unlimited walk here would concatenate the whole
        // subtree of every cell on the main thread, right after the search that avoided exactly that.
        val texts = (0 until parent.childCount).map { collectText(parent.getChildAt(it), 2) }
        val hits = ModeRowMatcher.score(texts)
        if (hits < ModeRowMatcher.MIN_HITS) {
            log("fromRoot: 放弃 —— 文字不够（$hits < ${ModeRowMatcher.MIN_HITS}）：$texts")
            return
        }

        ensureService(ctx.applicationContext)

        // Bind by identity before/after App-order reordering; positions are not mode IDs.
        if (parent.childCount >= 3) {
            val modes = listOf(
                NoiseMode.OFF to ANC_OFF,
                NoiseMode.NOISE_CANCELLATION to ANC_ON,
                NoiseMode.TRANSPARENCY to ANC_TRANSPARENT
            )
            val plan = NativeModeBinder.plan(
                (0 until parent.childCount).map {
                    val child = parent.getChildAt(it)
                    if (child.tag == ADAPTIVE_TAG) "" else collectText(child, 2)
                }
            )
            for (i in plan.indices) {
                val modeIndex = plan[i]
                if (modeIndex == NativeModeBinder.SKIP) continue
                val child = parent.getChildAt(i)
                val (noise, anc) = modes[modeIndex]
                child.isClickable = true
                child.setOnClickListener {
                    log("root-wired click i=$i mode=$modeIndex noise=$noise")
                    try {
                        onModeClicked(ctx, lastController, parent, child, noise, anc, clickEpoch)
                    } catch (t: Throwable) {
                        log("mode click fail: ${t.javaClass.simpleName} ${t.message}")
                    }
                }
            }
        }

        val existing = findByTag(parent, ADAPTIVE_TAG)
        if (existing != null) {
            val offView = (0 until parent.childCount).map { parent.getChildAt(it) }.firstOrNull {
                collectText(it, 2).contains("关") || collectText(it, 2).equals("Off", ignoreCase = true)
            }
            val onView = (0 until parent.childCount).map { parent.getChildAt(it) }.firstOrNull {
                collectText(it, 2).contains("降") || collectText(it, 2).contains("Noise", ignoreCase = true)
            }
            val transView = (0 until parent.childCount).map { parent.getChildAt(it) }.firstOrNull {
                collectText(it, 2).contains("通") || collectText(it, 2).contains("Trans", ignoreCase = true)
            }
            reorderToAppleLayout(parent, offView, onView, transView, existing)
            equalizeWeights(parent)
            return
        }

        // 同上一处：能力不支持/型号未知时不造格。
        if (!adaptiveAudioSupported()) return

        val adaptive = cloneNativeModeItem(ctx, template, parent)
        adaptive.tag = ADAPTIVE_TAG
        adaptive.contentDescription = ModuleStrings.resolve(ctx, "inject_a11y_adaptive")
        styleModeItem(adaptive, ctx, lastController, selected = false)
        adaptive.setOnClickListener {
            try {
                onModeClicked(ctx, lastController, parent, adaptive, NoiseMode.ADAPTIVE, UI_ADAPTIVE, clickEpoch)
            } catch (t: Throwable) {
                log("adaptive click fail: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        if (adaptive.parent == null) {
            parent.addView(adaptive)
        }
        val offView = (0 until parent.childCount).map { parent.getChildAt(it) }.firstOrNull {
            it !== adaptive && (collectText(it, 2).contains("关") || collectText(it, 2).equals("Off", ignoreCase = true))
        }
        val onView = (0 until parent.childCount).map { parent.getChildAt(it) }.firstOrNull {
            it !== adaptive && (collectText(it, 2).contains("降") || collectText(it, 2).contains("Noise", ignoreCase = true))
        }
        val transView = (0 until parent.childCount).map { parent.getChildAt(it) }.firstOrNull {
            it !== adaptive && (collectText(it, 2).contains("通") || collectText(it, 2).contains("Trans", ignoreCase = true))
        }
        reorderToAppleLayout(parent, offView, onView, transView, adaptive)
        equalizeWeights(parent)
        log("adaptive added via root ids parent=${parent.javaClass.simpleName} texts=$texts")
    }

    private fun onModeClicked(
        ctx: Context,
        controller: Any?,
        parent: ViewGroup,
        selected: View,
        noiseMode: Int,
        ancCode: Int,
        expectedEpoch: Long
    ) {
        if (expectedEpoch != strengthEpoch || !authorized(controller) || ownedRows[parent] != pageSupport) return
        log("onModeClicked noise=$noiseMode anc=$ancCode")
        dispatchNoiseMode(ctx, noiseMode, showToast = false) {
            selectionSeq++
            // Paint the tap right away. The headset may never echo a LISTENING_MODE
            // notification, and waiting for one made the row look dead / unresponsive.
            beginPendingMode(noiseMode)
            // Re-tapping the current mode must not pay for another full repaint.
            if (lastUiAncCode != ancCode) {
                applySelectionUi(ctx, controller ?: lastController, parent, selected, ancCode)
            }
        }
        // UI only: the pending timeout can restore readback, but cannot send another command.
    }

    /**
     * When AirPods change mode by themselves (conversation awareness, stem, etc.),
     * mirror selection on the system AncController row.
     */
    private fun syncNativeUiToNoiseMode(noiseMode: Int) {
        val ancCode = noiseToUiCode(noiseMode) ?: return
        val controller = lastController ?: return
        val mAncOff = getFieldView(controller, "mAncOff") ?: return
        val parent = mAncOff.parent as? ViewGroup ?: return
        val ctx = mAncOff.context ?: findContextFrom(controller) ?: return
        if (lastSyncedNoiseMode == noiseMode && lastUiAncCode == ancCode) return

        log("sync UI from headset noise=$noiseMode anc=$ancCode")
        lastSyncedNoiseMode = noiseMode
        // UI only - do NOT send another AACP setNoiseMode
        applySelectionUi(ctx, controller, parent, selectedViewForUi(parent, controller, ancCode), ancCode)
    }

    private fun noiseToUiCode(noise: Int): Int? = when (noise) {
        NoiseMode.OFF -> ANC_OFF
        NoiseMode.NOISE_CANCELLATION -> ANC_ON
        NoiseMode.TRANSPARENCY -> ANC_TRANSPARENT
        NoiseMode.ADAPTIVE -> UI_ADAPTIVE
        else -> null
    }

    private fun selectedViewForUi(parent: ViewGroup, controller: Any, uiCode: Int): View {
        return when (uiCode) {
            ANC_OFF -> getFieldView(controller, "mAncOff")
            ANC_ON -> getFieldView(controller, "mAncOn")
            ANC_TRANSPARENT -> getFieldView(controller, "mAncTransparent")
            UI_ADAPTIVE -> findByTag(parent, ADAPTIVE_TAG)
            else -> null
        } ?: parent
    }

    /**
     * Drive native [updateView] for modes 1/2/3; adaptive is styled separately.
     * Uses [selectionSeq] so fast taps never leave adaptive label stuck on blue.
     */
    /**
     * @param uiCode system 1/2/3 OR [UI_ADAPTIVE]=100 — never NoiseMode (0..3) raw!
     */
    private fun applySelectionUi(
        ctx: Context,
        controller: Any?,
        parent: ViewGroup,
        selected: View,
        uiCode: Int
    ) {
        if (!authorized(controller)) return
        captureRow(parent)
        if (!paintingUi.compareAndSet(false, true)) {
            log("applySelectionUi skipped (already painting)")
            return
        }
        try {
            lastSyncedNoiseMode = ancCodeToNoise(uiCode) ?: lastSyncedNoiseMode
            resetRowAlpha(parent)

            val adaptive = findByTag(parent, ADAPTIVE_TAG)
            val wantAdaptive = uiCode == UI_ADAPTIVE
            // 自适应格还没造出来（宿主重建了模式行 / 首次 updateView 早于注入）时**不能记账**：
            // 原来先写 lastUiAncCode，随后 styleModeItem(null) 什么都不做 —— 整排没有一格被选中，
            // 而 consumeServiceState 见"已画过"就再也不会补画，日志却照样打 paint exclusive。
            // 现在延后这一笔并排一次重画，等格子造好再补上。
            if (wantAdaptive && adaptive == null) {
                log("paint deferred: adaptive cell missing (uiCode=$uiCode) — will retry")
                scheduleReassertPaintedMode()
                return
            }
            lastUiAncCode = uiCode
            // Only 1/2/3 are valid for system updateView — never 100, never NoiseMode.ADAPTIVE(3)
            val systemAnc = if (uiCode in 1..3) uiCode else 0

            log("paint exclusive uiCode=$uiCode systemAnc=$systemAnc adaptive=$wantAdaptive")

            // 2) Native three: exactly one selected OR all off if adaptive
            if (controller != null) {
                try {
                    // Never pass UI_ADAPTIVE(100) or NoiseMode.ADAPTIVE(3) into system API
                    callUpdateView(controller, ctx, systemAnc)
                    // 采样必须在 forceNativeDrawables **之前**：那一步会把 cachedTextColor* 写进三个 label，
                    // 之后再采样只会读回自己刚写的值 —— 缓存永远停在硬编码初值，自适应标签颜色与旁边三格不一致。
                    refreshTextColorCache(
                        controller,
                        activeAnc = if (wantAdaptive) 0 else systemAnc
                    )
                    // Explicit drawable swap — source of truth for dual-select bugs
                    forceNativeDrawables(
                        controller,
                        ctx,
                        selectedSystemAnc = if (wantAdaptive) 0 else systemAnc
                    )
                    runCatching {
                        XposedHelpers.setIntField(
                            controller,
                            "mCurrentAnc",
                            if (wantAdaptive) 0 else systemAnc
                        )
                    }
                } catch (t: Throwable) {
                    log("native updateView fail: $t")
                }
            }

            // 3) Adaptive chrome only when chosen (mutually exclusive with 通透 etc.)
            styleModeItem(adaptive, ctx, controller, selected = wantAdaptive)
            adaptive?.isSelected = wantAdaptive
            paintExclusiveFlags(parent, adaptive, selected, wantAdaptive)
            syncOffModeAvailability()
            equalizeWeights(parent)
        } finally {
            paintingUi.set(false)
        }
    }

    /**
     * Force native L/R/C mode icons to on/off drawables by name.
     * @param selectedSystemAnc 0 = all off; 1/2/3 = that one on
     */
    private fun forceNativeDrawables(controller: Any, ctx: Context, selectedSystemAnc: Int) {
        data class Cell(val cellF: String, val imageF: String, val textF: String, val off: String, val on: String, val code: Int)
        val cells = listOf(
            Cell("mAncOff", "mAncOffImage", "mAncOffText", "closeanc_off", "closeanc_on", ANC_OFF),
            Cell("mAncOn", "mAncOnImage", "mAncOnText", "openanc_off", "openanc_on", ANC_ON),
            Cell(
                "mAncTransparent", "mAncTransparentImage", "mAncTransparentText",
                "transparent_off", "transparent_on", ANC_TRANSPARENT
            )
        )
        for (c in cells) {
            val on = c.code == selectedSystemAnc
            getFieldView(controller, c.cellF)?.let {
                it.isSelected = on
                it.alpha = 1f
            }
            val iv = getFieldView(controller, c.imageF) as? ImageView
            if (iv != null) {
                setSystemDrawable(iv, ctx, if (on) c.on else c.off)
                // 2026-10-10 夜判定统一走 NightMode（插件 View 上下文的 uiMode 会误报浅色）
                val night = NightMode.isNight(ctx)
                if (!on && night && c.code == ANC_TRANSPARENT) {
                    // Native night transparent_off omits the 60% glyph alpha used by
                    // the other unselected modes. Keep its geometry and 15% disc.
                    setModuleDrawable(iv, ctx, "ic_native_transparent_off_night")
                }
                if (on && night && c.code != ANC_TRANSPARENT) {
                    // The native night off/ANC vectors use a 130-unit solid disc.
                    // Match transparency's 162-unit canvas, gap and selected outer ring.
                    // 2026-10-10 环色改用常量 NIGHT_RING_COLOR（条件本身未改）
                    // 上面的 setSystemDrawable 失败（宿主资源改名）时 iv 里还是上一次套好的环：
                    // 再套一层就是环套环，层数和 intrinsic 尺寸每画一次都涨（审计 2026-10-29，OI-K206 ⑤）。
                    iv.drawable?.takeIf { it !is SelectedModeRingDrawable }
                        ?.let { iv.setImageDrawable(SelectedModeRingDrawable(it, NIGHT_RING_COLOR)) }
                }
                try {
                    XposedHelpers.callMethod(controller, "updateImageParament", iv, on, ctx)
                } catch (_: Throwable) {
                }
            }
            val tv = getFieldView(controller, c.textF) as? TextView
            tv?.setTextColor(if (on) cachedTextColorSelected else cachedTextColorUnselected)
        }

        // Selection chrome belongs to each icon; no cross-cell background copying.
    }

    private fun paintExclusiveFlags(
        parent: ViewGroup,
        adaptive: View?,
        selectedNativeOrAdaptive: View,
        adaptiveSelected: Boolean
    ) {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val isAd = adaptive != null && (child === adaptive || child.tag == ADAPTIVE_TAG)
            child.isSelected = if (isAd) {
                adaptiveSelected
            } else {
                !adaptiveSelected && (
                    child === selectedNativeOrAdaptive ||
                        isSameModeCell(child, selectedNativeOrAdaptive)
                    )
            }
            child.alpha = 1f
        }
        adaptive?.isSelected = adaptiveSelected
    }

    private fun isSameModeCell(a: View, b: View): Boolean {
        if (a === b) return true
        // selected may be image/text child of mode cell
        var p: android.view.ViewParent? = b.parent
        while (p is View) {
            if (p === a) return true
            p = p.parent
        }
        p = a.parent
        while (p is View) {
            if (p === b) return true
            p = p.parent
        }
        return false
    }

    /**
     * Sample text colors from the three native mode labels after [updateView].
     * @param activeAnc currently selected native code 1/2/3, or 0 if none (adaptive).
     */
    private fun refreshTextColorCache(controller: Any, activeAnc: Int) {
        val pairs = listOf(
            ANC_OFF to "mAncOffText",
            ANC_ON to "mAncOnText",
            ANC_TRANSPARENT to "mAncTransparentText"
        )
        var sel: Int? = null
        var unsel: Int? = null
        for ((code, field) in pairs) {
            val tv = getFieldView(controller, field) as? TextView ?: continue
            val c = tv.currentTextColor
            if (activeAnc != 0 && code == activeAnc) {
                sel = c
            } else {
                // Prefer an unselected label's color
                if (unsel == null || (activeAnc != 0 && code != activeAnc)) {
                    unsel = c
                }
            }
        }
        // If all three unselected, any label is unselected color
        if (activeAnc == 0) {
            for ((_, field) in pairs) {
                val tv = getFieldView(controller, field) as? TextView ?: continue
                unsel = tv.currentTextColor
                break
            }
        }
        if (sel != null) cachedTextColorSelected = sel
        if (unsel != null) cachedTextColorUnselected = unsel
    }

    private fun callUpdateView(controller: Any, ctx: Context, ancCode: Int) {
        try {
            XposedHelpers.callMethod(controller, "updateView", ctx, ancCode)
        } catch (_: Throwable) {
            // Some builds only expose updateAncState which posts to UI
            try {
                XposedHelpers.callMethod(controller, "updateAncState", ancCode)
            } catch (t: Throwable) {
                log("updateAncState fail: $t")
            }
        }
    }

    /**
     * Adaptive icon = person + sparkles; chrome matches openanc_off / openanc_on.
     * Text color uses [cachedTextColorSelected]/[cachedTextColorUnselected] sampled
     * from the three native labels (exact match), not hardcoded darker grays.
     */
    private fun styleModeItem(
        item: View?,
        ctx: Context,
        controller: Any?,
        selected: Boolean
    ) {
        if (item == null) return
        item.alpha = 1f
        // 2026-10-10 tag key 提为常量 TAG_SELECTED
        item.setTag(TAG_SELECTED, if (selected) 1 else 0)

        val tv = findFirstTextView(item)
        val iv = findFirstImageView(item)

        if (tv != null) {
            tv.alpha = 1f
            tv.setTextColor(
                if (selected) cachedTextColorSelected else cachedTextColorUnselected
            )
            // Size/typeface from any native label
            val refTv = if (controller != null) {
                getFieldView(controller, "mAncOffText") as? TextView
                    ?: getFieldView(controller, "mAncOnText") as? TextView
            } else null
            if (refTv != null) {
                tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, refTv.textSize)
                tv.typeface = refTv.typeface
            } else {
                tv.typeface = Typeface.DEFAULT
            }
        }

        if (iv != null) {
            iv.alpha = 1f
            iv.scaleType = ImageView.ScaleType.FIT_CENTER

            // Mirror the native mode icons' alpha / tint / filter instead of clearing them.
            // The three system discs are plain vectors in both themes, but if HyperOS ever
            // tints them, an untinted clone would be the odd one out colour-wise.
            val refIv = if (controller != null) {
                val want = if (selected) "mAncOnImage" else "mAncOffImage"
                (getFieldView(controller, want) as? ImageView)
                    ?: (getFieldView(controller, "mAncOffImage") as? ImageView)
                    ?: (getFieldView(controller, "mAncOnImage") as? ImageView)
            } else null
            if (refIv != null) {
                iv.imageAlpha = refIv.imageAlpha
                iv.imageTintList = refIv.imageTintList
                iv.imageTintMode = refIv.imageTintMode
                val refFilter = refIv.colorFilter
                if (refFilter != null) iv.setColorFilter(refFilter) else iv.clearColorFilter()
            } else {
                iv.imageTintList = null
                iv.clearColorFilter()
            }

            val resName = if (selected) "ic_mode_adaptive_on" else "ic_mode_adaptive_off"
            if (!setModuleDrawable(iv, ctx, resName)) {
                val fallback = if (selected) "openanc_on" else "openanc_off"
                setSystemDrawable(iv, ctx, fallback)
            }

            // Mirror the native cells exactly: a selected cell's icon box grows
            // (headset_unset_dimens → headset_set_dimens, 130 → 162 raw; the box is then
            // min(MATCH_PARENT width, that height) after FIT_CENTER, which is why a selected
            // 关闭/降噪 measures 188px and an unselected one 152px on this device).
            //
            // We assign the two LayoutParams ourselves instead of calling the native
            // updateImageParament(): that method sets them and THEN calls
            // accessibilityForAncModeSelected(), which throws for our cloned (non-native) cell —
            // the throw used to land in the fallback below and put the *unselected* size back,
            // pinning 自适应 at 152px while a selected native cell is 188px.
            if (controller != null && refIv != null) {
                val lp = iv.layoutParams
                val rlp = refIv.layoutParams
                if (lp != null && rlp != null) {
                    val native = resolvePluginInteger(
                        ctx,
                        if (selected) "headset_set_dimens" else "headset_unset_dimens",
                        -1
                    )
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.height = if (native > 0) native else rlp.height
                    iv.layoutParams = lp
                    log(
                        "adaptive icon box selected=" + selected + " h=" + lp.height +
                            " native=" + native + " ref=" + rlp.height
                    )
                }
            }
            iv.invalidate()
            adaptiveStrength.render(selected)
        }
    }

    /** Load drawable from HyperPods module package (works inside Settings process). */    private fun setModuleDrawable(iv: ImageView, ctx: Context, name: String): Boolean {
        for (pkg in servicePackages) {
            try {
                // Use host UI mode so drawable-night matches Settings light/dark
                val base = ctx.createPackageContext(pkg, 0)
                val modCtx = try {
                    base.createConfigurationContext(ctx.resources.configuration)
                } catch (_: Throwable) {
                    base
                }
                val id = modCtx.resources.getIdentifier(name, "drawable", pkg)
                if (id != 0) {
                    val d = modCtx.resources.getDrawable(id, modCtx.theme)
                        ?.constantState?.newDrawable(modCtx.resources)?.mutate()
                    if (d != null) {
                        iv.setImageDrawable(d)
                        return true
                    }
                }
            } catch (t: Throwable) {
                log("setModuleDrawable $pkg/$name: ${t.message}")
            }
        }
        reportHostResourceMiss("drawable", name)
        return false
    }

    private fun equalizeWeights(parent: ViewGroup) {
        if (!authorized() || ownedRows[parent] != pageSupport) return
        val clickEpoch = strengthEpoch
        if (adaptiveStrength.mount(parent) { noise ->
                val code = noiseToUiCode(noise)
                if (code == null) false else {
                    val before = selectionSeq
                    val selected = lastController?.let { selectedViewForUi(parent, it, code) } ?: parent
                    onModeClicked(parent.context, lastController, parent, selected, noise, code, clickEpoch)
                    selectionSeq != before
                }
            }) return
        if (parent !is LinearLayout) return
        if (parent.orientation != LinearLayout.HORIZONTAL) return
        if (parent.getTag(TAG_STRENGTH_LAYOUT) == null) {
            parent.setTag(TAG_STRENGTH_LAYOUT, true)
            parent.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
                if (r - l != oldR - oldL) equalizeWeights(parent)
            }
        }
        val children = (0 until parent.childCount).map { parent.getChildAt(it) }
            .filter { it.visibility != View.GONE }
        if (children.isEmpty()) return
        val available = parent.width - parent.paddingLeft - parent.paddingRight
        val adaptiveIndex = children.indexOfFirst { it.tag == ADAPTIVE_TAG && it.isSelected }
        val cells = NativeModeRowGeometry.cells(available, children.size, adaptiveIndex,
            parent.resources.displayMetrics.density)
        children.forEachIndexed { index, child ->
            val lp = child.layoutParams as? LinearLayout.LayoutParams ?: return@forEachIndexed
            val cell = cells[index]
            val width = cell.width
            val weight = if (available <= 0) 1f else 0f
            if (lp.width != width || lp.weight != weight || lp.leftMargin != cell.left || lp.rightMargin != cell.right) {
                lp.width = width.coerceAtLeast(0)
                lp.weight = weight
                lp.leftMargin = cell.left
                lp.rightMargin = cell.right
                child.layoutParams = lp
            }
        }
    }

    private fun findAdaptiveInController(controller: Any): View? {
        val mAncView = getFieldView(controller, "mAncView")
        if (mAncView != null) {
            findByTag(mAncView, ADAPTIVE_TAG)?.let { return it }
        }
        for (f in listOf("mAncOff", "mAncOn", "mAncTransparent")) {
            val v = getFieldView(controller, f) ?: continue
            val p = v.parent as? ViewGroup ?: continue
            findByTag(p, ADAPTIVE_TAG)?.let { return it }
        }
        return null
    }

    /** Diagnostic: every distinct id name on the page, so a failing match can be fixed from evidence. */
    private fun collectIdNames(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View, depth: Int) {
            if (adaptiveStrength.owns(v)) return
            if (out.size >= ID_NAME_SAMPLE || depth > 24) return
            try {
                val id = v.id
                if (id != View.NO_ID && id != 0) {
                    val name = try {
                        v.resources.getResourceEntryName(id)
                    } catch (_: Throwable) {
                        null
                    }
                    if (name != null && !out.contains(name)) out.add(name)
                }
            } catch (_: Throwable) {
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        return out
    }

    /**
     * Decor view of the page that is on screen right now. The battery injector falls back to it
     * when every controller it captured points at a view tree the page has already replaced.
     */
    fun currentDecorView(): View? {
        val act = pageActivity ?: return null
        return try {
            val dv = act.window?.decorView
            if (dv != null && dv.isAttachedToWindow) dv else null
        } catch (_: Throwable) {
            null
        }
    }

    fun trackPageActivity(activity: android.app.Activity?) {
        activity?.let(::bindSupport)
        if (activity != null && !activity.isDestroyed && !activity.isFinishing) {
            if (pagePaused) rebindAttempts = 0
            pagePaused = false
            if (activity !== pageActivity) {
                withdrawAdaptive()
                pageSupport = null
                lastController = pageControllers[activity]?.get()
                setPageActivity(activity)
                // Revoke old-page results even if Android keeps the same service binding.
                subscribeSnapshot()
                // 设置页在 = 用户在看，控制通道应该立刻拉回来（connect1）。
                // 必须走 Binder：本文件跑在 settings 进程，进程内计数传不到 App 进程的会话。
            }
            if (!uiSurfaceTracked) {
                uiSurfaceTracked = true
                notifySurfaceAsync(true)
            }
            snapshotSubscription?.setActive(true)
            setPageActivity(activity)
            refreshCurrentPage()
        }
    }

    internal fun pausePageForActivity(activity: android.app.Activity?) {
        if (activity == null || activity !== pageActivity) return
        pagePaused = true
        if (uiSurfaceTracked) {
            uiSurfaceTracked = false
            notifySurfaceAsync(false)
        }
        snapshotSubscription?.setActive(false)
        strengthWriteAccess = null
        strengthEpoch++
        selectionSeq++
        adaptiveStrength.cancelInput()
        clearPendingMode()
        deferredPageRefresh = null
        mainHandler.removeCallbacksAndMessages(null)
        pendingEnsureAdaptive = null
        pendingRebind?.let(serviceResultHandler::removeCallbacks)
        pendingRebind = null
    }

    fun releasePageForActivity(activity: android.app.Activity?) {
        if (activity != null && activity === pageActivity) releasePage()
    }

    /**
     * 这台耳机现在报不报「自适应音频」能力。
     *
     * 与 `NativeAdaptiveStrength.active()` 同一口径：**型号未知一律当作不支持**（延后造格），
     * 等连上/读到型号后由状态回调重新走一遍造格流程。
     */
    private fun adaptiveAudioSupported(): Boolean {
        return try {
            if (!authorized()) return false
            val c = uiSnapshot ?: return false
            val model: String = c.textValues["model_number"].orEmpty()
            val supported = c.connected && model.isNotEmpty() &&
                AirPodsModels.of(model).supports(Capability.ADAPTIVE_AUDIO)
            if (!supported) {
                log("adaptive cell deferred: connected=${c.connected} model=$model")
            }
            supported
        } catch (_: Throwable) {
            false
        }
    }

    private fun releasePage() {
        pagePaused = true
        pageActivity?.let { pageControllers.remove(it) }
        withdrawAdaptive()
        pageSupport = null
        controllerSupports.clear()
        removeSupportListener?.invoke(); removeSupportListener = null
        strengthEpoch++
        snapshotSubscription?.close()
        snapshotSubscription = null
        adaptiveStrength.release()
        if (uiSurfaceTracked) {
            uiSurfaceTracked = false
            notifySurfaceAsync(false)
        }
        setPageActivity(null)
        selectionSeq++
        deferredPageRefresh = null
        mainHandler.removeCallbacksAndMessages(null)
        unregisterStateCallbackAsync()
        pendingHostReport = null
        hostReportSequence++
        stateCallback = null
        stateCallbackRegistered = false
        val context = boundContext
        boundContext = null
        if (bindingActive && context != null) runCatching { context.unbindService(connection) }
        bindingActive = false
        connection = newConnection()
        pendingRebind?.let(serviceResultHandler::removeCallbacks)
        pendingRebind = null
        rebindAttempts = 0
        control = null
        bound = false
        lastController = null
        lastEnsureAt = 0L
        lastSyncedNoiseMode = -1
        lastUiAncCode = -1
        lastReportedNoiseMode = -1
        latestReportedNoiseMode = -1
        pendingNoiseMode = null
        modeOperations.clear()
        // 两个注入器各管自己的轮询和服务绑定：前一个抛异常不能把后一个的清理一起跳过
        // （电量卡的 1 秒轮询只在 BatteryUiInjector 自己的 releasePage 里移除）。
        runCatching { FeatureUiInjector.releasePage() }.onFailure { log("feature releasePage failed: $it") }
        runCatching { BatteryUiInjector.releasePage() }.onFailure { log("battery releasePage failed: $it") }
    }

    private fun ensureService(appContext: Context?) {
        if (appContext == null) return
        bindSupport(appContext)
        // 只有"绑上了而且真的拿到了控制接口"才算就绪；bound 为真但 control 为空是死状态，必须重绑。
        if (bound && control != null) return
        if (bindingActive && !bound) retireBinding()
        val now = System.currentTimeMillis()
        // Throttle startForegroundService spam (was flooding NotificationService)
        val shouldStart = now - lastEnsureAt > 2500L
        if (shouldStart) {
            lastEnsureAt = now
            for (pkg in servicePackages) {
                try {
                    val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(pkg, SERVICE_CLASS))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appContext.startForegroundService(intent)
                    } else {
                        appContext.startService(intent)
                    }
                    log("ensureService start $pkg")
                    break
                } catch (t: Throwable) {
                    log("startService $pkg: ${t.message}")
                }
            }
        }
        for (pkg in servicePackages) {
            try {
                val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(pkg, SERVICE_CLASS))
                if (appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                    boundContext = appContext
                    bindingActive = true
                    bound = true
                    log("bind $pkg ok")
                    return
                }
            } catch (t: Throwable) {
                log("bind $pkg: $t")
            }
        }
    }

    private fun subscribeSnapshot() {
        snapshotSubscription?.close()
        var previousIdentity: Pair<Long, String>? = null
        snapshotSubscription = control?.let { api -> snapshotReader.subscribe(api) { state ->
            val identity = state?.let { it.sessionId to it.deviceAddress }
            if (previousIdentity != null && previousIdentity != identity) {
                strengthEpoch++
                adaptiveStrength.cancelInput()
                clearPendingMode()
            }
            previousIdentity = identity
            lastConnected = state?.connected == true
            linkState = state?.linkState ?: 2
            latestReportedNoiseMode = state?.intValues?.get("noise_mode") ?: -1
            if (state != null) BatteryUiInjector.onServiceSnapshot(api, state)
            if (lastConnected) {
                refreshAfterStatePush()
            } else {
                syncOffModeAvailability()
                adaptiveStrength.refresh()
                clearPendingMode()
            }
        } }?.also { it.setActive(!pagePaused) }
    }

    /** 状态推送后的页面刷新：模式动画窗口内推迟并合并，其余情况立即执行。 */
    private fun refreshAfterStatePush() {
        val since = android.os.SystemClock.uptimeMillis() - modeDispatchedAtMs
        if (modeDispatchedAtMs != 0L && since in 0 until MODE_SETTLE_MS) {
            if (deferredPageRefresh != null) return
            val page = pageActivity ?: return
            val r = Runnable {
                deferredPageRefresh = null
                if (pageActivity !== page || !lastConnected) return@Runnable
                refreshCurrentPage()
                consumeServiceState()
            }
            deferredPageRefresh = r
            mainHandler.postDelayed(r, MODE_SETTLE_MS - since)
            return
        }
        refreshCurrentPage()
        consumeServiceState()
    }

    private var connection: ServiceConnection = newConnection()

    /** A disconnected registration may reconnect itself; retire it only for an explicit retry. */
    private fun retireBinding() {
        val context = boundContext
        if (bindingActive && context != null) runCatching { context.unbindService(connection) }
        bindingActive = false
        boundContext = null
        connection = newConnection()
    }

    private fun clearControlSnapshot() {
        strengthEpoch++
        snapshotSubscription?.close()
        snapshotSubscription = null
        unregisterStateCallbackAsync()
        pendingHostReport = null
        hostReportSequence++
        stateCallback = null
        stateCallbackRegistered = false
        control = null
        bound = false
        lastConnected = false
        adaptiveStrength.refresh()
        clearPendingMode()
    }

    private fun scheduleRebind(context: Context) {
        pendingRebind?.let(serviceResultHandler::removeCallbacks)
        pendingRebind = null
        if (pagePaused || pageActivity == null || rebindAttempts >= 2) return
        val expectedPage = pageActivity
        val expectedConnection = connection
        val task = Runnable {
            pendingRebind = null
            if (pagePaused || pageActivity !== expectedPage || connection !== expectedConnection || bound) return@Runnable
            rebindAttempts++
            retireBinding()
            ensureService(context)
        }
        pendingRebind = task
        serviceResultHandler.postDelayed(task, 500L * (rebindAttempts + 1))
    }

    private fun newConnection(): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            // Ordinary disconnect keeps the registration until Android reconnects or our
            // bounded retry explicitly retires it. A terminal/old registration cannot return.
            if (!bindingActive) return
            if (connection !== this) return
            strengthEpoch++
            snapshotSubscription?.close()
            unregisterStateCallbackAsync()
            pendingHostReport = null
            hostReportSequence++
            control = IAirPodsControl.Stub.asInterface(service)
            if (control == null) { onNullBinding(name); return }
            pendingRebind?.let(serviceResultHandler::removeCallbacks)
            pendingRebind = null
            rebindAttempts = 0
            stateCallback = control?.let(::newStateCallback)
            stateCallbackRegistered = false
            subscribeSnapshot()
            bound = true
            log("control connected")
            // Opening the page subscribes to state; it must not reconnect or claim audio.
            // Read the service-confirmed mode without rewriting its preference.

            // Headset-side mode changes (conversation awareness → transparency, etc.)
            // 这里原来 `control?.` 短路也照样打 "registered"：control 为 null、或 registerCallback 抛
            // DeadObject/RemoteException 时，日志说谎，而且整排从此不再跟随耳机侧改动（那之后
            // consumeServiceState 没有任何触发源）。现在如实记成功/失败，并留一个"没注册上"的标志。
            registerStateCallbackAsync()
            // OI-K167 复核 L2：冷启动时 1.5s 的上报可能赶在 bind 之前（control 为空就整轮跳过）。
            // 绑定成功补一次，避免「明明接上了却一直灰」。
            mainHandler.post { runCatching { reportHostWiringToService(boundContext?.applicationContext) } }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (connection !== this || !bindingActive) return
            val retryContext = boundContext
            clearControlSnapshot()
            log("control disconnected")
            if (retryContext != null) scheduleRebind(retryContext)
        }

        private fun terminalBinding() {
            if (connection !== this || !bindingActive) return
            val retryContext = boundContext
            clearControlSnapshot()
            retireBinding()
            if (retryContext != null) scheduleRebind(retryContext)
        }

        override fun onBindingDied(name: ComponentName?) = terminalBinding()

        override fun onNullBinding(name: ComponentName?) = terminalBinding()
    }
}
