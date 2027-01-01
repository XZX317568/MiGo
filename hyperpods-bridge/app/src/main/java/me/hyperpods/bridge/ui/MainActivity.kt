package me.hyperpods.bridge.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import java.util.concurrent.Executors
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import androidx.core.widget.NestedScrollView
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.FindRouteHandle
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.AppleFirmwareVersion
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.backend.ScopedRenameEdit
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.utils.AudioPlayer
import me.hyperpods.bridge.utils.FindToneSession
import kotlin.math.abs

/**
 * App 主界面 —— 一比一还原 Apple「AirPods 设置」（用户 2026-10-10：**要做到以假乱真**）。
 *
 * 分工（两条界面，两个目标）：
 *   · 系统设置里注入的那一页：内容/顺序照 Apple，**样式保持 HyperOS 原生**；
 *   · 本 App：从结构到控件到动效都照 Apple —— [IosRow] / [IosCard] / [IosSwitch] / [IosSegmented] /
 *     [IosOptionRow] / [IosBatteryView]。
 *
 * "以假乱真"这一轮补掉的四处 Android 味：
 *   1. 选项不再用 AlertDialog（Apple 是"进单选页 + 右侧蓝勾"）→ [openChoicePage]；
 *   2. 重命名不再用弹窗（Apple 是"进一个带输入框的页"，空名字时「完成」是灰的）→ [openRenamePage]；
 *   3. 切页不再瞬间替换（Apple 是右进左出的推入动画 + 标题淡入）→ [renderPage]；
 *   4. 导航栏不再只有一个光秃秃的箭头（Apple 是「‹ 上一页标题」+ 居中标题 + 滚动后浮出的细线）。
 *
 * 这里只管三件事：绑 AIDL、页面栈、必须 Activity 才能做的事。行自己按 [HpControlBus] 同步。
 */
open class MainActivity : AppCompatActivity(), IosHost {
    protected open fun previewControl(): IAirPodsControl? = null

    /** 页面栈里的一页：静态页给 layoutRes，动态页（单选 / 重命名）给 builder。 */
    private class PageEntry(
        var title: CharSequence,
        val key: String,
        val layoutRes: Int = 0,
        val builder: ((Context) -> View)? = null,
        val actionLabelRes: Int = 0,
        val onAction: (() -> Unit)? = null,
        scrollY: Int = 0
    ) {
        val position = PageScrollState(scrollY)
        var viewState: Bundle? = null
    }

    private var control: IAirPodsControl? = null
    private var diagnosticsView: DiagnosticsView? = null
    private var diagnosticConsent: android.app.Dialog? = null
    private var diagnosticIssuesSheet: DiagnosticIssuesSheet? = null
    private var presentIssuesSheetOnScanComplete = false
    private val diagnosticsModel by lazy { ViewModelProvider(this)[DiagnosticsModel::class.java] }
    private var serviceBound = false
    /** bindService registration exists even before, or temporarily without, a live Binder. */
    private var serviceBindingRegistered = false
    /** 本实例是否已登记进 [liveInstances]（见 [untrackActivityInstance]）。 */
    private var instanceRegistered = false
    private enum class BluetoothAction { GRANT_ONLY, CONNECT, PICK }
    private var connectAfterPermission = false
    private var connectIntentNonce: String? = null
    private var pickerAfterPermission = false
    private var awaitingBluetoothSettings = false
    // Registering a cold service callback can start discovery. Keep this read-only page passive.
    private var passiveBluetoothPage: String? = null
    private val connectIntentLedger by lazy {
        BluetoothConnectIntentLedger(getSharedPreferences(PREFS_NAME, MODE_PRIVATE))
    }
    private val connectionModel by lazy { ViewModelProvider(this)[ConnectionRecoveryModel::class.java] }
    private val connectionExecutor = Executors.newSingleThreadExecutor()
    private var pairedAirPodsView: PairedAirPodsView? = null
    @Volatile private var pairedLoadGeneration = 0
    private var pairedLoading = false
    private var pairedListError: String? = null
    private var pairedSnapshot: ControlUiSnapshot? = null
    private var peerAudioCard: PeerAudioCardView? = null
    private var peerReturnDispatching: PeerAudioPresentation.Target? = null
    private var automaticReturnView: AutomaticReturnView? = null
    private var notificationControlHint: NotificationControlHintView? = null

    private val connectionRecovery by lazy {
        ViewModelProvider(this)[ConnectionRecoveryModel::class.java].recovery
    }
    private var recoveryView: ConnectionRecoveryView? = null
    private var homeHeroStage: View? = null
    private var homeHeaderView: View? = null
    private var homeScrollContent: View? = null
    private var listeningModeHeader: View? = null
    private var listeningModeCard: View? = null
    private var volumeSectionHeader: View? = null
    private var volumeCard: View? = null
    private var standbyStartedAtMs: Long? = null
    private var autoConnectStandbyAttempted = false
    private var autoConnectStandbyPending = false
    private val standbyAutoConnectRunnable = Runnable {
        if (feedbackVisible && !isFinishing && !isDestroyed && !connectionRecovery.pending &&
            lastRecoveryState == ConnectionRecovery.State.STANDBY && !isOnboardingVisible()) {
            reconnect(null, autoStandby = true)
        }
    }
    private val standbyRevealRunnable = Runnable {
        if (!isFinishing && !isDestroyed) refreshHeader()
    }
    private var lastRecoveryState = ConnectionRecovery.State.HIDDEN
    private var permissionNeedsSettings = false
    private var onboardingView: OnboardingView? = null
    private var headGestureSettings: HeadGestureSettingsView? = null
    private var onboardingStep = OnboardingProgress.WELCOME
    private var onboardingAutomatic = false
    private var onboardingConnectionRequested = false
    private val setupHost by lazy { OnboardingFlowHost(this) }

    private lateinit var pageContainer: FrameLayout
    private lateinit var navTitle: TextView
    private lateinit var btnBack: View
    private lateinit var navAction: TextView
    private lateinit var navHairline: View
    private lateinit var navGlassBackdrop: NavBarGlassView
    private var navOverlayHeight = 0
    private val baseScrollTopPadding = java.util.WeakHashMap<View, Int>()

    private val pageStack = ArrayDeque<PageEntry>()
    private val sidebarPaths = linkedMapOf<String, List<PageEntry>>()
    private var sidebarSelection = PAGE_HOME
    private var navigating = false
    private var restoredRename: String? = null
    /** A known rename target survives recreation; a disconnect does not cancel offline saving. */
    private var renameTargetAddress: String? = null

    /** 当前真正"活着"的那一页视图（动画/手势期间容器里还会留着正在退场的旧页）。 */
    private var livePageView: View? = null

    // iOS 的左缘返回手势：拖到一半松手能弹回去，这是"像 iOS"最直接的体感
    private var edgeArmed = false
    private var edgeDragging = false
    private var edgeDownX = 0f
    private var edgeDownY = 0f
    private var edgeDownTime = 0L
    private var edgeCurrentView: View? = null
    private var edgeBelowView: View? = null
    private val edgeSampleX = FloatArray(6)
    private val edgeSampleT = LongArray(6)
    private var edgeSampleCount = 0
    private val touchSlop: Int by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private val edgeWidth: Float by lazy { resources.displayMetrics.density * EDGE_SWIPE_DP }
    private val pageDragElevation: Float by lazy { resources.displayMetrics.density * 8f }

    // 主页上的动态控件（切到别的页就置空，避免拿着已 detach 的视图写像素）
    private var rowName: IosRow? = null
    private var tvBatteryLeft: TextView? = null
    private var tvBatteryRight: TextView? = null
    private var tvBatteryCase: TextView? = null
    private var eqGraph: IosEqGraph? = null
    private var eqOptRecommended: IosOptionRow? = null
    private var eqOptCustom: IosOptionRow? = null
    private val eqPresentation = EqPresentation()
    private var renderedEq: EqUiSnapshot? = null
    private var renderedEqScope: me.hyperpods.bridge.backend.SharedEqSnapshot? = null
    private var rowHearingAid: IosRow? = null
    /** 主页「关于」段里的「版本」行：右侧显示固件版本（官方那行是可点的导航行）。 */
    private var rowVersion: IosRow? = null
    private var batteryLeft: IosBatteryView? = null
    private var batteryRight: IosBatteryView? = null
    private var batteryCase: IosBatteryView? = null
    private val appBatteryState = AppBatteryState()
    private var batteryRequestSession: Pair<Long, String>? = null
    private val chargingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!feedbackVisible || isFinishing || isDestroyed) return
            val message = intent ?: return
            val address = message.getStringExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS)
            if (!HpControlBus.isConnected || address.isNullOrEmpty() ||
                address != HpControlBus.sessionToken().second) return
            if (batteryRequestSession != HpControlBus.sessionToken()) return
            fun slot(level: String, charging: String) = AppBatterySnapshot.Slot(
                message.getIntExtra(level, -1), message.getBooleanExtra(charging, false))
            val report = AppBatterySnapshot(
                message.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SESSION, 0),
                message.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, 0),
                slot(AirPodsControlService.EXTRA_BATTERY_LEFT, AirPodsControlService.EXTRA_CHARGING_LEFT),
                slot(AirPodsControlService.EXTRA_BATTERY_RIGHT, AirPodsControlService.EXTRA_CHARGING_RIGHT),
                slot(AirPodsControlService.EXTRA_BATTERY_CASE, AirPodsControlService.EXTRA_CHARGING_CASE))
            // A quick same-device reconnect can outrun the queued connected=false callback.
            if (appBatteryState.hasNewPhysicalSession(report)) {
                HpControlBus.invalidateSession()
                ensureAppStateRequest(force = true)
                scheduleStateRefresh()
                return
            }
            if (appBatteryState.accept(message.getStringExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST), report)) {
                val strengthSession = message.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_SESSION, -1)
                if (strengthSession == report.sessionId) {
                    val value = message.getIntExtra(AirPodsControlService.EXTRA_STRENGTH_VALUE, -1)
                    HpControlBus.acceptAdaptiveStrengthReport(
                        me.hyperpods.bridge.protocol.AdaptiveStrengthReadback(
                            strengthSession,
                            message.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_SEQUENCE, 0),
                            message.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_OBSERVED_AT, 0),
                            // raw 与界面值同向（2026-10-15 修正，见 AdaptiveStrengthWriter）
                            if (value in 0..100) value else -1,
                            value))
                }
                scheduleStateRefresh()
            }
        }
    }

    /** Preview supplies the same state message without running the real service. */
    protected open fun requestAppState(requestId: String) {
        sendBroadcast(Intent(AirPodsControlService.ACTION_REQUEST_STATE).setPackage(packageName)
            .putExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST, requestId))
    }

    private fun ensureAppStateRequest(force: Boolean = false) {
        if (!feedbackVisible || isFinishing || isDestroyed) return
        if (!HpControlBus.isConnected) {
            batteryRequestSession = null
            appBatteryState.clear()
            return
        }
        val session = HpControlBus.sessionToken()
        if (force || batteryRequestSession != session) {
            batteryRequestSession = session
            val request = java.util.UUID.randomUUID().toString()
            appBatteryState.beginRequest(request)
            requestAppState(request)
        }
    }

    // 查找页：左右两个声道按钮（各自只在一侧发声）；盒寻物入口本期隐藏，底层仍保留（未删）。
    private var rowFindLeft: IosRow? = null
    private var rowFindRight: IosRow? = null
    private var rowFindCase: IosRow? = null
    /** 当前正在播放的声道（[FIND_CHANNEL_NONE] = 没在播）。AudioPlayer 是单例，同一时刻只会有一路。 */
    private var findPlayingChannel = FIND_CHANNEL_NONE
    /** Only this player session belongs to this Activity; another instance can replace it. */
    private var findPlaybackToken: Long? = null
    private var findPresentedPhase = FindToneSession.Phase.IDLE
    /** 本次播放**开始时的目标地址**：路由守护用它比对「当前会话还是不是这副耳机」。 */
    private var findPlayingAddress = ""
    private var findControlSessionId: Long? = null
    private var findAwaitingRoute = false
    private var findRouteLease: FindRouteHandle? = null
    private var findRouteAudioManager: android.media.AudioManager? = null
    private var findRouteDeviceCallback: android.media.AudioDeviceCallback? = null
    private var findRoutePollTask: Runnable? = null
    private var findRouteTimeoutTask: Runnable? = null
    private var bleObservation: me.hyperpods.bridge.protocol.AndroidBleObservation? = null
    private var bleObservationView: BleObservationView? = null
    private data class BatteryTarget(val address: String, val sessionId: Long)
    private var homeBatteryTarget: BatteryTarget? = null
    private val blePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        bleObservation?.recheckAccess()
        refresh()
        // Permission approval is not a new scan request; the refresh button remains explicit.
    }

    private fun observationTarget(): String? = connectionModel.requestAddress
        ?: HpControlBus.sessionToken().second.takeIf { it.isNotBlank() }
        ?: getSharedPreferences("hyperpods_session", MODE_PRIVATE).getString("device_mac", null)
    private var casePlaying = false
    /**
     * 播放代次：每次「开始 / 停止」都自增。30 秒自动停止的延迟回调认**生成时那一代** ——
     * 于是旧 timer 停不掉新起的播放，也不会把新播放的 UI 提前刷成停止。
     */
    private var findGeneration = 0
    /** 播放前的 App 风格确认卡（先取下耳机）；随生命周期收掉，避免窗口泄漏。 */
    private var confirmFindDialog: android.app.Dialog? = null
    /** 实验页小爱 Root 链路测试确认悬浮窗；随生命周期收掉，避免窗口泄漏。 */
    private var assistantRootTestDialog: android.app.Dialog? = null

    /**
     * 页内联单选：Apple 把「默认 / 较长 / 最长」这种三选项**直接排在一页里**（而不是进二级单选页），
     * 无障碍页有三组、音频与路径页有一组。行本身不读 XML 属性（[IosOptionRow] 没有 attrs），
     * 所以由这里一次性绑定（与均衡器页的 推荐/自定义 同一套做法）。
     */
    private class InlineChoice(val choiceId: String, val rows: List<IosOptionRow>)

    /** 每组的"因能力不支持而隐藏"只记一次日志（这类判断每次 refresh 都会跑）。 */
    private val inlineGateLogged = HashSet<String>()

    private val inlineChoices = ArrayList<InlineChoice>()

    // 重命名页
    private var renameInput: EditText? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val connectionTimeout = Runnable {
        connectionRecovery.expire(SystemClock.elapsedRealtime())
        if (!isFinishing && !isDestroyed) refresh()
    }

    private fun scheduleConnectionTimeout() {
        val now = SystemClock.elapsedRealtime()
        connectionRecovery.expire(now)
        uiHandler.removeCallbacks(connectionTimeout)
        if (!feedbackVisible) return
        connectionRecovery.remainingMs(now)?.let { remaining ->
            uiHandler.postDelayed(connectionTimeout, remaining)
        }
    }
    private var feedbackVisible = false
    // 一次状态变化会同时走 Binder 回调与 App 内广播；两者都在同一拍到达，合并成一次整页刷新。
    private var refreshScheduled = false
    private val stateRefresh = Runnable {
        refreshScheduled = false
        if (feedbackVisible && !isFinishing && !isDestroyed) {
            // The 60ms UI event can precede the 120ms cache expiry. Read the event's
            // current connection before fan-out, including on pages without IosRows.
            HpControlBus.invalidateConnectionRead()
            refresh()
        }
    }

    private fun scheduleStateRefresh() {
        if (!feedbackVisible || isFinishing || isDestroyed || refreshScheduled) return
        refreshScheduled = true
        uiHandler.postDelayed(stateRefresh, STATE_REFRESH_COALESCE_MS)
    }

    private var callback: IAirPodsCallback? = null

    private fun registerControlCallback(owner: IAirPodsControl) {
        val next = newControlCallback(owner)
        callback = next
        runCatching { owner.registerCallback(next) }
    }

    private fun unregisterControlCallback() {
        val previous = callback
        callback = null // Revoke queued callbacks before making a remote call.
        if (previous != null) runCatching { control?.unregisterCallback(previous) }
    }

    private fun newControlCallback(owner: IAirPodsControl) = object : IAirPodsCallback.Stub() {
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
            uiHandler.post {
                if (isDestroyed || !feedbackVisible || callback !== this || control !== owner) return@post
                if (HpControlBus.api === owner) {
                    if (!connected) HpControlBus.invalidateSession()
                }
                scheduleStateRefresh()
            }
        }

        override fun onLinkState(state: Int) {
            uiHandler.post {
                if (isDestroyed || !feedbackVisible || callback !== this || control !== owner) return@post
                // A callback is only a refresh hint; its target may have changed before it arrives.
                scheduleStateRefresh()
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (closeCompletedAutomaticOnboarding()) return@registerForActivityResult
        if (awaitingBluetoothSettings) return@registerForActivityResult
        if (!pickerAfterPermission && !connectAfterPermission) {
            if (isOnboardingVisible()) { setupHost.invalidate(); refresh() }
            return@registerForActivityResult
        }
        if (hasBluetoothPermissions()) {
            resumeBluetoothAction()
        } else {
            cancelBluetoothAction()
            Toast.makeText(this, R.string.toast_permission_denied, Toast.LENGTH_LONG).show()
            refresh()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> if (isOnboardingVisible()) setupHost.invalidate(); refresh() }

    private val pairedBluetoothSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // System Settings does not report pairing changes through its result code.
        // Read the actual list on return without selecting or connecting a device.
        if (pageStack.lastOrNull()?.key == PAGE_PAIRED_AIRPODS && hasBluetoothPermissions()) {
            pairedAirPodsView?.let(::loadPairedAirPods)
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!serviceBindingRegistered || isFinishing || isDestroyed) return
            unregisterControlCallback()
            control = IAirPodsControl.Stub.asInterface(service)
            if (control == null) {
                onNullBinding(name)
                return
            }
            serviceBound = true
            bindingDeadlineElapsedMs = null
            rebindAttempts = 0
            uiHandler.removeCallbacks(rebindRunnable)
            uiHandler.removeCallbacks(bindingTimeout)
            // A delayed binding still belongs to this Activity, but only a visible
            // owner may publish it to the shared UI bus. onStart attaches on return.
            if (feedbackVisible) HpControlBus.attach(control, live = true)
            control?.let(::registerControlCallback)
            dispatchConnectionRequest()
            ensureAppStateRequest(force = true)
            refresh()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (isFinishing || isDestroyed) return
            val previous = control
            unregisterControlCallback()
            control = null
            serviceBound = false
            if (HpControlBus.api === previous) HpControlBus.attach(null)
            refresh()
            // Android retains this registration for reconnection. The bounded retry below
            // explicitly unbinds it first; another bind on the same registration is not a retry.
            scheduleRebind()
        }

        /** 服务返回 null binder：绑定"成功"却拿不到接口，同样要重试一次。 */
        override fun onNullBinding(name: ComponentName?) {
            if (isFinishing || isDestroyed) return
            releaseControlBinding()
            refresh()
            scheduleRebind()
        }

        override fun onBindingDied(name: ComponentName?) {
            if (isFinishing || isDestroyed) return
            releaseControlBinding()
            refresh()
            scheduleRebind()
        }
    }

    private fun releaseControlBinding() {
        uiHandler.removeCallbacks(bindingTimeout)
        bindingDeadlineElapsedMs = null
        val previous = control
        unregisterControlCallback()
        control = null
        serviceBound = false
        if (serviceBindingRegistered) {
            serviceBindingRegistered = false
            runCatching { unbindService(conn) }
        }
        if (HpControlBus.api === previous) HpControlBus.attach(null)
    }

    /** 服务进程被杀后的自动重绑：最多两次、间隔递增，成功后计数归零。 */
    private var rebindAttempts = 0
    private var bindingDeadlineElapsedMs: Long? = null
    private val bindingTimeout = Runnable {
        if (serviceBindingRegistered && !serviceBound && !isFinishing && !isDestroyed) {
            releaseControlBinding()
            refresh()
            scheduleRebind()
        }
    }
    private val rebindRunnable = Runnable {
        if (feedbackVisible && !serviceBound && !isFinishing && !isDestroyed) {
            releaseControlBinding()
            startAndBind()
        }
    }

    private fun restorePendingBindingTimeout() {
        if (!serviceBindingRegistered || serviceBound) return
        uiHandler.removeCallbacks(bindingTimeout)
        val remaining = bindingDeadlineElapsedMs?.minus(SystemClock.elapsedRealtime()) ?: 0L
        if (remaining <= 0L) {
            // Handler time excludes sleep. Also retire a disconnected registration
            // whose foreground retry was cancelled while this page was hidden.
            uiHandler.removeCallbacks(rebindRunnable)
            releaseControlBinding()
        } else {
            uiHandler.postDelayed(bindingTimeout, remaining)
        }
    }

    private fun scheduleRebind() {
        if (!feedbackVisible || isFinishing || isDestroyed) return
        if (rebindAttempts >= MAX_REBINDS) {
            android.util.Log.w(
                "HyperPods/Main",
                "control service did not come back after $MAX_REBINDS rebinds"
            )
            return
        }
        rebindAttempts++
        uiHandler.removeCallbacks(rebindRunnable)
        uiHandler.postDelayed(rebindRunnable, REBIND_DELAY_MS * rebindAttempts)
    }

    private var launchOverlay: MiGoLaunchView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_HyperPodsBridge)
        super.onCreate(savedInstanceState)
        val animateLaunch = javaClass == MainActivity::class.java && savedInstanceState == null &&
            intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0 &&
            android.animation.ValueAnimator.areAnimatorsEnabled()
        if (animateLaunch && Build.VERSION.SDK_INT >= 31) {
            splashScreen.setOnExitAnimationListener { splash ->
                launchOverlay?.handoff(splash.iconView)
                splash.remove()
            }
        }
        // The old Activity removed its callbacks. Keep the request's original deadline.
        scheduleConnectionTimeout()
        diagnosticsModel.useNoticeLocales(resources.configuration.locales)
        diagnosticsModel.state.observe(this) { report ->
            diagnosticsView?.render(report)
            syncDiagnosticIssuesSheet(report)
        }
        pickerAfterPermission = savedInstanceState?.getBoolean("hp_picker_after_permission") ?: false
        connectAfterPermission = savedInstanceState?.getBoolean("hp_connect_after_permission") ?: false
        connectIntentNonce = savedInstanceState?.getString("hp_connect_intent_nonce")
        awaitingBluetoothSettings = savedInstanceState?.getBoolean("hp_bluetooth_settings") ?: false
        passiveBluetoothPage = savedInstanceState?.getString("hp_passive_bluetooth_page")
        setContentView(R.layout.activity_main)
        trackActivityInstance()
        ContextCompat.registerReceiver(this, chargingReceiver,
            IntentFilter(AirPodsControlService.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)

        pageContainer = findViewById(R.id.pageContainer)
        navTitle = findViewById(R.id.tvNavTitle)
        btnBack = findViewById(R.id.btnBack)
        navAction = findViewById(R.id.btnNavAction)
        navHairline = findViewById(R.id.navHairline)
        navGlassBackdrop = findViewById(R.id.navGlassBackdrop)
        navGlassBackdrop.sourceView = pageContainer
        val navBar = findViewById<View>(R.id.navBar)
        navLayoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            fitNavTitle()
            syncNavGlassGeometry(navBar)
        }.also {
            navBar.viewTreeObserver.addOnGlobalLayoutListener(it)
        }
        btnBack.setOnClickListener {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            goBack()
        }

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.appRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            navBar.setPadding(navBar.paddingLeft, bars.top, navBar.paddingRight, navBar.paddingBottom)
            navBar.post { syncNavGlassGeometry(navBar) }
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // A back arriving while the launch emblem still covers the page must not pop the
                // first-run guide underneath it (seen on HyperOS: the launcher/tap delivers one
                // ~0.2s after start, before the window even has focus). Consume it once.
                launchOverlay?.let {
                    recordOnboardingBackDuringLaunch()
                    it.finishLaunch()
                    return
                }
                if (pageStack.size > 1) {
                    goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        pageStack.addLast(
            PageEntry(title = deviceDisplayName(), key = PAGE_HOME, layoutRes = PAGES.getValue(PAGE_HOME))
        )
        savedInstanceState?.getParcelableArrayList<Bundle>("hp_navigation")?.let { saved ->
            val restored = saved.mapNotNull { restoreEntry(it) }
            if (restored.firstOrNull()?.key == PAGE_HOME) {
                pageStack.clear()
                pageStack.addAll(restored)
            }
        }
        restoredRename = savedInstanceState?.getString("hp_rename")
        renameTargetAddress = savedInstanceState?.getString("hp_rename_target")
        sidebarSelection = savedInstanceState?.getString("hp_category") ?: PAGE_HOME
        savedInstanceState?.getBundle("hp_categories")?.let { categories ->
            categories.keySet().forEach { key ->
                categories.getParcelableArrayList<Bundle>(key)?.mapNotNull { restoreEntry(it) }?.let {
                    sidebarPaths[key] = it
                }
            }
        }
        val preview = previewControl()
        prepareOnboarding(savedInstanceState, preview != null)
        setupSidebar()
        renderPage(forward = true, animate = false)
        if (animateLaunch && preview == null) {
            val currentKey = pageStack.last().key
            val home = livePageView.takeIf { currentKey == PAGE_HOME }
            val heroTarget = if (currentKey == PAGE_ONBOARDING) onboardingView?.launchHeroTarget() else null
            launchOverlay = MiGoLaunchView(this, home, heroTarget) { launchOverlay = null }
            (window.decorView as ViewGroup).addView(launchOverlay,
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        savedInstanceState?.getBundle("hp_enhancements")?.let { editorState ->
            livePageView?.findViewById<SystemEnhancementsView>(R.id.systemEnhancementsView)
                ?.restoreEditorState(editorState)
        }
        if (preview != null) {
            control = preview
            HpControlBus.attach(preview)
            registerControlCallback(preview)
            refresh()
        } else if (!pickerAfterPermission && !connectAfterPermission &&
            !onboardingBlocksStartup() && hasBluetoothPermissions()) {
            // Only ordinary startup runs here. Explicit actions wait for a result or the first resume.
            startAndBind()
        }
        connectionModel.dispatchResult.observe(this) { outcome ->
            if (outcome.generation != connectionModel.requestGeneration ||
                outcome.generation == connectionModel.handledDispatchGeneration) return@observe
            connectionModel.handledDispatchGeneration = outcome.generation
            completeConnectionDispatch(outcome.result)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        savePagePosition()
        outState.putBoolean("hp_connect_after_permission", connectAfterPermission)
        outState.putString("hp_connect_intent_nonce", connectIntentNonce)
        outState.putBoolean("hp_picker_after_permission", pickerAfterPermission)
        outState.putBoolean("hp_bluetooth_settings", awaitingBluetoothSettings)
        outState.putString("hp_passive_bluetooth_page", passiveBluetoothPage)
        outState.putParcelableArrayList("hp_navigation", serializePath(pageStack.toList()))
        sidebarPaths[sidebarSelection] = pageStack.toList()
        outState.putString("hp_category", sidebarSelection)
        outState.putBundle("hp_categories", Bundle().apply {
            sidebarPaths.forEach { (key, path) -> putParcelableArrayList(key, serializePath(path)) }
        })
        renameInput?.let { outState.putString("hp_rename", it.text.toString()) }
        renameTargetAddress?.let { outState.putString("hp_rename_target", it) }
        livePageView?.findViewById<SystemEnhancementsView>(R.id.systemEnhancementsView)?.let {
            outState.putBundle("hp_enhancements", it.saveEditorState())
        }
        if (pageStack.any { it.key == PAGE_ONBOARDING }) outState.putBundle("hp_onboarding", Bundle().apply {
            putStringArrayList("decisions", ArrayList(setupHost.flow.tokens()))
            putInt("step", onboardingStep)
            putBoolean("automatic", onboardingAutomatic)
            putBoolean("connection_requested", onboardingConnectionRequested)
        })
        super.onSaveInstanceState(outState)
    }

    private fun isOnboardingVisible(): Boolean = pageStack.lastOrNull()?.key == PAGE_ONBOARDING

    private fun onboardingBlocksStartup(): Boolean =
        pageStack.any { it.key == PAGE_ONBOARDING } && !onboardingConnectionRequested

    /** Initialize once, before any new permission request can be mistaken for legacy use. */
    private fun prepareOnboarding(savedInstanceState: Bundle?, preview: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        savedInstanceState?.getBundle("hp_onboarding")?.let { saved ->
            if (pageStack.any { it.key == PAGE_ONBOARDING }) {
                setupHost.reset(saved.getStringArrayList("decisions")?.toSet().orEmpty())
                onboardingStep = OnboardingProgress.initial(saved.getInt("step", OnboardingProgress.WELCOME), false)
                onboardingAutomatic = saved.getBoolean("automatic")
                onboardingConnectionRequested = saved.getBoolean("connection_requested")
                // Another live Activity may have already completed this automatic guide.
                if (onboardingAutomatic && prefs.getInt(OnboardingProgress.KEY, -1) == OnboardingProgress.COMPLETE) {
                    cancelBluetoothAction()
                    while (pageStack.lastOrNull()?.key != PAGE_ONBOARDING && pageStack.size > 1) pageStack.removeLast()
                    pageStack.removeLast()
                    onboardingAutomatic = false
                }
                return
            }
        }
        // Existing render/preview callers keep their original route and never write first-run state.
        if (preview) return
        val stored = if (prefs.contains(OnboardingProgress.KEY)) prefs.getInt(OnboardingProgress.KEY, 0) else null
        // Install/update timestamps are not reliable across installers, and some HyperOS
        // clear/install paths leave a bare COMPLETE value behind. Require an explicit completion
        // marker, or legacy prior-use evidence, before treating an installation as already set up.
        val confirmedComplete = prefs.getBoolean(OnboardingProgress.KEY_COMPLETED, false)
        val legacyUsed = prefs.contains(KEY_BLUETOOTH_PERMISSION_ASKED) ||
            prefs.contains(KEY_NOTIFICATION_ASKED) ||
            prefs.contains("onboarding_user_has_root") ||
            prefs.contains("onboarding_want_xiaomi_enhancements") ||
            prefs.contains("notification_controls_hint_dismissed") ||
            prefs.contains("explicit_root_granted")
        val progress = OnboardingProgress.effective(stored, confirmedComplete, legacyUsed)
        recordOnboardingDecision(prefs, stored, confirmedComplete, legacyUsed, progress)
        if (stored != progress) prefs.edit().putInt(OnboardingProgress.KEY, progress).apply()
        if (OnboardingProgress.needsGuide(progress)) {
            setupHost.reset(prefs.getStringSet(OnboardingSetupFlow.KEY, emptySet()).orEmpty())
            onboardingStep = progress
            onboardingAutomatic = true
            pageStack.addLast(PageEntry(getString(R.string.onboarding_title), PAGE_ONBOARDING,
                PAGES.getValue(PAGE_ONBOARDING)))
        }
    }

    private fun moveOnboarding(step: Int) {
        if (!isOnboardingVisible()) return
        // A second task can complete this shared first-run decision while this one remains alive.
        if (closeCompletedAutomaticOnboarding()) return
        if (step !in OnboardingProgress.pages) return
        onboardingStep = step
        setupHost.invalidate()
        persistSetupPosition()
        pageStack.last().position.capture(0)
        onboardingView?.let(::renderOnboardingStep)
        updateNavBar(pageStack.last(), animate = false)
        refresh()
    }

    private fun renderOnboardingStep(view: OnboardingView) = view.showStep(
        onboardingStep,
        reviewing = !onboardingAutomatic,
        returnsToHelp = pageStack.elementAtOrNull(pageStack.size - 2)?.key == "more"
    )

    private fun persistSetupPosition() {
        if (!onboardingAutomatic) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedStep = prefs.getInt(OnboardingProgress.KEY, -1)
        if (savedStep == OnboardingProgress.COMPLETE) return
        val decisions = setupHost.flow.tokens()
        if (savedStep != onboardingStep || prefs.getStringSet(OnboardingSetupFlow.KEY, emptySet()) != decisions)
            prefs.edit().putInt(OnboardingProgress.KEY, onboardingStep)
                .putStringSet(OnboardingSetupFlow.KEY, decisions).apply()
    }

    private fun finishOnboarding() {
        // The launch emblem covers the page; an accessibility auto-click ("skip") can arrive
        // before the window even has focus. Ignore guide actions while that overlay is up.
        if (launchOverlay != null) {
            recordOnboardingSkipDuringLaunch()
            return
        }
        if (!isOnboardingVisible()) return
        if (onboardingAutomatic) {
            recordOnboardingFinish()
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE)
                .putBoolean(OnboardingProgress.KEY_COMPLETED, true)
                .remove(OnboardingSetupFlow.KEY).apply()
        }
        leaveOnboarding()
        if (hasBluetoothPermissions() && control == null && !serviceBindingRegistered) startAndBind()
    }

    /** Debug-only breadcrumbs; the debug package is what ships as the preview build. */
    private fun recordOnboardingDecision(
        prefs: android.content.SharedPreferences, stored: Int?, confirmed: Boolean,
        legacy: Boolean, progress: Int,
    ) {
        if (!me.hyperpods.bridge.BuildConfig.DEBUG) return
        val line = "decision t=${System.currentTimeMillis()} stored=$stored confirmed=$confirmed " +
            "legacy=$legacy keys=${prefs.all.keys} progress=$progress"
        android.util.Log.i("HyperPods/Main", line)
        runCatching { java.io.File(filesDir, "onboarding_diag.txt").appendText(line + "\n") }
    }

    private fun recordOnboardingFinish() {
        if (!me.hyperpods.bridge.BuildConfig.DEBUG) return
        val caller = Throwable().stackTrace.drop(1).take(10)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        val line = "finish t=${System.currentTimeMillis()} automatic=$onboardingAutomatic step=$onboardingStep caller=$caller"
        android.util.Log.i("HyperPods/Main", line)
        runCatching { java.io.File(filesDir, "onboarding_diag.txt").appendText(line + "\n") }
    }

    private fun recordOnboardingBackDuringLaunch() {
        if (!me.hyperpods.bridge.BuildConfig.DEBUG) return
        val line = "backDuringLaunch t=${System.currentTimeMillis()} onboarding=${isOnboardingVisible()} step=$onboardingStep"
        android.util.Log.i("HyperPods/Main", line)
        runCatching { java.io.File(filesDir, "onboarding_diag.txt").appendText(line + "\n") }
    }

    private fun recordOnboardingSkipDuringLaunch() {
        if (!me.hyperpods.bridge.BuildConfig.DEBUG) return
        val caller = Throwable().stackTrace.drop(1).take(8)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        val line = "skipDuringLaunch t=${System.currentTimeMillis()} caller=$caller"
        android.util.Log.i("HyperPods/Main", line)
        runCatching { java.io.File(filesDir, "onboarding_diag.txt").appendText(line + "\n") }
    }

    private fun guideActionAllowed() =
        isOnboardingVisible() && launchOverlay == null && !closeCompletedAutomaticOnboarding()

    private fun freshSetupReport(): OnboardingSetupChecks.Report {
        setupHost.invalidate()
        val shared = readConnectionSnapshot(control)
        return showSetupChecks(onboardingView, shared, hasBluetoothPermissions(),
            shared == null && connectionModel.requestAddress == null && HpControlBus.isConnected)
    }

    private var rootProbeInFlight = false

    private fun probeRootAndRefresh() {
        if (rootProbeInFlight) return
        rootProbeInFlight = true
        onboardingView?.renderTierCard(probing = true)
        Thread({
            val granted = runCatching { DeviceCapabilityDetector.probeRootExplicit(this@MainActivity) }.getOrDefault(false)
            runOnUiThread {
                rootProbeInFlight = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                onboardingView?.renderTierCard(probing = false)
                diagnosticsView?.refreshCapabilityRows()
                toast(getString(if (granted) R.string.tier_probe_root_found else R.string.tier_probe_root_missing))
                refresh()
            }
        }, "HyperPods-root-probe").start()
    }

    private fun advanceSetup(later: Boolean) {
        if (!guideActionAllowed()) return
        val flow = setupHost.flow
        when (onboardingStep) {
            OnboardingProgress.WELCOME -> flow.beginChecks()
            OnboardingProgress.CONNECT -> {
                val report = freshSetupReport()
                val permissionVerified = report.rows.any {
                    it.item == OnboardingSetupChecks.Item.BLUETOOTH_PERMISSION &&
                        it.status == OnboardingSetupChecks.Status.VERIFIED
                }
                if (later) flow.skipOpen(report)
                else if (!report.canContinue && !permissionVerified) {
                    resolveSetupCheck(OnboardingSetupChecks.Item.BLUETOOTH_PERMISSION)
                    return
                }
            }
            OnboardingProgress.SUMMARY -> { finishOnboarding(); return }
            else -> {
                val feature = OnboardingProgress.feature(onboardingStep) ?: return
                if (later) flow.outcomes[feature] = OnboardingSetupFlow.Outcome.SKIPPED
                else if (!setupHost.keep(feature)) {
                    refresh()
                    return
                }
            }
        }
        moveOnboarding(OnboardingProgress.next(onboardingStep))
    }

    private fun resolveSetupCheck(item: OnboardingSetupChecks.Item) {
        if (!guideActionAllowed() || onboardingStep != OnboardingProgress.CONNECT) return
        setupHost.flow.checked.add(item); setupHost.flow.skipped.remove(item); persistSetupPosition(); setupHost.invalidate()
        when (item) {
            OnboardingSetupChecks.Item.BLUETOOTH_PERMISSION ->
                requestBluetoothPermissionOrOpenSettings(BluetoothAction.GRANT_ONLY)
            OnboardingSetupChecks.Item.BLUETOOTH_POWER -> openSystemBluetoothSettings()
            OnboardingSetupChecks.Item.PAIRED_TARGET -> if (hasBluetoothPermissions()) openPairedAirPods() else openSystemBluetoothSettings()
            OnboardingSetupChecks.Item.CONTROL_CONNECTION -> {
                onboardingConnectionRequested = true
                requestBluetoothPermissionOrOpenSettings()
                refresh()
            }
            OnboardingSetupChecks.Item.PHONE_MODEL, OnboardingSetupChecks.Item.SYSTEM_VERSION ->
                runCatching { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
                    .onFailure { toast(getString(R.string.setup_hint_settings)) }
            OnboardingSetupChecks.Item.HEADPHONE_MODEL -> DiagnosticSupportActivity.open(this)
            OnboardingSetupChecks.Item.NOTIFICATIONS -> requestOnboardingNotifications()
            OnboardingSetupChecks.Item.BLE_LOCATION -> requestOnboardingBleLocation()
        }
    }

    /** Dismiss only the local route; never rewrite the shared completion decision. */
    private fun leaveOnboarding() {
        cancelBluetoothAction()
        onboardingAutomatic = false
        finishPageTransition()
        pageStack.removeLast()
        renderPage(forward = false, animate = false)
    }

    /** Rejection or leaving the guide also closes its explicit service-start gate. */
    private fun cancelBluetoothAction() {
        connectIntentNonce?.let { nonce ->
            if (!connectIntentLedger.retire(nonce)) {
                android.util.Log.w("HyperPods/Main", "could not persist cancellation of Bluetooth intent")
            }
        }
        clearBluetoothAction()
        if (!onboardingConnectionRequested) return
        onboardingConnectionRequested = false
        connectionModel.cancel()
        uiHandler.removeCallbacks(connectionTimeout)
    }

    private fun closeCompletedAutomaticOnboarding(): Boolean {
        if (!onboardingAutomatic || !isOnboardingVisible() ||
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getInt(OnboardingProgress.KEY, -1) != OnboardingProgress.COMPLETE) return false
        // A late Binder can arrive while hidden. Cancel its obsolete request now;
        // onResume dismisses the route without repairing invisible views.
        if (feedbackVisible) leaveOnboarding() else cancelBluetoothAction()
        return true
    }

    private fun requestOnboardingNotifications() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)) {
            maybeRequestNotificationPermission()
        } else openNotificationSettings()
    }

    private fun requestOnboardingBleLocation() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val missing = me.hyperpods.bridge.protocol.AndroidBleObservation.requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            bleObservation?.recheckAccess()
            refresh()
            return
        }
        val askedBefore = prefs.getBoolean(KEY_BLE_LOCATION_ASKED, false)
        val canPrompt = !askedBefore || missing.any {
            ActivityCompat.shouldShowRequestPermissionRationale(this, it)
        }
        if (canPrompt) {
            prefs.edit().putBoolean(KEY_BLE_LOCATION_ASKED, true).apply()
            blePermissions.launch(missing.toTypedArray())
        } else {
            openApplicationSettings()
        }
    }

    private fun serializePath(path: List<PageEntry>) = ArrayList(path.map { entry ->
        Bundle().apply {
            putString("key", entry.key)
            putString("title", entry.title.toString())
            putInt("scroll", entry.position.y)
            putBundle("view_state", entry.viewState)
        }
    })

    private fun restoreEntry(saved: Bundle): PageEntry? {
        val key = saved.getString("key") ?: return null
        // Route labels belong to the current configuration; only user/device text is restored.
        val title = PAGE_TITLES[key]?.let(::getString) ?: saved.getString("title").orEmpty()
        val entry = when {
            key in PAGES -> PageEntry(title, key, PAGES.getValue(key))
            key == PAGE_PAIRED_AIRPODS -> PageEntry(title, key, builder = { buildPairedAirPodsPage(it) })
            key == PAGE_RENAME -> PageEntry(title, key, builder = { buildRenamePage(it) },
                actionLabelRes = R.string.btn_done, onAction = { commitRename() })
            key.startsWith("choice:") || key.startsWith("press_hold:") -> {
                val row = findChoiceSource(key.substringAfter(':')) ?: return null
                PageEntry(row.titleText(), key, builder = {
                    if (key.startsWith("press_hold:")) buildPressHoldPage(it, row)
                    else buildChoicePage(it, row, key, row.choiceLabels(), row.choiceIndex())
                })
            }
            else -> return null
        }
        entry.position.capture(saved.getInt("scroll"))
        entry.viewState = saved.getBundle("view_state")
        return entry
    }

    private fun findChoiceSource(key: String): IosRow? {
        fun search(view: View): IosRow? {
            if (view is IosRow && view.choiceKey() == key) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) {
                search(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        for (layout in PAGES.values) {
            search(layoutInflater.inflate(layout, pageContainer, false))?.let { return it }
        }
        return null
    }

    private fun savePagePosition() {
        val scroll = livePageView?.findViewById<NestedScrollView>(R.id.pageScroll) ?: return
        val entry = pageStack.lastOrNull() ?: return
        entry.position.capture(scroll.scrollY)
        entry.viewState = when (entry.key) {
            "system_enhancements" -> livePageView?.findViewById<SystemEnhancementsView>(R.id.systemEnhancementsView)?.saveEditorState()
            else -> entry.viewState
        }
    }

    private fun setupSidebar() {
        val sidebar = findViewById<LinearLayout>(R.id.categorySidebar) ?: return
        listOf(PAGE_HOME, "sounds", "gestures", "a11y", "battery", PAGE_FIND, "connect", "calls", "presentation", "more").forEach { key ->
            sidebar.addView(TextView(this, null, 0, R.style.HpText_Body).apply {
                text = if (key == PAGE_HOME) getString(R.string.app_device_fallback) else getString(PAGE_TITLES.getValue(key))
                val pad = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
                setPadding(pad, pad, pad, pad)
                minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
                setBackgroundResource(R.drawable.hp_ios_sidebar_item)
                val icon = when (key) {
                    "sounds" -> R.drawable.hp_ios_ic_audio_routing
                    "gestures" -> R.drawable.hp_ios_ic_controls
                    "a11y" -> R.drawable.hp_ios_ic_a11y
                    "battery" -> R.drawable.hp_ios_ic_battery
                    PAGE_FIND -> R.drawable.hp_ios_ic_find
                    else -> 0
                }
                if (icon != 0) {
                    val drawable = ContextCompat.getDrawable(this@MainActivity, icon)
                    val size = resources.getDimensionPixelSize(R.dimen.hp_nav_icon_size)
                    drawable?.setBounds(0, 0, size, size)
                    setCompoundDrawablesRelative(drawable, null, null, null)
                    compoundDrawablePadding = pad
                }
                isFocusable = true
                isSelected = sidebarSelection == key
                tag = key
                setOnClickListener {
                    if (navigating || edgeDragging || sidebarSelection == key) return@setOnClickListener
                    savePagePosition()
                    stopFindPlayback(showFinishedToast = false)
                    sidebarPaths[sidebarSelection] = pageStack.toList()
                    val home = pageStack.first()
                    pageStack.clear()
                    val stored = sidebarPaths[key]
                    if (stored != null) pageStack.addAll(stored) else {
                        pageStack.addLast(home)
                        if (key != PAGE_HOME) pageStack.addLast(
                            PageEntry(getString(PAGE_TITLES.getValue(key)), key, PAGES.getValue(key))
                        )
                    }
                    sidebarSelection = key
                    for (i in 0 until sidebar.childCount) {
                        sidebar.getChildAt(i).isSelected = sidebar.getChildAt(i).tag == key
                    }
                    renderPage(forward = true, animate = false)
                }
            })
        }
    }

    // Keep Bluetooth's privileged external sender separate from the private battery receiver.
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED ||
                !feedbackVisible || isFinishing || isDestroyed) return
            val access = DiagnosticReader.bluetooth(this@MainActivity)
            HpControlBus.invalidateConnectionRead()
            DailyReadiness.invalidate()
            diagnosticsModel.adapterChanged(access)
            if (!isOnboardingVisible()) return
            setupHost.invalidate()
            if (onboardingStep != OnboardingProgress.CONNECT) return
            val guide = onboardingView ?: return
            // getUiSnapshot can initialize the backend. Do not call refresh(), which also
            // handles recovery, connection timeouts and already confirmed operations.
            val owner = control
            val running = access.on && runCatching { owner?.isBridgeStarted }.getOrNull() == true
            val shared = if (running) readConnectionSnapshot(owner) else null
            val legacy = running && shared == null && connectionModel.requestAddress == null &&
                runCatching { owner?.isConnected }.getOrNull() == true
            showSetupChecks(guide, shared, access.granted == true, legacy)
        }
    }

    private fun setupSnapshot(shared: ControlUiSnapshot?): ControlUiSnapshot? {
        val current = shared?.takeIf { DiagnosticSupportReader.isFresh(it, SystemClock.elapsedRealtime()) }
        if (connectionModel.requestAddress == null) return current
        val selected = connectionModel.currentSelectionSnapshot(current) ?: return null
        return selected.takeIf { !it.connected || connectionModel.selectionReady(it) }
    }

    // Use the same power and permission evidence for the rows and the compatibility card.
    // This path never observes/consumes the request and does not reconcile feature writes.
    private fun showSetupChecks(guide: OnboardingView?, shared: ControlUiSnapshot?, granted: Boolean,
        legacyConnected: Boolean): OnboardingSetupChecks.Report {
        val selected = connectionModel.requestAddress
        val scoped = setupSnapshot(shared)
        val checks = setupHost.checks(scoped, selected, granted)
        if (guide == null) return checks
        val legacy = selected == null && shared == null && legacyConnected
        val powered = checks[OnboardingSetupChecks.Item.BLUETOOTH_POWER].status == OnboardingSetupChecks.Status.VERIFIED
        val state = when {
            !granted -> ConnectionRecovery.State.PERMISSION
            !powered -> ConnectionRecovery.State.DISCONNECTED
            scoped?.intValues?.get("identity_result") == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED ->
                ConnectionRecovery.State.UNSUPPORTED
            scoped?.connected == true || legacy -> ConnectionRecovery.State.HIDDEN
            connectionRecovery.pending -> ConnectionRecovery.State.CONNECTING
            else -> ConnectionRecovery.State.DISCONNECTED
        }
        val fallback = if (legacy && state == ConnectionRecovery.State.HIDDEN)
            runCatching { control?.modelNumber.orEmpty() }.getOrDefault("") else ""
        guide.showCheckFrame(checks, state, scoped.takeIf { granted && powered }, fallback,
            !granted && bluetoothPermissionDestination() == BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS)
        return checks
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, bluetoothReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        // 界面在前台 = 用户现在就想看结果，控制通道应该立刻拉回来（见 UiSessionRegistry）。
        // 必须与 onStop 配对：onResume/onPause 在弹权限框等瞬态场景下会多记一次。
        UiSessionRegistry.onSurfaceVisible()
        // 另一个实例退出时可能已经把总线摘掉（multi-instance），这里按自己的 control 补挂。
        if (!HpControlBus.isBound) control?.let { HpControlBus.attach(it, live = previewControl() == null) }
        if (previewControl() == null && bleObservation == null) bleObservation = me.hyperpods.bridge.protocol.AndroidBleObservation(this) {
            me.hyperpods.bridge.protocol.AppBleBatteryStore.update(it)
            // recheckAccess(), setForeground(false) and close() can synchronously notify us.
            if (feedbackVisible && !isFinishing && !isDestroyed) {
                if (batteryLeft != null) {
                    // A scan callback may cross an external device switch. Refresh name and levels together.
                    if (runCatching { control?.isBridgeStarted }.getOrNull() == true) refresh()
                } else bleObservationView?.showState(it)
            }
        }
        bleObservation?.setTarget(observationTarget())
        bleObservation?.setForeground(true)
    }

    override fun onResume() {
        super.onResume()
        bleObservation?.recheckAccess()
        feedbackVisible = true
        bleObservation?.snapshot()?.let { bleObservationView?.showState(it) }
        // Binding can complete after onStart but before the first onResume.
        if (!HpControlBus.isBound) control?.let { HpControlBus.attach(it, live = previewControl() == null) }
        HpControlBus.invalidateConnectionRead()
        closeCompletedAutomaticOnboarding()
        if (isOnboardingVisible()) setupHost.invalidate()
        // Details have no permission callback. A partial or empty return ends this click.
        // A runtime prompt can still be waiting for its result across a resume or recreation.
        if (awaitingBluetoothSettings && !hasBluetoothPermissions()) cancelBluetoothAction()
        scheduleConnectionTimeout()
        restorePendingBindingTimeout()
        // 用户可能刚从系统设置页回来（电池优化 / 通知）：自检卡不能拿旧缓存充数。
        DailyReadiness.invalidate()
        if (!isFinishing && !isDestroyed) diagnosticsModel.resumeRefresh()
        // 从应用详情页授予蓝牙权限后，保留本次连接意图，并在返回当前 Activity 时续上。
        if (pickerAfterPermission && hasBluetoothPermissions()) {
            // Reloading a chooser above the guide requires no control service.
            resumeBluetoothAction()
        } else if (!onboardingBlocksStartup()) {
            if (connectAfterPermission && hasBluetoothPermissions()) {
                resumeBluetoothAction()
            } else if (control == null && !serviceBound && hasBluetoothPermissions() && !serviceBindingRegistered) {
                startAndBind()
            }
        }
        ensureAppStateRequest(force = true)
        refresh()
    }

    override fun onStop() {
        feedbackVisible = false
        unregisterReceiver(bluetoothReceiver)
        diagnosticsModel.stopRefresh()
        launchOverlay?.finishLaunch()
        bleObservation?.setForeground(false)
        headGestureSettings?.stopTrial()
        uiHandler.removeCallbacks(rebindRunnable)
        uiHandler.removeCallbacks(stateRefresh)
        refreshScheduled = false
        // The retained request keeps its original deadline; onResume observes expiry.
        uiHandler.removeCallbacks(connectionTimeout)
        uiHandler.removeCallbacks(standbyRevealRunnable)
        uiHandler.removeCallbacks(standbyAutoConnectRunnable)
        UiSessionRegistry.onSurfaceHidden()
        HpControlBus.clearModeFeedback()
        finishPageTransition()
        super.onStop()
        // 后台：立刻停止提示音并把行刷成停止态；确认卡一并收掉，避免窗口泄漏。
        stopFindPlayback(showFinishedToast = false)
        confirmFindDialog?.dismiss()
        confirmFindDialog = null
        assistantRootTestDialog?.dismiss()
        assistantRootTestDialog = null
    }

    private var navLayoutListener: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null
    private var lastNavFitKey = 0L

    override fun onDestroy() {
        navLayoutListener?.let { listener ->
            runCatching {
                val bar = findViewById<View>(R.id.navBar)
                if (bar?.viewTreeObserver?.isAlive == true) {
                    bar.viewTreeObserver.removeOnGlobalLayoutListener(listener)
                }
            }
            navLayoutListener = null
        }
        feedbackVisible = false
        diagnosticConsent?.dismiss()
        assistantRootTestDialog?.dismiss()
        assistantRootTestDialog = null
        bleObservation?.close()
        bleObservation = null
        pairedLoadGeneration++
        connectionExecutor.shutdown()
        uiHandler.removeCallbacks(standbyRevealRunnable)
        uiHandler.removeCallbacks(standbyAutoConnectRunnable)
        pairedAirPodsView = null
        unregisterReceiver(chargingReceiver)
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        stopFindPlayback(showFinishedToast = false)
        unregisterControlCallback()
        control = null
        serviceBound = false
        if (serviceBindingRegistered) {
            serviceBindingRegistered = false
            runCatching { unbindService(conn) }
        }
        // 同时存在两个 MainActivity 时（小部件/通知/半屏面板都能起一个），先退出的那个
        // 不能把进程内单例总线清空 —— 存活实例会立刻变成「未连接」、40+ 行全灰，
        // 而它自己的 control 还好好的。只有最后一个实例退出才 detach。
        untrackActivityInstance()
    }

    /** 登记/注销本实例；最后一个退出时才把总线摘掉（见 [untrackActivityInstance]）。 */
    private fun trackActivityInstance() {
        if (instanceRegistered) return
        instanceRegistered = true
        liveInstances++
    }

    private fun untrackActivityInstance() {
        if (instanceRegistered) {
            instanceRegistered = false
            liveInstances--
        }
        if (liveInstances <= 0) HpControlBus.attach(null)
    }

    // ── 页面栈（Apple 的推入 / 推出）──────────────────────────────────────────

    override fun openPage(pageId: String) {
        if (!isPageSupported(pageId)) return
        val layoutRes = PAGES[pageId] ?: return
        val titleRes = PAGE_TITLES[pageId] ?: return
        if (pageId == PAGE_ONBOARDING) {
            if (navigating || edgeDragging || isOnboardingVisible()) return
            setupHost.reset(emptySet())
            onboardingStep = OnboardingProgress.WELCOME
            onboardingAutomatic = false
            onboardingConnectionRequested = false
        }
        push(PageEntry(title = getString(titleRes), key = pageId, layoutRes = layoutRes))
    }

    private fun isPageSupported(pageId: String): Boolean = when (pageId) {
        "battery" -> AppFeatureTable.batteryPageSupported(HpControlBus.isModelKnown(),
            HpControlBus.readForDisplay("", { it.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty() }) {
                it.modelNumber.orEmpty()
            }, HpControlBus::supportsCapability)
        else -> AppFeatureTable.pageCapabilityOf(pageId)?.let { HpControlBus.supportsCapability(it) } ?: true
    }

    override fun openChoicePage(row: IosRow) {
        val labels = row.choiceLabels()
        if (labels.isEmpty()) return
        val current = row.choiceIndex()
        val key = "choice:" + row.choiceKey()
        // 已经在这一页上就别再叠一层（用户连点两下会叠出一串返回）
        if (pageStack.last().key == key) return
        push(
            PageEntry(
                title = row.titleText(),
                key = key,
                builder = { ctx -> buildChoicePage(ctx, row, key, labels, current) }
            )
        )
    }

    override fun openPressHoldPage(row: IosRow) {
        val key = "press_hold:" + row.choiceKey()
        if (pageStack.last().key == key) return
        push(
            PageEntry(
                title = row.titleText(),
                key = key,
                builder = { ctx -> buildPressHoldPage(ctx, row) }
            )
        )
    }

    /**
     * Apple 的「左 / 右」页，逐块对着官方截图与文档做：
     *   ① 卡片：聆听模式 / Siri（单选，选中项右侧蓝勾）
     *   ② 小节标题「聆听模式」
     *   ③ 卡片：通透模式 / 自适应 / 降噪（**多选**，带图标与副标题；至少留两个）
     *   ④ 脚注：「按住耳机柄可在所选的聆听模式之间切换。」
     */
    private fun buildPressHoldPage(context: Context, row: IosRow): View {
        val labels = row.choiceLabels()
        var actionIndex = row.choiceIndex()
        var refreshAction: () -> Unit = {}
        val actionRows = ArrayList<IosOptionRow>(labels.size)
        val actionCard = IosCard(context)
        labels.forEachIndexed { index, label ->
            val option = IosOptionRow(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                bind(label, index == actionIndex, row.sharedValueStatus().takeIf { index == actionIndex })
                onSelected = {
                    val accepted = row.applyChoice(index) { refreshAction() }
                    if (accepted) {
                        refreshAction()
                    }
                    accepted
                }
            }
            actionRows.add(option)
            actionCard.addView(option)
        }

        // 三格(通透 / 自适应 / 降噪)都建出来,具体显示哪几格由 live 能力快照决定 —— **不在建页时过滤**,
        // 否则耳机从「未知」换成支持自适应的型号后,那一格再也回不来。
        val modeCard = IosCard(context)
        val modeHeader = sectionHeader(context, R.string.sec_listening_modes)
        val modeFooter = footer(context, R.string.footer_controls_gestures)
        val modeRows = ArrayList<IosOptionRow>(PRESS_HOLD_MODES.size)

        /**
         * live 快照:allow_off + **型号对所有聆听模式位的支持** —— 与 protocol 侧
         * `LongPressMaskPolicy.gate` 同一口径,**每次调用都重读**,不在建页时捕获:
         *   · 耳机没连 / 型号未知(不支持 LISTENING_MODE)→ 支持的位是 **0**(没有任何可点的模式);
         *   · 支持 LISTENING_MODE 才有 通透 / 降噪;支持 ADAPTIVE_AUDIO 才多一位自适应;
         *   · allow_off=false(界面「禁用关闭聆听模式」打开)时「关闭」位不计入。
         * 读取失败一律保守取「不支持」(supportsCapability / read 都自带 fallback)。
         */
        fun liveGateContext(): ListeningModeMask.GateContext {
            // Pro 2/3 require a current permission value; unread is not permission. Other
            // supported mode models always expose Off and do not use allow_off.
            val requiresOffPermission = HpControlBus.supportsCapability(Capability.OFF_MODE_PERMISSION.name)
            val allowOff = !requiresOffPermission || offSegmentEnabled(HpControlBus.allowOffOrNull())
            val listeningOk = HpControlBus.supportsCapability(Capability.LISTENING_MODE.name)
            val adaptiveOk = listeningOk && HpControlBus.supportsCapability(Capability.ADAPTIVE_AUDIO.name)
            val transparencyOk = HpControlBus.displayedTransparency()
            val supported = if (!listeningOk) 0 else ListeningModeMask.supportedMask(
                listOf(ListeningModeMask.ANC) +
                    listOfNotNull(if (transparencyOk) ListeningModeMask.TRANSPARENCY else null) +
                    listOfNotNull(if (adaptiveOk) ListeningModeMask.ADAPTIVE else null) +
                    listOfNotNull(if (allowOff) ListeningModeMask.OFF else null)
            )
            val liveBits = PRESS_HOLD_MODES.filter { ListeningModeMask.has(supported, it.bit) }.map { it.bit }
            return ListeningModeMask.GateContext(allowOff, supported, liveBits)
        }

        /** 服务端当前的**有效**掩码(读回来先过闸:隐藏的 Off / 不支持的自适应不进计数)。 */
        fun liveEffectiveMask(gate: ListeningModeMask.GateContext): Int? {
            if (!HpControlBus.isConnected || gate.supportedMask == 0) return null
            val mask = HpControlBus.listeningMaskSnapshot()?.mask ?: return null
            return ListeningModeMask.gate(mask, gate.allowOff, gate.supportedMask)
        }

        var draftMask = 0
        var draftScope: Pair<Long, String>? = null

        /**
         * 把四格一次性刷成 [current]:勾选 + 显示/隐藏。单点成功后别格可能一起变,不能只刷被点的那格;
         * 型号不支持的那格(如老机型上的自适应)也在这里收起 —— 与底槽分段同一口径。
         */
        fun bindAll(current: Int?, gate: ListeningModeMask.GateContext) {
            val session = HpControlBus.sessionToken()
            if (current != null || draftScope != session) {
                draftMask = 0
                draftScope = if (current == null) session else null
            }
            val displayed = current ?: ListeningModeMask.gate(draftMask, gate.allowOff, gate.supportedMask)
            val failNote = IosRow.appStatusKey(HpControlBus.setting("long_press_modes").statusKey)
                ?.takeIf { it == "setting_value_failed" }
                ?.let { key ->
                    val res = resources.getIdentifier(key, "string", packageName)
                    if (res != 0) context.getString(res) else null
                }
            PRESS_HOLD_MODES.forEachIndexed { i, m ->
                val row = modeRows.getOrNull(i) ?: return@forEachIndexed
                row.visibility = if (m.bit in gate.liveBits) View.VISIBLE else View.GONE
                row.bind(
                    context.getString(m.titleRes),
                    displayed != 0 && ListeningModeMask.has(displayed, m.bit),
                    failNote ?: context.getString(m.subtitleRes),
                    m.iconRes
                )
                row.isEnabled = HpControlBus.isConnected && m.bit in gate.liveBits && gate.liveBits.size >= 2
                row.alpha = 1f
            }
            modeFooter.setText(
                if (current == null && ListeningModeMask.countSupported(displayed, gate.supportedMask) == 1)
                    R.string.footer_hold_pick_one_more
                else R.string.footer_controls_gestures
            )
        }

        /**
         * 一次完整刷新(主线程):live 能力快照 + 服务端有效掩码刷三格,**并按连接 / STEM_CONFIG
         * 把上面那张动作卡(聆听模式 / Siri)一起置灰** —— 断连时它按理也点不动(写的是耳机配置)。
         */
        fun applyState() {
            val gate = liveGateContext()
            bindAll(liveEffectiveMask(gate), gate)
            actionIndex = row.choiceIndex()
            // Keep the write-only checklist editable without ticking an unobserved left/right action.
            val modeVisibility = if ((actionIndex == 0 || actionIndex == IosRow.UNREAD_CHOICE) &&
                gate.liveBits.isNotEmpty()) View.VISIBLE else View.GONE
            if (modeCard.visibility != modeVisibility && modeCard.isLaidOut &&
                android.animation.ValueAnimator.areAnimatorsEnabled()) {
                (modeCard.parent as? ViewGroup)?.let {
                    android.transition.TransitionManager.beginDelayedTransition(it,
                        android.transition.AutoTransition().setDuration(180))
                }
            }
            modeHeader.visibility = modeVisibility
            modeCard.visibility = modeVisibility
            modeFooter.visibility = modeVisibility
            val actionEnabled = HpControlBus.isConnected &&
                HpControlBus.supportsCapability(Capability.STEM_CONFIG.name)
            actionRows.forEachIndexed { i, r ->
                r.bind(labels[i], i == actionIndex, row.sharedValueStatus().takeIf { i == actionIndex })
                r.isEnabled = actionEnabled
                r.alpha = 1f
            }
        }
        refreshAction = { applyState() }

        PRESS_HOLD_MODES.forEach { mode ->
            val option = IosOptionRow(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                onSelected = onSelected@{
                    var accepted = false
                    // 每次点击都重新取 live allow_off / 型号支持 + 读服务端当前有效掩码,
                    // 不捕获建页时的旧值,也不拿本地的上一次结果当基线。
                    val gate = liveGateContext()
                    val session = HpControlBus.sessionToken()
                    val opening = HpControlBus.listeningMaskSnapshot()
                    val current = liveEffectiveMask(gate) ?: run {
                        if (mode.bit !in gate.liveBits) return@onSelected false
                        if (draftScope != session) {
                            draftScope = session
                            draftMask = 0
                        }
                        val nextDraft = ListeningModeMask.gate(
                            ListeningModeMask.with(draftMask, mode.bit, !ListeningModeMask.has(draftMask, mode.bit)),
                            gate.allowOff,
                            gate.supportedMask
                        )
                        if (!ListeningModeMask.isUsable(nextDraft, gate.supportedMask)) {
                            // Inline toggle without a popup: mark the first choice right here and save on the second.
                            draftMask = nextDraft
                            bindAll(null, gate)
                            return@onSelected true
                        }
                        val frame = HpControlBus.currentSnapshot()
                        if (frame?.connected != true || frame.sessionId <= 0 || frame.deviceAddress.isBlank()) {
                            return@onSelected false
                        }
                        val code = HpControlBus.applyScopedGesture(me.hyperpods.bridge.backend.ScopedGestureEdit.Modes(
                            frame.deviceAddress, frame.sessionId, nextDraft))
                        if (code == 0) {
                            draftMask = 0
                            draftScope = null
                            accepted = true
                        } else {
                            toast(getString(if (code == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                                R.string.scoped_control_service_unsupported else R.string.toast_set_failed, code))
                        }
                        applyState()
                        return@onSelected accepted
                    }
                    val enabling = !ListeningModeMask.has(current, mode.bit)
                    val next = ListeningModeMask.gate(
                        ListeningModeMask.with(current, mode.bit, enabling),
                        gate.allowOff,
                        gate.supportedMask
                    )
                    if (!enabling && ListeningModeMask.countSupported(
                            ListeningModeMask.with(current, mode.bit, false), gate.supportedMask
                        ) < ListeningModeMask.MIN_MODES
                    ) {
                        // 取消会跌破"至少两位(只算支持的位)":拒绝并把整页刷回服务端现状。
                        toast(getString(R.string.toast_need_two_modes))
                        bindAll(current, gate)
                    } else if (!ListeningModeMask.isUsable(next, gate.supportedMask)) {
                        toast(getString(R.string.toast_need_two_modes))
                        bindAll(current, gate)
                    } else {
                        // Do not promote a missing or changed baseline to a full selection.
                        val code = if (opening == null || HpControlBus.sessionToken() != session ||
                            opening != HpControlBus.listeningMaskSnapshot()) {
                            me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
                        } else HpControlBus.applyListeningMask(opening.edit(next))
                        accepted = code == 0
                        if (code == 0) {
                            // 服务端会把 next 再 gate 一遍(allow_off / 型号),回读**生效值**再全量同步,
                            // 别用 next 原样 —— 否则界面会比设备多勾一位。
                            applyState()
                        } else {
                            toast(getString(if (code == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                                R.string.scoped_control_service_unsupported else R.string.toast_set_failed, code))
                            applyState()
                        }
                    }
                    accepted
                }
            }
            modeRows.add(option)
            modeCard.addView(option)
        }
        val scaffold = pageScaffold(
            context,
            listOf(actionCard, modeHeader, modeCard, modeFooter)
        )
        // 这一页是 App 里唯一的**动态选项页**,页面自己造出来,不在静态 XML 里。IosRow / IosOptionRow
        // 都不是 [HpControlBus.Client],断连后没有东西会来刷新这两张卡(分段的选中态、动作行的可点态)。
        // 所以就地起一个匿名容器实现 Client:附着注册 / 脱离注销,状态变化时主线程重新 applyState。
        return object : FrameLayout(context), HpControlBus.Client {
            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                HpControlBus.register(this)
                applyState()
            }

            override fun onDetachedFromWindow() {
                HpControlBus.unregister(this)
                super.onDetachedFromWindow()
            }

            // 服务回调在 binder 线程 —— 所有视图操作挪回主线程。
            override fun onHpStateChanged() {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    applyState()
                } else {
                    post { applyState() }
                }
            }

            init {
                addView(
                    scaffold,
                    LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        }
    }

    private fun sectionHeader(context: Context, textRes: Int): TextView =
        TextView(context, null, 0, R.style.HpText_SectionHeader).apply {
            setText(textRes)
            tag = TAG_SECTION_HEADER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    private fun footer(context: Context, textRes: Int): TextView =
        TextView(context, null, 0, R.style.HpText_SectionFooter).apply {
            setText(textRes)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    override fun openRenamePage(row: IosRow) {
        if (pageStack.last().key == PAGE_RENAME) return
        push(
            PageEntry(
                title = row.titleText(),
                key = PAGE_RENAME,
                builder = { ctx -> buildRenamePage(ctx) },
                actionLabelRes = R.string.btn_done,
                onAction = { commitRename() }
            )
        )
    }

    private fun push(entry: PageEntry) {
        if (navigating || edgeDragging || pageStack.lastOrNull()?.key == entry.key) return
        savePagePosition()
        stopFindPlayback(showFinishedToast = false)
        pageStack.addLast(entry)
        renderPage(forward = true, animate = true)
    }

    private fun goBack() {
        if (pageStack.size <= 1 || navigating || edgeDragging) return
        if (isOnboardingVisible()) {
            if (onboardingStep != OnboardingProgress.WELCOME) moveOnboarding(OnboardingProgress.previous(onboardingStep))
            else finishOnboarding()
            return
        }
        stopFindPlayback(showFinishedToast = false)
        pageStack.removeLast()
        renderPage(forward = false, animate = true)
    }

    private fun renderPage(forward: Boolean, animate: Boolean) {
        val entry = pageStack.last()

        // 先把导航栏动作复位成"可用"，再让动态页决定自己的初始态 ——
        // 重命名页会在 builder 里按"名字是否为空"把「完成」置灰，顺序反了那次置灰就白做了。
        navAction.isEnabled = true
        navAction.alpha = 1f

        val view = buildPageView(entry)
        val previous = livePageView
        // A pop reveals the destination beneath the outgoing page, just like edge-back.
        pageContainer.addView(view, if (animate && !forward && previous != null) 0 else pageContainer.childCount)
        livePageView = view

        if (animate && previous != null) {
            animatePush(previous, view, forward)
        } else if (previous != null) {
            pageContainer.removeView(previous)
        }

        bindPageViews(entry.key, view)
        updateNavBar(entry, animate)
        attachScrollHairline(view)
        refresh()
        restorePagePosition(view, entry)
    }

    private fun restorePagePosition(view: View, entry: PageEntry) {
        val scroll = view.findViewById<NestedScrollView>(R.id.pageScroll) ?: return
        val restore = entry.position.beginRestore()
        fun afterLayout() {
            scroll.doOnPreDraw {
                if (isDestroyed || view.parent !== pageContainer || !entry.position.isCurrent(restore)) {
                    // 放弃这次恢复：不清 pending 的话，这一页的滚动位置从此不再被记录（capture 会一直早退）。
                    entry.position.abandon(restore)
                    return@doOnPreDraw
                }
                // Width changes and conditional rows can request another layout during this frame.
                if (scroll.isLayoutRequested || scroll.getChildAt(0)?.isLayoutRequested == true) {
                    afterLayout()
                } else {
                    scroll.scrollTo(0, restore.y)
                    entry.position.complete(restore, scroll.scrollY)
                }
            }
        }
        afterLayout()
    }

    /** 静态页读布局；动态页（单选 / 重命名）现搭。 */
    private fun buildPageView(entry: PageEntry): View =
        (entry.builder?.invoke(this) ?: layoutInflater.inflate(entry.layoutRes, pageContainer, false)).also { view ->
            // The Activity background is behind both routes. Each moving page needs its
            // own opaque surface or the previous route bleeds through card gaps and margins.
            view.setBackgroundColor(ContextCompat.getColor(this, pageBackground(entry.key)))
            // Routes own their state; all page layouts reuse the same view IDs.
            view.isSaveFromParentEnabled = false
            applySectionVisibility(view)
            OfflineFeaturePage.attach(entry.key, view)?.let { panel ->
                // Edge-back constructs the destination before it becomes the live route.
                panel.showState(lastRecoveryState, permissionNeedsSettings)
            }
            if (resources.configuration.screenWidthDp >= 840 && entry.key != PAGE_ONBOARDING) {
                val scroll = view.findViewById<NestedScrollView>(R.id.pageScroll)
                scroll?.doOnLayout {
                    val content = scroll.getChildAt(0) ?: return@doOnLayout
                    content.layoutParams = (content.layoutParams as FrameLayout.LayoutParams).apply {
                        width = minOf(scroll.width, resources.getDimensionPixelSize(R.dimen.hp_detail_max_width))
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                }
            }
            entry.viewState?.let { state ->
                when (entry.key) {
                    "system_enhancements" -> view.findViewById<SystemEnhancementsView>(R.id.systemEnhancementsView)?.restoreEditorState(state)
                }
            }
        }

    /** Apple 的推入：新页从右边滑进来，旧页往左挪 28% 并留在下面；返回时反向。 */
    private fun animatePush(previous: View, next: View, forward: Boolean) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            finishPageTransition()
            return
        }
        navigating = true
        val width = (pageContainer.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels).toFloat()
        val duration = PUSH_DURATION_MS
        if (forward) {
            next.translationX = width
            next.elevation = pageDragElevation
            previous.animate().translationX(-width * PARALLAX).setDuration(duration)
                .setInterpolator(EASE).start()
            next.animate().translationX(0f).setDuration(duration).setInterpolator(EASE)
                .withEndAction { finishPageTransition() }
                .start()
        } else {
            next.translationX = -width * PARALLAX
            previous.elevation = pageDragElevation
            previous.animate().translationX(width).setDuration(duration).setInterpolator(EASE)
                .withEndAction { finishPageTransition() }
                .start()
            next.animate().translationX(0f).setDuration(duration).setInterpolator(EASE).start()
        }
    }

    /** Commit the route already selected by the stack, including an interrupted animation. */
    private fun finishPageTransition() {
        edgeSampleCount = 0
        if (!::pageContainer.isInitialized) return
        val current = livePageView
        for (index in pageContainer.childCount - 1 downTo 0) {
            val page = pageContainer.getChildAt(index)
            page.animate().withEndAction(null).cancel()
            if (page !== current) pageContainer.removeView(page)
            else page.translationX = 0f
            if (page === current) page.elevation = 0f
        }
        edgeCurrentView = null
        edgeBelowView = null
        edgeArmed = false
        edgeDragging = false
        navigating = false
        navTitle.animate().cancel()
        navTitle.alpha = 1f
    }

    private fun recordEdgeSample(x: Float, timeMs: Long) {
        if (edgeSampleCount > 0 && timeMs <= edgeSampleT[edgeSampleCount - 1]) {
            edgeSampleX[edgeSampleCount - 1] = x
            return
        }
        if (edgeSampleCount == edgeSampleX.size) {
            System.arraycopy(edgeSampleX, 1, edgeSampleX, 0, edgeSampleX.size - 1)
            System.arraycopy(edgeSampleT, 1, edgeSampleT, 0, edgeSampleT.size - 1)
            edgeSampleCount--
        }
        edgeSampleX[edgeSampleCount] = x
        edgeSampleT[edgeSampleCount] = timeMs
        edgeSampleCount++
    }

    /** Estimate release velocity from the latest monotonic run (stops cleanly at direction reversals). */
    private fun recentEdgeVelocityX(): Float {
        if (edgeSampleCount < 2) return 0f
        val lastIdx = edgeSampleCount - 1
        val lastX = edgeSampleX[lastIdx]
        val lastT = edgeSampleT[lastIdx]
        val stepDx = lastX - edgeSampleX[lastIdx - 1]
        var startIdx = lastIdx - 1
        while (startIdx > 0 && lastT - edgeSampleT[startIdx - 1] <= EDGE_VELOCITY_WINDOW_MS) {
            val prevDx = edgeSampleX[startIdx] - edgeSampleX[startIdx - 1]
            if (stepDx != 0f && prevDx != 0f && (stepDx > 0f) != (prevDx > 0f)) break
            startIdx--
        }
        val dt = (lastT - edgeSampleT[startIdx]).coerceAtLeast(1L)
        return (lastX - edgeSampleX[startIdx]) / dt * 1000f
    }

    // ── iOS 的左缘返回手势 ───────────────────────────────────────────────────

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            launchOverlay?.let { overlay ->
                val skipOnly = overlay.coversControls
                overlay.finishLaunch()
                // A gesture that started over the splash cannot activate a hidden setting.
                if (skipOnly) return true
            }
        }
        if (navigating) return true
        // The guide's back action changes its step, not the underlying settings route.
        if (isOnboardingVisible()) return super.dispatchTouchEvent(ev)
        if (pageStack.size <= 1) return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeSampleCount = 0
                val location = IntArray(2)
                pageContainer.getLocationOnScreen(location)
                edgeArmed = ev.rawX >= location[0] && ev.rawX <= location[0] + edgeWidth
                edgeDragging = false
                edgeDownX = ev.x
                edgeDownY = ev.y
                edgeDownTime = ev.eventTime
                if (edgeArmed) recordEdgeSample(ev.x, ev.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                if (edgeArmed || edgeDragging) recordEdgeSample(ev.x, ev.eventTime)
                if (edgeDragging) {
                    updateEdgeDrag(ev.x - edgeDownX)
                    return true
                }
                if (edgeArmed) {
                    val dx = ev.x - edgeDownX
                    val dy = abs(ev.y - edgeDownY)
                    // 只在"明显是横向"时才抢手势，否则竖着滑列表会被误判成返回
                    if (dx > touchSlop && dx > dy * 1.5f) {
                        beginEdgeDrag()
                        updateEdgeDrag(dx)
                        return true
                    }
                    if (dx < -touchSlop) {
                        edgeArmed = false
                        edgeSampleCount = 0
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (edgeDragging) {
                    recordEdgeSample(ev.x, ev.eventTime)
                    val vx = recentEdgeVelocityX()
                    edgeSampleCount = 0
                    val dx = ev.x - edgeDownX
                    endEdgeDrag(dx, vx, ev.actionMasked == MotionEvent.ACTION_CANCEL)
                    return true
                }
                edgeArmed = false
                edgeSampleCount = 0
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun beginEdgeDrag() {
        edgeDragging = true
        // 抢手势之前先给子视图补一个 CANCEL，否则被按住的那一行会一直停在高亮态
        val cancel = MotionEvent.obtain(
            edgeDownTime,
            SystemClock.uptimeMillis(),
            MotionEvent.ACTION_CANCEL,
            edgeDownX,
            edgeDownY,
            0
        )
        pageContainer.dispatchTouchEvent(cancel)
        cancel.recycle()

        val current = livePageView ?: return
        val previousEntry = pageStack[pageStack.size - 2]
        val below = buildPageView(previousEntry)
        val width = pageContainer.width.coerceAtLeast(1).toFloat()
        below.translationX = -width * PARALLAX
        current.elevation = pageDragElevation
        pageContainer.addView(below, 0)
        restorePagePosition(below, previousEntry)
        edgeCurrentView = current
        edgeBelowView = below
        window.decorView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    private fun updateEdgeDrag(rawDx: Float) {
        val width = pageContainer.width.coerceAtLeast(1).toFloat()
        val dx = rawDx.coerceIn(0f, width)
        edgeCurrentView?.translationX = dx
        edgeBelowView?.translationX = -width * PARALLAX + dx * PARALLAX
    }

    /** 松手：按实时速度外推落点（Apple 动量投影），兼顾轻甩提交与回拉取消。 */
    private fun endEdgeDrag(rawDx: Float, velocityX: Float, cancelled: Boolean = false) {
        edgeDragging = false
        edgeArmed = false
        val current = edgeCurrentView
        val below = edgeBelowView
        edgeCurrentView = null
        edgeBelowView = null
        if (current == null || below == null) return

        val width = pageContainer.width.coerceAtLeast(1).toFloat()
        val dx = rawDx.coerceIn(0f, width)
        // Apple exponential momentum projection: project(v) = (v/1000) * d / (1 - d).
        val projected = dx + (velocityX / 1000f) * EDGE_DECEL_RATE / (1f - EDGE_DECEL_RATE)
        val commit = !cancelled && (
            velocityX > EDGE_FLING_VELOCITY ||
                (velocityX >= -EDGE_REVERSE_VELOCITY && projected > width * EDGE_COMMIT_RATIO)
            )
        val remaining = if (commit) (width - dx).coerceAtLeast(0f) else dx
        val speedPxPerMs = maxOf(abs(velocityX) / 1000f, width / EDGE_SETTLE_MS.toFloat())
        val settleDuration = (remaining / speedPxPerMs).toLong().coerceIn(EDGE_MIN_SETTLE_MS, EDGE_SETTLE_MS)
        val animate = android.animation.ValueAnimator.areAnimatorsEnabled()
        navigating = true

        if (commit) {
            stopFindPlayback(showFinishedToast = false)
            // 手势本身已经把"返回"做完了：上一页接管成当前页，只把旧页滑出去
            livePageView = below
            pageStack.removeLast()
            if (animate) {
                current.animate().translationX(width).setDuration(settleDuration).setInterpolator(EASE)
                    .withEndAction { finishPageTransition() }.start()
                below.animate().translationX(0f).setDuration(settleDuration).setInterpolator(EASE).start()
            } else {
                finishPageTransition()
            }
            bindPageViews(pageStack.last().key, below)
            updateNavBar(pageStack.last(), animate = animate)
            attachScrollHairline(below)
            refresh()
        } else {
            if (animate) {
                below.animate().translationX(-width * PARALLAX).setDuration(settleDuration).setInterpolator(EASE)
                    .withEndAction { finishPageTransition() }.start()
                current.animate().translationX(0f).setDuration(settleDuration).setInterpolator(EASE).start()
            } else {
                finishPageTransition()
            }
        }
    }

    private fun updateNavBar(entry: PageEntry, animate: Boolean) {
        val background = ContextCompat.getColor(this, pageBackground(entry.key))
        findViewById<View>(R.id.appRoot).setBackgroundColor(background)
        // Keep navBar transparent so scrolled content shows through navGlassBackdrop.
        findViewById<View>(R.id.navBar).background = null
        navGlassBackdrop.baseTintColor = background
        navTitle.text = entry.title
        if (pageStack.size > 1) ViewCompat.setStateDescription(navTitle, null)
        btnBack.visibility = if (pageStack.size > 1) View.VISIBLE else View.GONE
        val onboarding = entry.key == PAGE_ONBOARDING
        (findViewById<View>(R.id.categorySidebar)?.parent as? View)?.visibility =
            if (onboarding) View.GONE else View.VISIBLE

        // Apple 的导航栏右侧平时是空的（重连这类动作在「实验室」页里有正式的一行）。
        if (onboarding) {
            btnBack.visibility = if (onboardingStep > OnboardingProgress.WELCOME || !onboardingAutomatic)
                View.VISIBLE else View.GONE
            navAction.visibility = View.VISIBLE
            navAction.setText(if (!onboardingAutomatic) R.string.onboarding_close else R.string.setup_full_skip_compact)
            navAction.contentDescription = if (onboardingAutomatic) getString(R.string.setup_full_skip) else null
            navAction.maxLines = 1
            navAction.setOnClickListener { finishOnboarding() }
        } else if (entry.actionLabelRes != 0) {
            navAction.contentDescription = null
            navAction.visibility = View.VISIBLE
            navAction.text = getString(entry.actionLabelRes)
            navAction.setOnClickListener { entry.onAction?.invoke() }
        } else {
            navAction.contentDescription = null
            navAction.visibility = View.GONE
            navAction.setOnClickListener(null)
        }
        fitNavTitle()

        if (animate) {
            navTitle.animate().cancel()
            navTitle.alpha = 0f
            navTitle.animate().alpha(1f).setDuration(TITLE_FADE_MS).start()
        } else {
            navTitle.alpha = 1f
        }
    }

    private fun pageBackground(key: String): Int = when (key) {
        "system_enhancements" -> R.color.hp_support_page_bg
        "bluetooth_preview", "native_battery_preview" -> R.color.hp_bt_preview_bg
        else -> R.color.hp_grouped_bg
    }

    /** Reserve both sides symmetrically so a long title never paints under Back or Done. */
    private fun fitNavTitle() {
        val bar = findViewById<View>(R.id.navBar)
        if (bar.width <= 0) return
        val rtl = bar.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val backVis = btnBack.visibility == View.VISIBLE
        val actionVis = navAction.visibility == View.VISIBLE
        val key = (bar.width.toLong() shl 48) xor
            (bar.height.toLong() shl 38) xor
            ((if (backVis) btnBack.right else -1).toLong() shl 24) xor
            ((if (backVis) btnBack.left else -1).toLong() shl 14) xor
            ((if (actionVis) navAction.left else -1).toLong() shl 4) xor
            ((if (actionVis) navAction.right else -1).toLong() shl 1) xor
            (if (rtl) 1L else 0L)
        if (key == lastNavFitKey && navTitle.maxWidth != Int.MAX_VALUE) return
        lastNavFitKey = key
        val edge = resources.getDimensionPixelSize(R.dimen.hp_page_margin)
        val back = if (backVis)
            (if (rtl) bar.width - btnBack.left else btnBack.right) + edge else edge
        val action = if (actionVis)
            (if (rtl) navAction.right else bar.width - navAction.left) + edge else edge
        val width = (bar.width - maxOf(back, action) * 2).coerceAtLeast(0)
        if (navTitle.maxWidth != width) navTitle.maxWidth = width
        IosSubpageScaffold.expandBackTouchTarget(bar, btnBack)
    }

    private fun syncNavGlassGeometry(navBar: View) {
        val barHeight = navBar.height
        if (barHeight <= 0) return
        val fadeTail = (26f * resources.displayMetrics.density).toInt()
        val desiredGlassHeight = barHeight + fadeTail
        val lp = navGlassBackdrop.layoutParams
        if (lp.height != desiredGlassHeight) {
            lp.height = desiredGlassHeight
            navGlassBackdrop.layoutParams = lp
        }
        if (navOverlayHeight != barHeight) {
            navOverlayHeight = barHeight
            for (i in 0 until pageContainer.childCount) {
                applyNavOverlayInset(pageContainer.getChildAt(i))
            }
        }
    }

    private fun applyNavOverlayInset(view: View) {
        val topInset = navOverlayHeight.takeIf { it > 0 }
            ?: findViewById<View>(R.id.navBar).height.takeIf { it > 0 }
            ?: return
        val target = view.findViewById<NestedScrollView>(R.id.pageScroll) ?: view
        val baseTop = baseScrollTopPadding.getOrPut(target) { target.paddingTop }
        if (target is NestedScrollView && target.clipToPadding) {
            target.clipToPadding = false
        }
        val wantTop = baseTop + topInset
        if (target.paddingTop != wantTop) {
            target.setPadding(target.paddingLeft, wantTop, target.paddingRight, target.paddingBottom)
        }
    }

    private fun attachScrollHairline(view: View) {
        applyNavOverlayInset(view)
        navHairline.animate().cancel()
        navHairline.alpha = 0f
        val scroll = view.findViewById<NestedScrollView>(R.id.pageScroll)
        val thresholdPx = (28f * resources.displayMetrics.density).coerceAtLeast(1f)
        val initialProgress = NavBarGlassView.fadeProgress(scroll?.scrollY ?: 0, thresholdPx)
        navGlassBackdrop.scrollFraction = initialProgress
        navGlassBackdrop.invalidate()
        if (scroll == null) return
        scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val progress = NavBarGlassView.fadeProgress(scrollY, thresholdPx)
            navGlassBackdrop.scrollFraction = progress
            if (progress > 0f) navGlassBackdrop.invalidate()
        }
    }

    // ── 动态页：单选页 / 重命名页（Apple 里这两个都是"页"，不是弹窗）────────────

    private fun buildChoicePage(
        context: Context,
        row: IosRow,
        key: String,
        labels: List<String>,
        current: Int
    ): View {
        val card = IosCard(context)
        val options = ArrayList<IosOptionRow>()
        var target = HpControlBus.choiceTarget(row.choiceKey())
        labels.forEachIndexed { index, label ->
            val option = IosOptionRow(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                bind(label, index == current, row.sharedValueStatus().takeIf { index == current })
                onSelected = {
                    val accepted = row.applyChoice(index, target)
                    if (accepted) {
                        returnFromChoicePage()
                    }
                    accepted
                }
            }
            card.addView(option)
            options.add(option)
        }
        return object : FrameLayout(context), HpControlBus.Client {
            init { addView(pageScaffold(context, listOf(card))) }
            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                HpControlBus.register(this)
                onHpStateChanged()
            }
            override fun onDetachedFromWindow() {
                HpControlBus.unregister(this)
                super.onDetachedFromWindow()
            }
            override fun onHpStateChanged() {
                // `choiceIndex()` 负数 = 读不到：此时谁都不勾（原来会勾第 0 项＝一个合法值）。
                val current = row.choiceIndex()
                target = HpControlBus.choiceTarget(row.choiceKey())
                options.forEachIndexed { i, option ->
                    option.bind(labels[i], current >= 0 && i == current, row.sharedValueStatus().takeIf { i == current })
                    option.isEnabled = target != null && row.isChoiceAvailable()
                    option.alpha = 1f
                }
            }
        }
    }

    private fun buildRenamePage(context: Context): View {
        val opening = readConnectionSnapshot(control)
        if (renameTargetAddress == null) renameTargetAddress = opening?.deviceAddress.orEmpty()
        val input = EditText(context).apply {
            setText(restoredRename ?: opening?.textValues?.get("display_device_name")?.takeIf { it.isNotBlank() }
                ?: getString(R.string.app_device_fallback))
            restoredRename = null
            setSelection(text.length)
            setSingleLine(true)
            // 保留完整草稿；先截断再 trim 会把合法名称（含前后空格）悄悄改短。
            // 导航按钮与 commitRename 按相同的 trim 后字符/UTF-8 上限校验。
            setBackgroundResource(R.drawable.hp_rename_input_bg)
            setTextColor(ContextCompat.getColor(context, R.color.hp_label))
            setHintTextColor(ContextCompat.getColor(context, R.color.hp_label3))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_body))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitRename()
                    true
                } else {
                    false
                }
            }
        }
        val row = FrameLayout(context).apply {
            val padH = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
            val padV = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
            setPadding(padH, padV, padH, padV)
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val card = IosCard(context).apply {
            addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        renameInput = input
        // Apple：名字是空的时候「完成」是灰的、点不动
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val ready = renameNameSubmittable(s)
                navAction.isEnabled = ready
                navAction.alpha = if (ready) 1f else 0.35f
            }
        })
        navAction.isEnabled = renameNameSubmittable(input.text)
        navAction.alpha = if (navAction.isEnabled) 1f else 0.35f
        return pageScaffold(context, listOf(card))
    }

    /**
     * 「完成」能不能按：名字非空，且不超过设备端两条上限（32 字符 / 64 UTF-8 字节，
     * 见 ProtocolSession.setDeviceName）。与 [commitRename] 的返回码判定同一口径，
     * 只是把注定失败的输入在按下之前挡掉（空名字时「完成」本来就是灰的，这是同一套表现，
     * 不新增文案）。注意输入法键盘的「完成」不经过这个灰态，仍由 commitRename 兜底提示。
     */
    private fun renameNameSubmittable(text: CharSequence?): Boolean {
        val name = text?.toString()?.trim().orEmpty()
        return name.isNotEmpty() && name.length <= RENAME_MAX_CHARS &&
            name.toByteArray(Charsets.UTF_8).size <= RENAME_MAX_BYTES
    }

    /** 动态页的外壳：滚动容器 + 页面内边距，与 page_*.xml 用同一套令牌。 */
    private fun pageScaffold(context: Context, children: List<View>): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val margin = resources.getDimensionPixelSize(R.dimen.hp_page_margin)
            setPadding(
                margin,
                resources.getDimensionPixelSize(R.dimen.hp_choice_top_padding),
                margin,
                resources.getDimensionPixelSize(R.dimen.hp_page_bottom_padding)
            )
            for (child in children) {
                addView(
                    child,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
        }
        return NestedScrollView(context).apply {
            id = R.id.pageScroll
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(
                column,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    /**
     * 选完值退回上一页。**只退一层**是够的：选项页永远是从"那一行所在页"直接推上来的，
     * 而同行连点两下已经被 [openChoicePage] 的 key 判断挡住了，不会叠层。
     */
    private fun returnFromChoicePage() {
        goBack()
    }

    private fun commitRename() {
        val newName = renameInput?.text?.toString()?.trim().orEmpty()
        if (newName.isEmpty()) {
            renameInput?.error = getString(R.string.rename_name_required)
            renameInput?.requestFocus()
            return
        }
        // 输入法「完成」不会经过导航按钮的禁用状态；超长草稿留在原处供用户修改。
        if (!renameNameSubmittable(newName)) {
            renameInput?.error = getString(R.string.inject_rename_too_long)
            renameInput?.requestFocus()
            return
        }
        // 「完成」只按名字判可点，所以 control 为空时这条路径是**可达**的（例如权限被拒后
        // 本实例没绑上控制通道）。原来的 `?: return` 什么都不说：页面不关、名字没改、
        // 用户以为改好了。这里按"没连上"如实失败。
        val c = control ?: run {
            toast(getString(R.string.toast_set_failed, me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY))
            return
        }
        val current = runCatching { c.uiSnapshot?.let(ControlUiSnapshotCodec::decode) }.getOrNull()
        val currentAddress = current?.deviceAddress.orEmpty()
        val expectedAddress = renameTargetAddress.orEmpty()
        if (expectedAddress.isNotBlank() && currentAddress.isNotBlank() &&
            !currentAddress.equals(expectedAddress, ignoreCase = true)) {
            renameInput?.error = getString(R.string.rename_target_changed)
            renameInput?.requestFocus()
            return
        }
        if (current == null || current.sessionId <= 0 || expectedAddress.isBlank()) {
            toast(getString(R.string.toast_set_failed, me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY))
            return
        }
        runCatching { c.setExtendedConfigJson(ScopedRenameEdit(expectedAddress, current.sessionId, newName).encode()) }
            .onSuccess { code ->
                // 只有服务端**真的接受**（0）才关页；非 0（空名 / >32 字符 / >64 字节 /
                // 未连接 / 未就绪）留在这页提示，绝不把"没写进去"演成"改好了"。
                // 判据就是 AIDL 的返回码，与 IosRow.kt:444-450 的写入路径同一口径。
                if (code == me.hyperpods.bridge.AirPodsResult.OK) goBack()
                else toast(getString(R.string.toast_set_failed, code))
            }
            .onFailure { toast(getString(R.string.toast_rename_failed, it.message.orEmpty())) }
    }

    /** 只绑"页面自己刷不出来的那几个"视图：设备头图 / 电量 / 查找行的临时状态。 */
    private fun bindPageViews(pageKey: String, view: View) {
        if (passiveBluetoothPage != null && passiveBluetoothPage != pageKey) {
            passiveBluetoothPage = null
            if (feedbackVisible && control == null && !serviceBindingRegistered && hasBluetoothPermissions()) {
                startAndBind()
            }
        }
        peerAudioCard = view.findViewById<PeerAudioCardView>(R.id.peerAudioCard)?.apply {
            onReturn = { if (peerAudioCard === this) requestPeerAudioReturn(it) }
            onSetup = { if (peerAudioCard === this) openPage("system_enhancements") }
        }
        automaticReturnView = view.findViewById<AutomaticReturnView>(R.id.automaticReturnPolicy)?.apply {
            onChoose = { if (automaticReturnView === this) setAutomaticAudioReturn(it) }
            onSetup = { if (automaticReturnView === this) openPage("system_enhancements") }
        }
        notificationControlHint = view.findViewById(R.id.notificationControlHint)
        bleObservationView = null
        if (pageKey != PAGE_PAIRED_AIRPODS) {
            pairedLoadGeneration++
            pairedAirPodsView = null
            pairedLoading = false
        }
        val nextHeadSettings = view.findViewById<HeadGestureSettingsView>(R.id.headGestureSettings)
        if (headGestureSettings !== nextHeadSettings) headGestureSettings?.stopTrial()
        headGestureSettings = nextHeadSettings
        // 离开查找页（去任何别的页）立即停止播放并把行刷成停止态：提示音不该跟着用户走。
        // 顺带把还开着的确认卡收掉 —— 页面都退了，卡片不该留在屏上。
        if (pageKey != PAGE_FIND) {
            stopFindPlayback(showFinishedToast = false)
            confirmFindDialog?.dismiss()
            confirmFindDialog = null
        }
        if (pageKey != "experiments") {
            assistantRootTestDialog?.dismiss()
            assistantRootTestDialog = null
        }
        rowName = null
        homeHeroStage = null
        homeHeaderView = null
        homeScrollContent = null
        listeningModeHeader = null
        listeningModeCard = null
        volumeSectionHeader = null
        volumeCard = null
        recoveryView = view.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)?.apply {
            onConnect = { if (livePageView === view) requestBluetoothPermissionOrOpenSettings() }
            onBluetoothSettings = { if (livePageView === view) openSystemBluetoothSettings() }
        }
        diagnosticConsent?.dismiss()
        diagnosticIssuesSheet?.dialog?.dismiss()
        diagnosticIssuesSheet = null
        presentIssuesSheetOnScanComplete = false
        diagnosticsView = null
        onboardingView = null
        eqGraph = null
        eqOptRecommended = null
        eqOptCustom = null
        rowHearingAid = null
        rowVersion = null
        batteryLeft = null
        batteryRight = null
        batteryCase = null
        tvBatteryLeft = null
        tvBatteryRight = null
        tvBatteryCase = null
        rowFindLeft = null
        rowFindRight = null
        rowFindCase = null
        // ⚠ 这里**不能**无条件 `renameInput = null`（2026-10-20 审查 S1）：
        // 重命名页的输入框是 buildRenamePage 在 buildPageView 里现搭的（:1154 赋值），
        // 而 bindPageViews 在它**之后**才跑（renderPage :815 → :827）。在此处置空等于
        // 把刚建好的输入框丢掉 → commitRename 读到 null → `newName.isEmpty()` 静默 return，
        // 页面不关、名字不改、连提示都没有。改成"只有非重命名页才清"。
        if (pageKey != PAGE_RENAME) renameInput = null
        if (pageKey != PAGE_RENAME) renameTargetAddress = null
        inlineChoices.clear()

        when (pageKey) {
            "about" -> {
                UpdateSheet.bindStatus(this, view.findViewById(R.id.aboutUpdateRow))
                view.findViewById<View>(R.id.aboutVersionRow)?.apply {
                    isClickable = true
                    isFocusable = true
                    ViewCompat.replaceAccessibilityAction(
                        this,
                        AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                        getString(R.string.about_copy_version_action),
                        null,
                    )
                    val copy = {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText(
                            "MiGo version", me.hyperpods.bridge.BuildConfig.VERSION_NAME))
                        toast(getString(R.string.about_version_copied))
                    }
                    setOnClickListener { copy() }
                    setOnLongClickListener { copy(); true }
                }
            }
            "bluetooth_preview" -> {
                view.findViewById<BluetoothPreviewView>(R.id.bluetoothPreviewView).onSupport = {
                    if (pageStack.elementAtOrNull(pageStack.size - 2)?.key == "system_enhancements") goBack()
                    else openPage("system_enhancements")
                }
            }
            "native_battery_preview" -> {
                view.findViewById<SystemSurfacePreviewView>(R.id.systemSurfacePreviewView).onSupport = {
                    if (pageStack.elementAtOrNull(pageStack.size - 2)?.key == "system_enhancements") goBack()
                    else openPage("system_enhancements")
                }
            }
            "lab" -> {
                diagnosticsView = view.findViewById<DiagnosticsView>(R.id.diagnosticsView)?.apply {
                    onCompatibility = { DiagnosticSupportActivity.open(this@MainActivity) }
                    onExport = { DiagnosticSupportActivity.open(this@MainActivity, previewReport = true) }
                    onCheck = {
                        presentIssuesSheetOnScanComplete = true
                        diagnosticsModel.scan()
                    }
                    onRepair = { repairDetectedProblems() }
                    onOpenIssues = { openDiagnosticIssuesSheet(diagnosticsModel.report) }
                    onAction = { action -> handleDiagnosticAction(action) }
                    render(diagnosticsModel.report)
                }
            }
            PAGE_ONBOARDING -> {
                onboardingView = view.findViewById<OnboardingView>(R.id.onboardingView).apply {
                    onContinue = { advanceSetup(later = false) }
                    onLater = { advanceSetup(later = true) }
                    onDetect = { if (guideActionAllowed()) {
                        setupHost.flow.beginChecks(); persistSetupPosition(); freshSetupReport()
                    } }
                    onResolve = ::resolveSetupCheck
                    onSkipCheck = { item -> if (guideActionAllowed()) {
                        setupHost.flow.checked.add(item)
                        if (!setupHost.flow.skipped.add(item)) setupHost.flow.skipped.remove(item)
                        persistSetupPosition(); freshSetupReport()
                    } }
                    onFeatureChoice = { enabled -> if (guideActionAllowed()) OnboardingProgress.feature(onboardingStep)?.let { feature ->
                        setupHost.choose(this, feature, enabled); persistSetupPosition()
                    } }
                    onReviewFeature = { feature ->
                        if (guideActionAllowed() && onboardingStep == OnboardingProgress.SUMMARY)
                            moveOnboarding(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
                    }
                    onFeatureDetail = { if (guideActionAllowed()) OnboardingProgress.feature(onboardingStep)?.let { feature ->
                        setupHost.detail(feature)?.let { page ->
                            if (isPageSupported(page)) { persistSetupPosition(); openPage(page) }
                            else toast(getString(R.string.setup_b_3))
                        }
                    } }
                    onImportPreferences = { startActivity(Intent(this@MainActivity, PreferenceTransferActivity::class.java)) }
                    onCompatibility = { DiagnosticSupportActivity.open(this@MainActivity) }
                    onProbeRoot = { probeRootAndRefresh() }
                    setupHost.invalidate()
                    renderOnboardingStep(this)
                    renderTierCard(probing = rootProbeInFlight)
                }
            }
            PAGE_HOME -> {
                rowName = view.findViewById(R.id.rowName)
                // 官方主页的「听力健康」段：听力辅助那一行的副标题是状态；「版本」行右侧是固件版本
                rowHearingAid = view.findViewById(R.id.rowHearingAid)
                rowVersion = view.findViewById(R.id.rowVersion)
                // 充电态在视觉上只是环里一个闪电 —— 给读屏一句文本出口，并让它真的可被聚焦。
                batteryLeft = view.findViewById<IosBatteryView>(R.id.batteryLeft)?.apply {
                    a11yLabel = getString(R.string.app_battery_left)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                batteryRight = view.findViewById<IosBatteryView>(R.id.batteryRight)?.apply {
                    a11yLabel = getString(R.string.app_battery_right)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                batteryCase = view.findViewById<IosBatteryView>(R.id.batteryCase)?.apply {
                    a11yLabel = getString(R.string.app_battery_case)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                tvBatteryLeft = view.findViewById(R.id.tvBatteryLeft)
                tvBatteryRight = view.findViewById(R.id.tvBatteryRight)
                tvBatteryCase = view.findViewById(R.id.tvBatteryCase)
                homeHeroStage = view.findViewById(R.id.homeHeroStage)
                homeHeaderView = view.findViewById(R.id.homeHeader)
                homeScrollContent = view.findViewById(R.id.homeScrollContent)
                listeningModeHeader = view.findViewById(R.id.listeningModeHeader)
                listeningModeCard = view.findViewById(R.id.listeningModeCard)
                volumeSectionHeader = view.findViewById(R.id.volumeSectionHeader)
                volumeCard = view.findViewById(R.id.volumeCard)
                val volume = view.findViewById<IosRow>(R.id.rowVolume)
                val percent = view.findViewById<TextView>(R.id.volumePercent)
                val displayPercent: (Int?) -> Unit = { known ->
                    percent.visibility = if (known == null) View.GONE else View.VISIBLE
                    percent.text = known?.let { getString(R.string.ui_volume_percent, it) }.orEmpty()
                }
                volume.onMediaVolumeDisplayed = displayPercent
                displayPercent(volume.displayedMediaVolumePercent)
                recoveryView?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncHomeRecoveryClearance() }
                // Hide live-only controls on frame 0 before async Binder refresh arrives.
                val initialDisconnected = !HpControlBus.isConnected
                val initialControlsVis = if (initialDisconnected) View.GONE else View.VISIBLE
                (listeningModeCard as? IosCard)?.setContentSuppressed(initialDisconnected)
                (volumeCard as? IosCard)?.setContentSuppressed(initialDisconnected)
                listeningModeHeader?.visibility = initialControlsVis
                listeningModeCard?.visibility = initialControlsVis
                volumeSectionHeader?.visibility = initialControlsVis
                volumeCard?.visibility = initialControlsVis
            }
            "device" -> {
                rowName = view.findViewById(R.id.rowName)
                rowVersion = view.findViewById(R.id.rowVersion)
            }
            PAGE_EQ -> {
                eqGraph = view.findViewById<IosEqGraph>(R.id.eqGraph)?.apply {
                    // 一次手势只提交松手时的完整曲线；中途写入会让尚未回读的值成为下一次修改的伴随参数。
                    // 拖动仍实时预览，取消不发送；键盘和读屏每个动作各提交一次。
                    commitWhileDragging = false
                    onBandCommitted = { low, mid, high ->
                        // 写入前再核对画面所属会话；状态推送可能还没来，旧曲线不能写给新耳机。
                        val opening = renderedEqScope
                        if (controlSession != HpControlBus.sessionToken() || opening == null ||
                            opening != HpControlBus.eqSnapshot() || renderedEq?.known != true) {
                            cancelDrag()
                            syncEqGraph()
                        } else {
                            writeEq(opening.edit(opening.value.copy(low = low, mid = mid, high = high)))
                            syncEqGraph()
                        }
                    }
                }
                eqOptRecommended = view.findViewById(R.id.eqOptRecommended)
                eqOptCustom = view.findViewById(R.id.eqOptCustom)
                eqOptRecommended?.onSelected = { selectEqMode(custom = false) }
                eqOptCustom?.onSelected = { selectEqMode(custom = true) }
                syncEqGraph()
            }
            PAGE_FIND -> {
                // 左右两行都声明 action:find_pods，靠 row id 区分声道（见 runRowAction）。
                rowFindLeft = view.findViewById(R.id.rowFindLeft)
                rowFindRight = view.findViewById(R.id.rowFindRight)
            }
            "experiments" -> {
                rowHearingAid = view.findViewById(R.id.rowHearingAid)
            }
            PAGE_A11Y -> {
                // 无障碍页的三组内联单选：按下速度 / 按住时长 / 音量控制
                inlineChoices += InlineChoice(
                    "double_click_interval",
                    optionRows(view, R.id.a11yOptPress0, R.id.a11yOptPress1, R.id.a11yOptPress2)
                )
                inlineChoices += InlineChoice(
                    "click_hold_interval",
                    optionRows(view, R.id.a11yOptHold0, R.id.a11yOptHold1, R.id.a11yOptHold2)
                )
            }
        }
    }

    private fun optionRows(page: View, vararg ids: Int): List<IosOptionRow> =
        // ⚠ vararg Int 在 Kotlin 里是 IntArray，没有 mapNotNull —— 必须先 toList()
        ids.toList().mapNotNull { page.findViewById<IosOptionRow>(it) }

    /** 页内联单选的选中态 + 点击写回；值列表取自 [AppChoiceTable]（与注入侧 CHOICE_UI 逐字一致）。 */
    private fun syncInlineChoices() {
        for (choice in inlineChoices) {
            val labels = AppChoiceTable.generic(choice.choiceId).orEmpty()
                .map { key ->
                    val id = resources.getIdentifier(key, "string", packageName)
                    if (id != 0) getString(id) else key
                }
            if (labels.isEmpty() || choice.rows.isEmpty()) continue
            // **能力门控**：开关行早就按能力隐藏了，而这四组内联单选一直漏着 ——
            // 型号不支持 STEM_CONFIG / SWIPE_FOR_VOLUME 时（AirPods 1/2/3/4、Pro 一代）它们照旧显示，
            // 点一下 `ChoiceSettingWriter` 只按"发包成功"判 OK：勾选真的动了、设备没变、还写进了 pref。
            val capability = AppFeatureTable.capabilityOf(choice.choiceId)
            val supported = capability == null || HpControlBus.showsCapability(capability)
            for (row in choice.rows) {
                val target = if (supported) View.VISIBLE else View.GONE
                if (row.visibility != target) {
                    row.visibility = target
                    row.recomputeContainingCard()
                    if (!supported && inlineGateLogged.add(choice.choiceId)) {
                        android.util.Log.i(
                            "HyperPods/Main",
                            "inline choice ${choice.choiceId} hidden: capability $capability not supported"
                        )
                    }
                }
            }
            if (!supported) continue
            // 读不到 = -1（0 是合法档位）：原来回落到 0，于是「默认」被画成当前值、还一直保持这个勾。
            val target = HpControlBus.choiceTarget(choice.choiceId)
            val setting = HpControlBus.setting(choice.choiceId)
            val current = setting.intValue() ?: IosRow.UNREAD_CHOICE
            val status = IosRow.appStatusKey(setting.statusKey)?.let { key ->
                resources.getIdentifier(key, "string", packageName).takeIf { it != 0 }?.let(::getString)
            }
            choice.rows.forEachIndexed { index, row ->
                row.bind(labels.getOrNull(index).orEmpty(), current >= 0 && index == current, status.takeIf { index == current })
                row.isEnabled = HpControlBus.isConnected && HpControlBus.supportsFeature(choice.choiceId) &&
                    (choice.choiceId != "volume_swipe_interval" || HpControlBus.confirmedSettingBoolean("volume_swipe") == true)
                row.alpha = 1f
                row.onSelected = {
                    val code = HpControlBus.applyChoice(target, choice.choiceId, index)
                    if (code != 0) toast(getString(R.string.toast_set_failed, code))
                    syncInlineChoices()
                    refresh()
                    code == 0
                }
            }
        }
    }

    // ── 刷新 ────────────────────────────────────────────────────────────────

    private fun refresh() {
        if (!feedbackVisible || isFinishing || isDestroyed) return
        if (control != null && previewControl() == null) {
            HpControlBus.refreshBound(this) {
                if (feedbackVisible && !isFinishing && !isDestroyed && HpControlBus.api === control &&
                    HpControlBus.presentationSnapshot() != null) renderCurrentState()
            }
            return
        }
        HpControlBus.notifyChangedSoon()
        HpControlBus.withPresentation { renderCurrentState() }
    }

    private fun renderCurrentState() {
        if (diagnosticsView != null) diagnosticsModel.refreshConnection()
        // A saved hearing route can belong to a different model. Wait for the actual
        // connected model before pruning it, so a temporary disconnect keeps its route.
        if (HpControlBus.isModelKnown() && pageStack.size > 1 &&
            !isPageSupported(pageStack.last().key)) {
            finishPageTransition()
            do {
                pageStack.removeLast()
            } while (pageStack.size > 1 && !isPageSupported(pageStack.last().key))
            renderPage(forward = false, animate = false)
            return
        }
        refreshHeader()
        refreshPairedAirPods()
        syncEqGraph()
        syncInlineChoices()
        refreshHearingRow()
        refreshVersionRow()
        refreshFindRows()
        refreshEntitlementUi()
        // 断连或其他实例已接管播放时，只清理本界面的那一次播放与旧显示。
        if (findPlayingChannel != FIND_CHANNEL_NONE &&
            (!HpControlBus.isConnected || !ownsFindPlayback() ||
                me.hyperpods.bridge.backend.FindWearSafety.callActive(HpControlBus.currentSnapshot()))) {
            stopFindPlayback(showFinishedToast = false)
        }
        // 「连接与排障」三行状态不在这里写（20261028-labui1）：它们是 STATUS 行，只在挂在窗口上
        // （= 那一页可见）时收扇出，由 LabStatus.resolve 一处算出文字和状态点。
        // 以前这里先写一遍、扇出再按另一条路径重写一遍，「宿主: …」后缀几乎一出现就被盖掉。
        // 复核 K193（切换失败的 8 秒窗口要留字）与 OI-K176/L7（宿主 detail）都在 LabStatus 里。
        HpControlBus.takeModeFailure()?.let { failure ->
            val bannerVisible = livePageView?.findViewById<IosSegmented>(R.id.segNoise)
                ?.let { it.isAttachedToWindow && it.isShown } == true
            if (feedbackVisible && !bannerVisible) toast(getString(when (failure) {
                ModeRequestFeedback.Failure.UNCONFIRMED -> R.string.mode_change_unconfirmed
                ModeRequestFeedback.Failure.SEND_FAILED -> R.string.mode_change_send_failed
            }))
        }
    }

    /** Refresh system enhancements runtime state when the page is visible. */
    private fun refreshEntitlementUi() {
        livePageView?.findViewById<SystemEnhancementsView>(R.id.systemEnhancementsView)?.apply {
            onRuntimeChanged = { refresh() }
            refreshRuntime()
        }
        livePageView?.findViewById<TextView>(R.id.presentationNoRootHint)?.let { hint ->
            val profile = DeviceCapabilityDetector.detect(this, HpControlBus.currentSnapshot())
            hint.setText(profile.hintRes)
            hint.visibility = if (profile.needsRootOrLsposedHint || profile.enhancementsPaused) View.VISIBLE else View.GONE
        }
    }

    private fun applySectionVisibility(page: View?) {
        // 页面根可能是 NestedScrollView(静态页),也可能是包了一层的匿名容器(动态页,见
        // buildPressHoldPage)—— 两种情况都要下钻到那一列,否则分区表头 / 脚注的收拢会静默失效。
        var root = (page as? ViewGroup)?.getChildAt(0) as? ViewGroup
        if (root is NestedScrollView) root = root.getChildAt(0) as? ViewGroup
        val column = root ?: return
        // This reusable page owns its disclosure groups. Its standalone headings and
        // support button must not inherit a neighbouring runtime/editor card's visibility.
        if (column is SystemEnhancementsView) return
        var pendingHeader: View? = null
        var card: IosCard? = null
        val sectionText = arrayListOf<View>()
        fun bindCard() {
            card?.bindSectionText(sectionText)
            sectionText.clear()
            card = null
        }
        for (i in 0 until column.childCount) {
            val child = column.getChildAt(i)
            if (child.tag == TAG_SECTION_HEADER) {
                bindCard()
                pendingHeader = child
                continue
            }
            if (child is IosCard) {
                bindCard()
                if (child.id == R.id.listeningModeCard || child.id == R.id.volumeCard) {
                    // Home listening/volume visibility is owned by applyHomeSchemeBChrome().
                    pendingHeader = null
                    continue
                }
                card = child
                pendingHeader?.let { sectionText.add(it) }
                pendingHeader = null
            } else if (child is TextView && card != null && child.id != R.id.presentationNoRootHint) {
                sectionText.add(child)
            }
        }
        bindCard()
    }

    private fun refreshHeader() {
        // One immutable observation owns this render. A second Binder read can
        // already belong to another headset after an external target change.
        val shared = readConnectionSnapshot(control)
        val name = shared?.textValues?.get("display_device_name")?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_device_fallback)
        // 主页标题就是设备名（iOS 26/27 的返回按钮是个圆，不再显示上一页标题）。
        // 正常连接时保持官方头图区块；缺权限/未连接/控制待命才显示恢复入口。
        // 断连时头图要显示**实时值**（「—」）而不是上一会话的旧电量：旧 APK 蓝牙关了还挂着 100/95。
        val connected = shared?.connected ?: (control != null && HpControlBus.isConnected)
        // 读屏仍区分系统蓝牙连接与控制通道就绪，首页不重复显示状态行。
        // 复核 M2：先问「桥接起没起」，再决定读不读 linkState ——
        // linkState 走 withBackend 会惰性初始化后端，App 永远看不到 NOT_STARTED。
        val bridgeStarted = runCatching { control?.isBridgeStarted }.getOrNull() ?: true
        val readState = if (bridgeStarted) shared?.linkState
            ?: runCatching { control?.linkState }.getOrNull() else null
        val state = LinkStateReadPolicy.resolve(bridgeStarted, readState)
        connectionRecovery.expire(SystemClock.elapsedRealtime())
        if (connectionModel.requestAddress != null && !hasBluetoothPermissions()) {
            // A later grant may refresh the list, never dispatch a previous selection.
            connectionModel.cancel()
            uiHandler.removeCallbacks(connectionTimeout)
        }
        pairedSnapshot = if (connectionModel.requestAddress == null) null else shared
        // The protocol may recover after a temporary identity failure. Only a fresh,
        // supported session for the accepted selection can retire its old error.
        val selectionReady = connectionModel.observeSelection(pairedSnapshot)
        if (pairedSnapshot != null && connectionModel.requestAddress == null) {
            // This completed request no longer describes the live control session.
            // Refresh the observation target and picker copy after disconnect or a switch.
            bleObservation?.setTarget(observationTarget())
            pairedAirPodsView?.let(::loadPairedAirPods)
        }
        pairedAirPodsView?.showConnection(shared)
        val selection = connectionModel.currentSelectionSnapshot(pairedSnapshot)
        if (connectionRecovery.pending && selection != null && !selection.connected) {
            val result = selection.intValues["identity_result"]
            if (result == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED ||
                result == me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY) {
                connectionRecovery.failed()
                connectionModel.requestError = selection.textValues[ControlUiSnapshot.STATUS]?.takeIf { it.isNotBlank() }
                    ?: getString(if (result == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                        R.string.paired_airpods_unsupported else R.string.paired_airpods_unconfirmed)
            }
        }
        val selectionOwns = connectionModel.selectionOwnsRecovery(pairedAirPodsView != null)
        if (autoConnectStandbyPending && state == 2 && !selectionOwns) {
            autoConnectStandbyPending = false
            connectionRecovery.clear()
            uiHandler.removeCallbacks(connectionTimeout)
        }
        val requestConnected = if (selectionOwns)
            selectionReady else connected
        // A pending explicit selection cannot inherit another target's rejection.
        val identity = if (connectionModel.requestAddress != null && connectionRecovery.pending) selection else shared
        val recovery = connectionRecovery.state(requestConnected, hasBluetoothPermissions(), control != null && bridgeStarted, state,
            unsupportedDevice = identity?.intValues?.get("identity_result") == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
        diagnosticsModel.updateConnectionRepair(recovery)
        if (!connectionRecovery.pending) {
            autoConnectStandbyPending = false
            uiHandler.removeCallbacks(connectionTimeout)
        }
        lastRecoveryState = recovery
        permissionNeedsSettings = recovery == ConnectionRecovery.State.PERMISSION &&
            bluetoothPermissionDestination() == BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS
        val nowMs = SystemClock.elapsedRealtime()
        if (recovery == ConnectionRecovery.State.HIDDEN || recovery == ConnectionRecovery.State.DISCONNECTED) {
            autoConnectStandbyAttempted = false
            autoConnectStandbyPending = false
            uiHandler.removeCallbacks(standbyAutoConnectRunnable)
        }
        val blockedByUser = shared?.booleanValues?.get("control_blocked_by_user") == true
        if (recovery != ConnectionRecovery.State.STANDBY || blockedByUser) {
            uiHandler.removeCallbacks(standbyAutoConnectRunnable)
        }
        val shouldAutoConnectStandby = recovery == ConnectionRecovery.State.STANDBY &&
            !blockedByUser && !autoConnectStandbyAttempted && !connectionRecovery.pending &&
            feedbackVisible && !isOnboardingVisible() && previewControl() == null
        if (shouldAutoConnectStandby) {
            autoConnectStandbyAttempted = true
            uiHandler.removeCallbacks(standbyAutoConnectRunnable)
            uiHandler.postDelayed(standbyAutoConnectRunnable, STANDBY_AUTO_CONNECT_DELAY_MS)
        }
        val standbyTransitional = if (recovery == ConnectionRecovery.State.STANDBY) {
            val started = standbyStartedAtMs ?: nowMs.also { standbyStartedAtMs = it }
            val elapsed = (nowMs - started).coerceAtLeast(0L)
            val remaining = STANDBY_TRANSITION_MS - elapsed
            uiHandler.removeCallbacks(standbyRevealRunnable)
            if (remaining > 0L) {
                uiHandler.postDelayed(standbyRevealRunnable, remaining)
                true
            } else {
                false
            }
        } else {
            standbyStartedAtMs = null
            uiHandler.removeCallbacks(standbyRevealRunnable)
            false
        }
        recoveryView?.showHomeState(recovery, name, permissionNeedsSettings, standbyTransitional)
        applyHomeSchemeBChrome(recovery, standbyTransitional)
        onboardingView?.let { guide ->
            val granted = hasBluetoothPermissions()
            if (onboardingStep == OnboardingProgress.CONNECT) {
                setupHost.enterChecks(connectionModel.requestAddress, granted)
                showSetupChecks(guide, shared, granted, connected)
            } else {
                setupHost.render(guide, onboardingStep, shared, connectionModel.requestAddress, granted)
            }
            persistSetupPosition()
        }
        pageStack[0].title = name
        if (pageStack.size == 1) {
            navTitle.text = name
            val statusRes = if (recovery == ConnectionRecovery.State.CONNECTING)
                R.string.connection_connecting_action
            else AppStatusCopy.statusRes(connected, bridgeStarted, state)
            ViewCompat.setStateDescription(navTitle, getString(statusRes ?: R.string.product_control_ready))
        }
        rowName?.setValueText(name)
        // 断连就不读电量（服务端也已返回 -1）：缺字段显示「—」，绝不复用上一会话的读数。
        ensureAppStateRequest()
        peerAudioCard?.showSnapshot(shared, peerReturnDispatching)
        automaticReturnView?.showSnapshot(shared)
        notificationControlHint?.showIfUseful(connected,
            NotificationManagerCompat.from(this).areNotificationsEnabled())
        showBatterySnapshot(shared)
    }

    private fun syncHomeRecoveryClearance() {
        val content = homeScrollContent ?: return
        val bar = recoveryView ?: return
        val extra = if (bar.visibility == View.VISIBLE) {
            maxOf(bar.height, bar.minimumHeight) +
                ((bar.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0) +
                resources.getDimensionPixelSize(R.dimen.hp_page_margin)
        } else 0
        val bottom = resources.getDimensionPixelSize(R.dimen.hp_page_bottom_padding) + extra
        if (content.paddingBottom != bottom) content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, bottom)
    }

    private fun showBatterySnapshot(shared: ControlUiSnapshot?) {
        val report = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.from(shared)
        val left = report.left.level
        val right = report.right.level
        val case = report.case.level
        if (batteryLeft != null) {
            homeBatteryTarget = null
        }
        // Retain partial, estimated and historical readings even without an active link.
        val showMeters = lastRecoveryState == ConnectionRecovery.State.HIDDEN ||
            left >= 0 || right >= 0 || case >= 0
        val meterVisibility = if (showMeters) View.VISIBLE else View.GONE
        batteryLeft?.visibility = meterVisibility
        batteryRight?.visibility = meterVisibility
        batteryCase?.visibility = meterVisibility
        tvBatteryLeft?.visibility = meterVisibility
        tvBatteryRight?.visibility = meterVisibility
        tvBatteryCase?.visibility = meterVisibility
        batteryLeft?.level = left
        batteryRight?.level = right
        batteryCase?.level = case
        batteryLeft?.charging = report.left.charging
        batteryRight?.charging = report.right.charging
        batteryCase?.charging = report.case.charging
        batteryLeft?.approximate = report.approximate
        batteryRight?.approximate = report.approximate
        batteryCase?.approximate = report.approximate
        fun batteryText(level: Int) = if (report.approximate && level >= 0)
            getString(R.string.ble_battery_percent, level) else percentText(level)
        tvBatteryLeft?.text = batteryText(left)
        tvBatteryRight?.text = batteryText(right)
        tvBatteryCase?.text = batteryText(case)
        val batteryNow = SystemClock.elapsedRealtime()
        val caseLabel = if (report.caseHistorical) R.string.battery_case_history_label else R.string.app_battery_case
        livePageView?.findViewById<TextView>(R.id.heroCaseBadge)?.setText(caseLabel)
        batteryCase?.a11yLabel = if (case >= 0) BatteryAgeText.caseReport(this, report.caseObservedAtElapsedMs,
            batteryNow, report.caseHistorical) else getString(R.string.app_battery_case)
        livePageView?.findViewById<TextView>(R.id.batteryObservationAge)?.apply {
            // 常规新鲜读数不写时间（Apple 首页没有这一行）；只有估算/过期/历史读数才提醒。
            text = if (BatteryAgeText.worthAnnouncing(report, batteryNow))
                BatteryAgeText.summary(this@MainActivity, report, batteryNow) else ""
            visibility = if (text.isNotBlank()) View.VISIBLE else View.GONE
        }
        batteryLeft?.rootView?.findViewById<View>(R.id.homeHeader)?.let { header ->
            ModelHeroBinding.bind(header, shared?.textValues?.get("display_model_number").orEmpty())
        }
        // 两耳电量**始终各画一个**：左耳电在左耳图下面、右耳电在右耳图下面（各自带 Ⓛ/Ⓡ 徽章）。
        // 撤销的旧规则：2026-10-10 那版"两耳电量相同时只画一个读数"（照 iPhone 官方截图推测），
        // 用户 2026-10-11 指出这样「看不出来是左右」——官方 iPad 版（ipad-01）本来就是左右两个读数。
        // 布局里已经没有 visibility="gone"，这里也不必再动（`LayoutCustomViewTest` 钉住这一点）。
    }

    private fun applyHomeSchemeBChrome(recovery: ConnectionRecovery.State, standbyTransitional: Boolean) {
        val disconnected = recovery != ConnectionRecovery.State.HIDDEN
        val pulsing = recovery == ConnectionRecovery.State.CONNECTING ||
            (recovery == ConnectionRecovery.State.STANDBY && standbyTransitional)
        val liveControlsVisibility = if (disconnected) View.GONE else View.VISIBLE
        (listeningModeCard as? IosCard)?.setContentSuppressed(disconnected)
        (volumeCard as? IosCard)?.setContentSuppressed(disconnected)
        listeningModeHeader?.visibility = liveControlsVisibility
        listeningModeCard?.visibility = liveControlsVisibility
        volumeSectionHeader?.visibility = liveControlsVisibility
        volumeCard?.visibility = liveControlsVisibility

        syncHomeRecoveryClearance()

        homeHeroStage?.let { stage ->
            val tapToSettings = recovery == ConnectionRecovery.State.DISCONNECTED
            val tapToConnect = disconnected && !pulsing && !tapToSettings
            stage.isClickable = tapToSettings || tapToConnect
            stage.setOnClickListener(when {
                tapToSettings -> View.OnClickListener {
                    stage.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                    openSystemBluetoothSettings()
                }
                tapToConnect -> View.OnClickListener {
                    stage.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                    requestBluetoothPermissionOrOpenSettings()
                }
                else -> null
            })
        }
        homeHeaderView?.let { header ->
            val targetAlpha = if (disconnected && !pulsing) 0.78f else 1f
            header.animate().cancel()
            if (header.alpha != targetAlpha) {
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    header.animate().alpha(targetAlpha).setDuration(220L).start()
                } else {
                    header.alpha = targetAlpha
                }
            }
            header.scaleX = 1f
            header.scaleY = 1f
        }
    }

    /** 头图上的百分比：读不到就是「—」（原来这两个 TextView 根本没人写过，一直显示 —）。 */
    private fun percentText(level: Int): String =
        if (level < 0) getString(R.string.app_battery_unknown) else "$level%"

    /**
     * 头图/导航栏里的设备名。
     *
     * 短暂断连保留当前所选设备的展示名称；此字段不参与控制权限判定。
     */
    private fun deviceDisplayName(): String {
        return readConnectionSnapshot(control)?.textValues?.get("display_device_name")?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_device_fallback)
    }

    /** Recommended/custom changes preserve the same current-session band readback. */
    /** @return true = 写入被服务接受（选项行据此决定是否给"成功"反馈）。 */
    private fun selectEqMode(custom: Boolean): Boolean {
        if (!HpControlBus.isConnected || !HpControlBus.supportsFeature("eq_enabled")) {
            syncEqGraph()
            return false
        }
        val current = HpControlBus.eqSnapshot() ?: return false
        val code = writeEq(current.edit(current.value.copy(enabled = custom)))
        syncEqGraph()
        return code == 0
    }

    // 兜底值显式标成"未知"：`HpControlBus.read` 在未绑定/调用抛异常时原样返回它。
    private fun readEqSnapshot(): EqUiSnapshot {
        if (!HpControlBus.isConnected || !HpControlBus.supportsFeature("eq_enabled"))
            return EqUiSnapshot(known = false)
        val snapshot = HpControlBus.eqSnapshot() ?: return EqUiSnapshot(known = false)
        val current = snapshot.value
        return EqUiSnapshot(custom = current.enabled, low = current.low, mid = current.mid, high = current.high,
            known = true,
            confirmed = snapshot.source == me.hyperpods.bridge.backend.SharedEqSnapshot.Source.REPORTED)
    }

    /** Reset uses one scoped packet for recommended mode and all three neutral bands. */
    private fun resetEq() {
        val current = HpControlBus.eqSnapshot()
        if (current != null) {
            writeEq(current.edit(me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED))
            syncEqGraph()
            return
        }
        val frame = HpControlBus.currentSnapshot()
        if (frame?.connected == true && frame.sessionId > 0 && frame.deviceAddress.isNotBlank() &&
            HpControlBus.supportsFeature("eq_enabled")) {
            writeEq(me.hyperpods.bridge.backend.SharedEqEdit(
                frame.deviceAddress, frame.sessionId,
                me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED,
                me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED
            ))
            syncEqGraph()
            return
        }
        toast(getString(R.string.eq_connect_to_adjust))
        syncEqGraph()
    }

    /** Keep interaction feedback scoped to the session; readback remains authoritative. */
    private fun writeEq(edit: me.hyperpods.bridge.backend.SharedEqEdit): Int {
        val session = HpControlBus.sessionToken()
        val before = eqPresentation.show(readEqSnapshot(), session)
        val code = HpControlBus.applyEq(edit)
        if (code == 0) {
            eqPresentation.accept()
        } else {
            if (HpControlBus.sessionToken() == session) {
                eqPresentation.reject(before, readEqSnapshot(), session)
            } else {
                eqPresentation.accept()
            }
            eqGraph?.cancelDrag()
            toast(getString(R.string.toast_set_failed, code))
        }
        return code
    }

    /** 听力辅助那一行的副标题是**状态**（Apple 官方截图：Hearing Aid is On）。 */
    private fun refreshHearingRow() {
        // 先判空：这一行只在主页/实验页存在，其他页每次 refresh 都白读一次主线程 Binder。
        val row = rowHearingAid ?: return
        val setting = HpControlBus.setting("hearing_aid")
        val on = setting.booleanValue()
        row.setSubtitleText(
            when {
                setting.writeFailed -> R.string.setting_value_failed
                on == true -> R.string.row_hearing_aid_sub_on
                on == false -> R.string.row_hearing_aid_sub_off
                else -> R.string.row_hearing_aid_switch_sub
            }
        )
    }

    /**
     * 主页「关于」段的「版本」行：官方那行右侧就是固件版本（例：9A348），点进去才是版本页。
     * 读不到就显示「—」，不留一个空白的值位。
     */
    private fun refreshVersionRow() {
        val row = rowVersion ?: return
        val firmware = AppleFirmwareVersion.format(HpControlBus.displayedFirmware())
        row.setValueText(firmware.ifBlank { getString(R.string.device_info_unread) })
    }

    /** 均衡器曲线图跟着总线走（页面进出、还原、服务回声都经过 refresh()）。 */
    private fun syncEqGraph() {
        val graph = eqGraph ?: return
        val session = HpControlBus.sessionToken()
        graph.controlSession = session
        val connected = HpControlBus.isConnected
        val available = connected && HpControlBus.supportsFeature("eq_enabled") && HpControlBus.eqSnapshot() != null
        for (option in listOfNotNull(eqOptRecommended, eqOptCustom)) {
            option.isEnabled = available
            option.alpha = 1f
        }
        val state = eqPresentation.show(readEqSnapshot(), session)
        val scope = HpControlBus.eqSnapshot()
        if (renderedEq != state || renderedEqScope != scope) graph.cancelDrag()
        renderedEq = state
        renderedEqScope = scope
        if (!state.known) {
            graph.showUnavailable(getString(when {
                !connected -> R.string.eq_connect_to_adjust
                HpControlBus.eqAwaitingReadback() -> R.string.setting_value_sent
                else -> R.string.device_info_unread
            }))
            eqOptRecommended?.bind(getString(R.string.eq_recommended), false)
            eqOptCustom?.bind(getString(R.string.eq_custom), false)
            return
        }
        // 先结束因模式改变而失效的手势，否则 setBands 会把这次真实回读当成拖动回声而丢掉。
        graph.graphEnabled = state.custom && available
        graph.setBands(state.low, state.mid, state.high)
        // 两行单选：选中项右边一个蓝勾（Apple 的写法），没选中的什么都不显示
        eqOptRecommended?.bind(getString(R.string.eq_recommended), !state.custom, null)
        eqOptCustom?.bind(getString(R.string.eq_custom), state.custom, null)
    }

    private fun refreshFindRows() {
        val art = AppleDeviceArt.of(HpControlBus.visibleModelNumber())
        rowFindLeft?.setHeadsetArt(art?.left ?: 0)
        rowFindRight?.setHeadsetArt(art?.right ?: 0)
        val phase = findPlaybackPhase()
        findPresentedPhase = phase
        val playingText = when (phase) {
            FindToneSession.Phase.PENDING -> R.string.row_find_pods_preparing
            FindToneSession.Phase.PLAYING -> R.string.row_find_pods_playing
            FindToneSession.Phase.IDLE -> null
        }
        // 静音等待目标路由时只显示准备中；已失去所有权的旧页面不宣称另一条音轨在播。
        rowFindLeft?.setSubtitleText(
            if (findPlayingChannel == FIND_CHANNEL_LEFT && playingText != null) playingText
            else R.string.row_find_left_sub
        )
        rowFindRight?.setSubtitleText(
            if (findPlayingChannel == FIND_CHANNEL_RIGHT && playingText != null) playingText
            else R.string.row_find_right_sub
        )
        // 盒寻物入口**本期隐藏**（rowFindCase 恒为 null），底层也照旧保留。
        rowFindCase?.setSubtitleText(
            if (casePlaying) R.string.row_find_case_playing else R.string.row_find_case_sub
        )
    }

    // ── 动作行（只有 Activity 能做）─────────────────────────────────────────

    override fun runRowAction(action: String, row: IosRow) {
        when (action) {
            ACTION_COMPATIBILITY -> DiagnosticSupportActivity.open(this)
            ACTION_DIAGNOSTIC_REPORT -> DiagnosticSupportActivity.open(this, previewReport = true)
            ACTION_PREFERENCE_TRANSFER -> startActivity(Intent(this, PreferenceTransferActivity::class.java))
            ACTION_ASSISTANT_ROOT_TEST -> confirmAssistantRootTest()
            ACTION_TRANSPARENCY_TUNING -> if (HpControlBus.visibleModelNumber() == "A3049") {
                startActivity(Intent(this, TransparencyTuningActivity::class.java))
            }
            ACTION_RECONNECT -> reconnect()
            ACTION_CHOOSE_PAIRED_AIRPODS -> openPairedAirPods()
            ACTION_SYSTEM_SETTINGS -> openSystemBluetoothSettings()
            ACTION_BACKGROUND_UNRESTRICTED -> openBatteryOptimizationSettings()
            ACTION_AUTOSTART -> openAutostartSettings()
            ACTION_NOTIFICATIONS -> openNotificationSettings()
            ACTION_PATCH_WIDGET -> openPage("lab")
            ACTION_SUPPORT_DEVELOPER -> AboutActions(this).support()
            ACTION_CHECK_UPDATES -> AboutActions(this).updates()
            ACTION_OPEN_GITHUB -> AboutActions(this).repository()
            ACTION_TAKEOVER -> {
                val display = PeerAudioPresentation.from(readConnectionSnapshot(control))
                if (display.action == PeerAudioPresentation.Action.SETUP) openPage("system_enhancements")
                else display.target?.let(::requestPeerAudioReturn)
            }
            ACTION_EQ_RESET -> {
                resetEq()
                refresh()
            }
            // 左右两行共用 action:find_pods，靠 row id 区分声道（不新增 action 名，不动 AppFeature）。
            ACTION_FIND_PODS -> when (row.id) {
                R.id.rowFindRight -> onFindChannelClicked(FIND_CHANNEL_RIGHT)
                else -> onFindChannelClicked(FIND_CHANNEL_LEFT)
            }
            // 盒寻物入口**本期隐藏**（布局里已无此行）；底层保留，入口恢复时即可用。
            ACTION_FIND_CASE -> toggleFindCase()
        }
    }

    /** Capture the rendered target and revalidate it on the same Binder before dispatch. */
    private fun requestPeerAudioReturn(target: PeerAudioPresentation.Target) {
        if (peerReturnDispatching != null) return
        val owner = control ?: return
        peerReturnDispatching = target
        peerAudioCard?.showSnapshot(readConnectionSnapshot(owner), target)
        connectionExecutor.execute {
            val latest = readConnectionSnapshot(owner)
            val result = if (PeerAudioPresentation.canSubmit(target, latest))
                runCatching { owner.returnAudio(target.address, target.sessionId, target.generation) }
                    .getOrDefault(me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY)
            else me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
            uiHandler.post {
                if (isDestroyed || peerReturnDispatching != target) return@post
                peerReturnDispatching = null
                if (control === owner) {
                    when (result) {
                        me.hyperpods.bridge.AirPodsResult.OK,
                        me.hyperpods.bridge.AirPodsResult.ERR_BUSY -> Unit
                        me.hyperpods.bridge.AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED ->
                            toast(getString(R.string.peer_audio_access_required))
                        me.hyperpods.bridge.AirPodsResult.ERR_NOT_CONNECTED,
                        me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY ->
                            toast(getString(R.string.peer_audio_stale))
                        else -> toast(getString(R.string.toast_set_failed, result))
                    }
                    // OK means accepted. Only a confirmed snapshot can render success.
                    refresh()
                }
            }
        }
    }

    private fun setAutomaticAudioReturn(enabled: Boolean) {
        val owner = control ?: return
        val snapshot = readConnectionSnapshot(owner)
        val flags = snapshot?.booleanValues.orEmpty()
        val access = PeerAudioPresentation.access(flags)
        val observed = flags["automatic_audio_return"]
        if (!access.active || observed == null || observed == enabled) {
            automaticReturnView?.showSnapshot(snapshot)
            return
        }
        val result = runCatching { owner.setToggle("automatic_audio_return", enabled) }
            .getOrDefault(me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY)
        if (result == me.hyperpods.bridge.AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED)
            toast(getString(R.string.peer_audio_access_required))
        else if (result != me.hyperpods.bridge.AirPodsResult.OK)
            toast(getString(R.string.toast_set_failed, result))
        refresh()
    }

    private fun confirmAssistantRootTest() {
        assistantRootTestDialog?.dismiss()
        assistantRootTestDialog = showFloatingConfirmSheet(
            context = this,
            titleRes = R.string.enhancement_root_test_action,
            messageRes = R.string.enhancement_root_test_confirm,
            confirmRes = R.string.enhancement_root_test_start,
        ) {
            runCatching {
                startActivity(Intent(this, AssistantBridgeActivity::class.java)
                    .putExtra(AssistantBridgeActivity.EXTRA_EXPLICIT_ROOT_TEST, true))
            }.onFailure { toast(getString(R.string.enhancement_root_test_failed)) }
        }.also { dialog ->
            dialog.setOnDismissListener { if (assistantRootTestDialog === dialog) assistantRootTestDialog = null }
        }
    }

    /** Explicit connection requests bypass only the device-setting write guard. */
    private fun reconnect() {
        // Ordinary discovery deliberately retains a confirmed unsupported-device rejection.
        // Let the user select a paired candidate instead of offering an ineffective retry.
        if (hasBluetoothPermissions() && readConnectionSnapshot(control)?.intValues?.get("identity_result") ==
            me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED) {
            openPairedAirPods()
            return
        }
        reconnect(null)
    }

    private fun reconnect(address: String?, autoStandby: Boolean = false) {
        connectionRecovery.expire(SystemClock.elapsedRealtime())
        if (!hasBluetoothPermissions()) {
            // Permission loss invalidates a selection. Ask the user to choose again on return.
            requestBluetoothPermissionOrOpenSettings(
                if (address == null) BluetoothAction.CONNECT else BluetoothAction.PICK
            )
            return
        }
        passiveBluetoothPage = null
        if (!autoStandby) {
            autoConnectStandbyPending = false
            uiHandler.removeCallbacks(standbyAutoConnectRunnable)
        }
        if (connectionRecovery.pending) return
        if (!connectionModel.begin(address, SystemClock.elapsedRealtime())) return
        autoConnectStandbyPending = autoStandby
        pairedSnapshot = null
        scheduleConnectionTimeout()
        runCatching {
            if (control == null) startAndBind()
            dispatchConnectionRequest()
        }.onFailure {
            connectionRecovery.failed()
            uiHandler.removeCallbacks(connectionTimeout)
            val message = getString(R.string.toast_generic_failed, it.message.orEmpty())
            diagnosticsModel.failConnectionRepair(message)
            toast(message)
        }
        refresh()
    }

    /** The binder and the pending intent meet here; a click has exactly one dispatch path. */
    private fun dispatchConnectionRequest() {
        if (closeCompletedAutomaticOnboarding()) return
        connectionRecovery.expire(SystemClock.elapsedRealtime())
        val c = control ?: return
        if (!connectionRecovery.takeForDispatch()) return
        val address = connectionModel.requestAddress
        val generation = connectionModel.requestGeneration
        if (address == null) {
            completeConnectionDispatch(runCatching { c.requestConnect() })
        } else {
            val model = connectionModel
            // This completion is owned by the retained request, not the old Activity handler.
            val completionHandler = Handler(Looper.getMainLooper())
            connectionExecutor.execute {
                if (!model.canDispatch(generation, SystemClock.elapsedRealtime())) return@execute
                val baseline = readConnectionSnapshot(c)?.sessionId
                if (!model.canDispatch(generation, SystemClock.elapsedRealtime())) return@execute
                val result = runCatching {
                    if (hasBluetoothPermissions()) c.requestConnectDevice(address)
                    else me.hyperpods.bridge.AirPodsResult.ERR_PERMISSION
                }
                completionHandler.post {
                    model.completeDispatch(generation, baseline, result)
                }
            }
        }
    }

    private fun completeConnectionDispatch(result: Result<Int>) {
        val code = result.getOrNull()
        if (code == 0) {
            refresh()
            return
        }
        connectionRecovery.failed()
        uiHandler.removeCallbacks(connectionTimeout)
        val message = if (code == null) getString(R.string.toast_generic_failed,
            result.exceptionOrNull()?.message.orEmpty()) else when (code) {
            me.hyperpods.bridge.AirPodsResult.ERR_PERMISSION -> getString(R.string.connect_permission_required)
            me.hyperpods.bridge.AirPodsResult.ERR_NOT_CONNECTED -> getString(
                if (connectionModel.requestAddress != null) R.string.paired_airpods_invalid
                else R.string.connect_no_paired)
            me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY -> {
                // The service also returns NOT_READY when Android cannot read Bluetooth state.
                val bluetoothEnabled = runCatching {
                    getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
                }.getOrNull()
                getString(if (bluetoothEnabled == false) R.string.connect_bluetooth_off
                    else R.string.connection_service_title)
            }
            me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG -> getString(R.string.paired_airpods_invalid)
            me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED -> getString(R.string.paired_airpods_unsupported)
            me.hyperpods.bridge.AirPodsResult.ERR_SUPERSEDED -> getString(R.string.paired_airpods_superseded)
            else -> getString(R.string.toast_set_failed, code)
        }
        connectionModel.requestError = message
        diagnosticsModel.failConnectionRepair(message)
        toast(message)
        refresh()
    }

    private fun openPairedAirPods() {
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissionOrOpenSettings(BluetoothAction.PICK)
            return
        }
        if (passiveBluetoothPage != null) passiveBluetoothPage = PAGE_PAIRED_AIRPODS
        if (pageStack.lastOrNull()?.key == PAGE_PAIRED_AIRPODS) {
            pairedAirPodsView?.let(::loadPairedAirPods)
            return
        }
        push(PageEntry(getString(R.string.paired_airpods_title), PAGE_PAIRED_AIRPODS,
            builder = { buildPairedAirPodsPage(it) }))
    }

    private fun buildPairedAirPodsPage(context: Context): View {
        val panel = PairedAirPodsView(context).apply {
            onSelect = select@{ device ->
                if (pairedAirPodsView !== this || !hasBluetoothPermissions()) {
                    if (pairedAirPodsView === this) showPickerPermission(this)
                    return@select
                }
                me.hyperpods.bridge.protocol.AppBleBatteryStore.clear()
                bleObservation?.setTarget(device.address)
                if (pageStack.any { it.key == PAGE_ONBOARDING }) onboardingConnectionRequested = true
                reconnect(device.address)
                refreshPairedAirPods()
            }
            onSettings = { openSystemBluetoothSettings() }
        }
        pairedAirPodsView = panel
        panel.onReload = { if (hasBluetoothPermissions()) loadPairedAirPods(panel) else openPairedAirPods() }
        loadPairedAirPods(panel)
        return pageScaffold(context, listOf(panel))
    }

    /** Includes renamed devices: selecting a bonded address only asks the service to verify it. */
    @android.annotation.SuppressLint("MissingPermission")
    protected open fun pairedAirPodsCandidates(): List<PairedAirPodsDevice> {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            ?: error("Bluetooth adapter unavailable")
        if (!adapter.isEnabled) throw PickerBluetoothOff()
        val snapshot = readConnectionSnapshot(control)
        val verified = getSharedPreferences(
            me.hyperpods.bridge.protocol.DeviceSupportChannel.PREFS, MODE_PRIVATE)
        val remembered = getSharedPreferences("hyperpods_session", MODE_PRIVATE)
        return adapter.bondedDevices.map { device ->
            val address = device.address.uppercase(java.util.Locale.ROOT)
            val current = snapshot != null && snapshot.deviceAddress.equals(address, true) &&
                (snapshot.connected || snapshot.linkState == 1)
            val liveModel = snapshot?.textValues?.get("model_number").orEmpty()
                .takeIf { current && snapshot?.connected == true && AirPodsModels.isKnown(it) }
            val priorModel = verified.getString(address, null)
                ?: remembered.getString("verified_device_model:$address", null)
            PairedAirPodsDevice(device.name.orEmpty(), address,
                modelNumber = liveModel ?: priorModel?.takeIf(AirPodsModels::isKnown).orEmpty(),
                current = current)
        }
    }

    private class PickerBluetoothOff : IllegalStateException()

    private fun showPickerPermission(panel: PairedAirPodsView) {
        if (pairedLoading) pairedLoadGeneration++
        pairedLoading = false
        pairedListError = null
        panel.showPermissionRequired(bluetoothPermissionDestination() ==
            BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS)
    }

    private fun loadPairedAirPods(panel: PairedAirPodsView) {
        if (pairedAirPodsView !== panel) return
        if (!hasBluetoothPermissions()) return showPickerPermission(panel)
        val generation = ++pairedLoadGeneration
        pairedLoading = true
        pairedListError = null
        panel.showLoading()
        connectionExecutor.execute {
            // Page changes and newer reloads retire queued reads before they touch Bluetooth.
            // An already-running query still completes under the existing result guard.
            if (generation != pairedLoadGeneration) return@execute
            val result = runCatching {
                if (!hasBluetoothPermissions()) throw SecurityException()
                pairedAirPodsCandidates()
            }
            uiHandler.post {
                if (isDestroyed || generation != pairedLoadGeneration || pairedAirPodsView !== panel) return@post
                if (!hasBluetoothPermissions()) return@post showPickerPermission(panel)
                pairedLoading = false
                panel.setBusy(connectionRecovery.pending)
                result.onSuccess {
                    panel.showDevices(it)
                    // The bonded-device query may finish after a target switch.
                    if (feedbackVisible) panel.showConnection(readConnectionSnapshot(control))
                }.onFailure {
                    panel.showDevices(emptyList())
                    pairedListError = getString(if (it is PickerBluetoothOff)
                        R.string.connect_bluetooth_off else R.string.paired_airpods_read_failed)
                    panel.showMessage(pairedListError!!)
                }
                if (connectionModel.requestAddress != null) refreshPairedAirPods()
            }
        }
    }

    private fun refreshPairedAirPods() {
        if (pageStack.lastOrNull()?.key != PAGE_PAIRED_AIRPODS) return
        val panel = pairedAirPodsView ?: return
        if (!hasBluetoothPermissions()) return showPickerPermission(panel)
        if (panel.needsPermission) return loadPairedAirPods(panel)
        panel.setBusy(pairedLoading || connectionRecovery.pending)
        if (pairedLoading) return
        pairedListError?.let { panel.showMessage(it); return }
        if (connectionModel.requestAddress == null) return
        val selection = connectionModel.currentSelectionSnapshot(pairedSnapshot)
        val connected = connectionModel.selectionReady(pairedSnapshot)
        val message = when {
            connectionModel.requestError != null -> connectionModel.requestError!!
            connected -> getString(R.string.paired_airpods_connected)
            connectionRecovery.pending -> selection?.textValues?.get(ControlUiSnapshot.STATUS).orEmpty()
                .ifBlank { getString(R.string.paired_airpods_verifying) }
            else -> getString(R.string.paired_airpods_unconfirmed)
        }
        panel.showMessage(message)
    }

    private fun hasBluetoothPermissions(): Boolean =
        me.hyperpods.bridge.protocol.BluetoothConnectAccess.granted(this)

    protected open fun shouldShowBluetoothPermissionRationale(permission: String): Boolean =
        ActivityCompat.shouldShowRequestPermissionRationale(this, permission)

    private fun missingBluetoothPermissions(): List<String> =
        listOf(me.hyperpods.bridge.protocol.BluetoothConnectAccess.permission()).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

    private fun bluetoothPermissionDestination(missing: List<String> = missingBluetoothPermissions()) =
        BluetoothPermissionRecovery.destination(
            requestedBefore = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_BLUETOOTH_PERMISSION_ASKED, false),
            missingPermissions = missing,
            shouldShowRationale = ::shouldShowBluetoothPermissionRationale
        )

    // Home recovery promises to continue connecting, even when its button says Grant.
    private fun requestBluetoothPermissionOrOpenSettings() =
        requestBluetoothPermissionOrOpenSettings(BluetoothAction.CONNECT)

    private fun requestBluetoothPermissionOrOpenSettings(action: BluetoothAction) {
        val connectionMissing = missingBluetoothPermissions()
        val scanMissing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
        // Keep the existing Nearby devices request, but completing a connection needs only CONNECT.
        val missing = if (scanMissing && (connectionMissing.isNotEmpty() || action == BluetoothAction.GRANT_ONLY))
            connectionMissing + Manifest.permission.BLUETOOTH_SCAN else connectionMissing
        if (missing.isEmpty()) {
            // The visible row may predate an external grant. Honor only the current action.
            if (action == BluetoothAction.GRANT_ONLY && (pickerAfterPermission || connectAfterPermission)) {
                cancelBluetoothAction()
            }
            resumeBluetoothAction(action)
            return
        }
        if (!prepareBluetoothAction(action)) return
        when (bluetoothPermissionDestination(connectionMissing.ifEmpty { missing })) {
            BluetoothPermissionRecovery.Destination.PERMISSION_PROMPT -> {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putBoolean(KEY_BLUETOOTH_PERMISSION_ASKED, true).apply()
                permissionLauncher.launch(missing.toTypedArray())
            }
            BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS -> {
                awaitingBluetoothSettings = connectAfterPermission || pickerAfterPermission
                openApplicationSettings()
            }
        }
    }

    /** Called only when control permission is missing. Replace the last click, never inherit it. */
    private fun prepareBluetoothAction(action: BluetoothAction): Boolean {
        if (action == BluetoothAction.CONNECT) {
            connectIntentNonce?.let { previous ->
                if (!connectIntentLedger.retire(previous)) {
                    cancelBluetoothAction()
                    toast(getString(R.string.setup_failed))
                    return false
                }
                connectIntentNonce = null
            }
            val nonce = java.util.UUID.randomUUID().toString()
            connectIntentNonce = nonce
            if (!connectIntentLedger.issue(nonce)) {
                cancelBluetoothAction()
                toast(getString(R.string.setup_failed))
                return false
            }
        } else {
            // A selection interrupted by revocation requires another tap, even above the guide.
            cancelBluetoothAction()
            if (control == null) {
                uiHandler.removeCallbacks(rebindRunnable)
                if (serviceBindingRegistered) releaseControlBinding()
            }
            // Persist the page even with a live Binder. Its replacement after rotation is cold.
            if (action == BluetoothAction.GRANT_ONLY && !onboardingBlocksStartup()) {
                passiveBluetoothPage = pageStack.last().key
            }
        }
        if (connectionRecovery.pending) connectionModel.cancel() else connectionRecovery.clear()
        uiHandler.removeCallbacks(connectionTimeout)
        pickerAfterPermission = action == BluetoothAction.PICK
        connectAfterPermission = action == BluetoothAction.CONNECT
        awaitingBluetoothSettings = false
        return true
    }

    private fun clearBluetoothAction() {
        pickerAfterPermission = false
        connectAfterPermission = false
        awaitingBluetoothSettings = false
        connectIntentNonce = null
    }

    private fun resumeBluetoothAction(action: BluetoothAction = when {
        pickerAfterPermission -> BluetoothAction.PICK
        connectAfterPermission -> BluetoothAction.CONNECT
        else -> BluetoothAction.GRANT_ONLY
    }) {
        val deferredConnect = action == BluetoothAction.CONNECT &&
            (connectAfterPermission || connectIntentNonce != null)
        if (deferredConnect) {
            val nonce = connectIntentNonce
            // Legacy, stale, expired or already consumed Bundles have no dispatch authority.
            if (nonce == null || !connectIntentLedger.consume(nonce)) {
                cancelBluetoothAction()
                refresh()
                return
            }
        }
        clearBluetoothAction() // Persist consumption before starting service or sending Binder IPC.
        when (action) {
            BluetoothAction.GRANT_ONLY -> refresh()
            BluetoothAction.CONNECT -> reconnect()
            BluetoothAction.PICK -> {
                if (!onboardingBlocksStartup()) passiveBluetoothPage = PAGE_PAIRED_AIRPODS
                openPairedAirPods()
            }
        }
    }

    private fun openApplicationSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }.onFailure {
            cancelBluetoothAction()
            toast(getString(R.string.toast_settings_failed, it.message.orEmpty()))
        }
    }

    private fun openSystemBluetoothSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            if (pageStack.lastOrNull()?.key == PAGE_PAIRED_AIRPODS) pairedBluetoothSettingsLauncher.launch(intent)
            else startActivity(intent)
        }.onFailure { toast(getString(R.string.toast_settings_failed, it.message.orEmpty())) }
    }

    /** 「后台无限制」：系统的电池优化列表页（不需要额外申请 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）。 */
    private fun openBatteryOptimizationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            .onFailure { toast(getString(R.string.toast_settings_failed, it.message.orEmpty())) }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(intent) }
            .onFailure { toast(getString(R.string.toast_settings_failed, it.message.orEmpty())) }
    }

    /**
     * MIUI/HyperOS 把自启动放在安全中心里，且这个组件名在不同版本上可能不存在。
     * 打不开就回退到应用详情页并明确提示，不让这次点击变成静默的空动作。
     */
    private fun openAutostartSettings() {
        val miui = Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        )
        runCatching { startActivity(miui) }.onFailure {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                )
                toast(getString(R.string.toast_autostart_manual))
            }.onFailure { toast(getString(R.string.toast_settings_failed, it.message.orEmpty())) }
        }
    }

    // ── 查找：左右声道提示音（App 只负责「确认 + 起停 + 30 秒兜底 + UI 状态」）────────────

    /** 点某一侧：同一侧再点 = 停止；换一侧 = 切过去。真正起播前先弹确认卡。 */
    private fun onFindChannelClicked(channel: Int) {
        // 另一个界面开始播放后，本页可能尚未收到下一次轮询；旧「播放中」不能变成新播放的停止键。
        if (findPlayingChannel != FIND_CHANNEL_NONE && !ownsFindPlayback()) {
            stopFindPlayback(showFinishedToast = false)
        }
        if (findPlayingChannel == channel) {
            stopFindPlayback(showFinishedToast = true)
            return
        }
        // 换另一只耳 / 已经有旧声在播：**先停旧声再弹确认卡** ——
        // 否则确认期间还响着上一只耳的提示音，用户分不清点的是哪一下。
        if (findPlayingChannel != FIND_CHANNEL_NONE) stopFindPlayback(showFinishedToast = false)
        confirmFindTone(channel)
    }

    /**
     * 播放前的确认卡：用 App 自己的 iOS 组件（[IosCard] + `HpText.*`）现搭一个模态窗口，
     * **刻意不用系统的 AlertDialog / 不碰 Xposed** —— 用 AlertDialog 一眼就不像 iOS（见 [IosHost]）。
     *
     * 提示明确要求「先取下耳机」：离耳后再放，才不会把 2.4kHz 提示音直接轰在耳朵里。
     * 只有点了「播放」才真的发声 —— 进查找页、点导航都**不会**播。
     */
    private fun confirmFindTone(channel: Int) {
        if (isFinishing || isDestroyed) return
        // 确认只授权本次、这副耳机；不能在用户阅读安全提示时悄悄转向另一副。
        val expectedControl = HpControlBus.api
        val expectedSession = HpControlBus.sessionToken()
        val expectedPhysical = try {
            // A null result retains the older service contract. A failed modern read does not.
            expectedControl?.uiSnapshot?.let(me.hyperpods.bridge.backend.ControlUiSnapshotCodec::decode)
        } catch (_: Throwable) {
            toast(getString(R.string.toast_find_unavailable))
            return
        }
        if (expectedPhysical != null && (!expectedPhysical.connected || expectedPhysical.sessionId <= 0 ||
                !expectedPhysical.deviceAddress.equals(expectedSession.second, true))) {
            toast(getString(R.string.toast_find_unavailable))
            return
        }
        // 用「在左耳播放提示音」这种整句当确认卡标题：行标题「左耳 / 右耳」太短，单看卡片说不清要做什么。
        val titleRes =
            if (channel == FIND_CHANNEL_LEFT) R.string.row_find_left_sub else R.string.row_find_right_sub
        confirmFindDialog?.dismiss()
        confirmFindDialog = showFloatingConfirmSheet(
            context = this,
            titleRes = titleRes,
            messageRes = R.string.dlg_find_tone_body,
            confirmRes = R.string.btn_find_play,
        ) {
            startFindChannel(channel, expectedControl, expectedSession, expectedPhysical?.sessionId)
        }.also { dialog ->
            dialog.setOnDismissListener { if (confirmFindDialog === dialog) confirmFindDialog = null }
        }
    }

    /**
     * 起播某一侧提示音。**两道门，缺一不播**：
     *   ① 服务实时连接着耳机（连接态）；
     *   ② 有一个**已确认的目标地址**（实时会话地址，必须是合法 MAC）—— 不猜名字、不拿已配对设备顶。
     * 真正的安全发声 / 选路 / 断连即停都在 [AudioPlayer] 里；这里只管起停、30 秒兜底与 UI 状态。
     */
    private fun startFindChannel(
        channel: Int,
        expectedControl: IAirPodsControl?,
        expectedSession: Pair<Long, String>,
        expectedPhysicalSession: Long?
    ) {
        if (!HpControlBus.isConnected || HpControlBus.api !== expectedControl ||
            HpControlBus.sessionToken() != expectedSession) {
            toast(getString(R.string.toast_find_unavailable))
            return
        }
        val address = expectedSession.second
        if (!isFindTargetAddress(address)) {
            toast(getString(R.string.toast_find_unavailable))
            return
        }
        val left = if (channel == FIND_CHANNEL_LEFT) 1f else 0f
        val right = if (channel == FIND_CHANNEL_RIGHT) 1f else 0f
        val physical = findSnapshot()
        if (expectedPhysicalSession != null && (physical == null || !physical.connected ||
                physical.sessionId != expectedPhysicalSession || !physical.deviceAddress.equals(address, true))) {
            toast(getString(R.string.toast_find_unavailable))
            return
        }
        if (me.hyperpods.bridge.backend.FindWearSafety.callActive(physical)) {
            toast(getString(R.string.find_call_blocked))
            return
        }
        if (me.hyperpods.bridge.backend.FindWearSafety.isWorn(physical, address, physical?.sessionId,
                channel == FIND_CHANNEL_LEFT, android.os.SystemClock.elapsedRealtime())) {
            toast(getString(R.string.find_worn_blocked))
            return
        }
        val playbackToken = runCatching {
            AudioPlayer.playFindMyToneSession(this, address, left, right) {
                me.hyperpods.bridge.backend.FindWearSafety.mayUnmute(findSnapshot(), address,
                    physical?.sessionId, channel == FIND_CHANNEL_LEFT, SystemClock.elapsedRealtime())
            }
        }
            .getOrNull()
        if (playbackToken != null) {
            findPlaybackToken = playbackToken
            // 即使此刻 A2DP 已活跃，也申请临时查找路由租约，防止用户刚摘下耳机 500ms 后被 WearAudioRouting 释放掉。
            if (physical != null && expectedControl != null) {
                findRouteLease = FindRouteHandle.acquire(expectedControl, address, physical.sessionId)
            }
            attachFindPlayback(channel, address, physical?.sessionId, playbackToken)
            return
        }
        val failReason = AudioPlayer.lastFailureReason
        val canRequestRoute = failReason != AudioPlayer.FAILURE_COMMUNICATION_ACTIVE &&
            failReason != AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE
        if (canRequestRoute && expectedControl != null && physical != null &&
            FindRouteHandle.acquire(expectedControl, address, physical.sessionId)?.also { findRouteLease = it } != null) {
            beginAwaitingFindRoute(
                channel, address, left, right, expectedControl, expectedSession,
                physical.sessionId
            )
            return
        }
        // null = 无法安全开始（缺蓝牙权限 / 目标输出不存在 / 静音装载失败）：绝不用扬声器兜底。
        stopFindPlayback(showFinishedToast = false)
        toast(getString(when (failReason) {
            AudioPlayer.FAILURE_COMMUNICATION_ACTIVE -> R.string.find_call_blocked
            AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE -> R.string.find_audio_state_unavailable
            else -> R.string.toast_find_unavailable
        }))
    }

    private fun attachFindPlayback(
        channel: Int,
        address: String,
        physicalSessionId: Long?,
        playbackToken: Long
    ) {
        clearFindRouteWaiter()
        findAwaitingRoute = false
        findPlaybackToken = playbackToken
        findPlayingChannel = channel
        findPlayingAddress = address.trim()
        findControlSessionId = physicalSessionId
        // 新一代：这条 30 秒兜底只认自己那一代 —— 旧 timer 停不掉新起的播放。
        val generation = ++findGeneration
        uiHandler.postDelayed(
            { if (generation == findGeneration) stopFindPlayback(showFinishedToast = true) },
            FIND_AUTO_STOP_MS
        )
        // 路由被系统切走时 AudioPlayer 会自己停：轮询把它同步回「停止」的 UI。
        uiHandler.removeCallbacks(findRouteWatch)
        uiHandler.postDelayed(findRouteWatch, FIND_ROUTE_WATCH_MS)
        refreshFindRows()
    }

    private fun beginAwaitingFindRoute(
        channel: Int,
        address: String,
        left: Float,
        right: Float,
        expectedControl: IAirPodsControl,
        expectedSession: Pair<Long, String>,
        physicalSessionId: Long
    ) {
        clearFindRouteWaiter()
        findAwaitingRoute = true
        findPlayingChannel = channel
        findPlayingAddress = address.trim()
        findControlSessionId = physicalSessionId
        val generation = ++findGeneration
        refreshFindRows()

        fun failWait(toastRes: Int) {
            if (generation != findGeneration) return
            stopFindPlayback(showFinishedToast = false)
            toast(getString(toastRes))
        }

        fun tryBindAudio() {
            if (generation != findGeneration || !findAwaitingRoute) return
            if (!HpControlBus.isConnected || HpControlBus.api !== expectedControl ||
                HpControlBus.sessionToken() != expectedSession) {
                failWait(R.string.toast_find_unavailable)
                return
            }
            val currentPhysical = findSnapshot()
            if (me.hyperpods.bridge.backend.FindWearSafety.callActive(currentPhysical)) {
                failWait(R.string.find_call_blocked)
                return
            }
            if (currentPhysical == null || !currentPhysical.connected ||
                currentPhysical.sessionId != physicalSessionId || !currentPhysical.deviceAddress.equals(address, true) ||
                findRouteLease?.renew() != true) {
                failWait(R.string.toast_find_unavailable)
                return
            }
            if (me.hyperpods.bridge.backend.FindWearSafety.isWorn(currentPhysical, address, currentPhysical?.sessionId,
                    channel == FIND_CHANNEL_LEFT, android.os.SystemClock.elapsedRealtime())) {
                failWait(R.string.find_worn_blocked)
                return
            }
            val token = runCatching {
                AudioPlayer.playFindMyToneSession(this, address, left, right) {
                    me.hyperpods.bridge.backend.FindWearSafety.mayUnmute(findSnapshot(), address,
                        physicalSessionId, channel == FIND_CHANNEL_LEFT, SystemClock.elapsedRealtime())
                }
            }.getOrNull()
            if (token != null) {
                attachFindPlayback(channel, address, physicalSessionId, token)
                return
            }
            when (AudioPlayer.lastFailureReason) {
                AudioPlayer.FAILURE_COMMUNICATION_ACTIVE -> failWait(R.string.find_call_blocked)
                AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE -> failWait(R.string.find_audio_state_unavailable)
            }
        }

        val manager = getSystemService(android.media.AudioManager::class.java)
        if (manager != null) {
            val cb = object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>) {
                    tryBindAudio()
                }
            }
            findRouteAudioManager = manager
            findRouteDeviceCallback = cb
            runCatching { manager.registerAudioDeviceCallback(cb, uiHandler) }
        }
        val poll = object : Runnable {
            override fun run() {
                if (generation != findGeneration || !findAwaitingRoute) return
                tryBindAudio()
                if (generation == findGeneration && findAwaitingRoute) {
                    uiHandler.postDelayed(this, 150L)
                }
            }
        }
        val timeout = Runnable { failWait(R.string.toast_find_unavailable) }
        findRoutePollTask = poll
        findRouteTimeoutTask = timeout
        uiHandler.postDelayed(poll, 150L)
        uiHandler.postDelayed(timeout, 2500L)
    }

    private fun clearFindRouteWaiter() {
        findRoutePollTask?.let { uiHandler.removeCallbacks(it) }
        findRoutePollTask = null
        findRouteTimeoutTask?.let { uiHandler.removeCallbacks(it) }
        findRouteTimeoutTask = null
        val cb = findRouteDeviceCallback
        findRouteDeviceCallback = null
        val mgr = findRouteAudioManager
        findRouteAudioManager = null
        if (cb != null && mgr != null) runCatching { mgr.unregisterAudioDeviceCallback(cb) }
    }


    /**
     * 把播放停干净并把行刷成停止态。可重复调用（幂等）。
     * [findGeneration] 自增让所有在途的「30 秒兜底」立即失效 —— 它们停不掉下一次播放。
     */
    private fun stopFindPlayback(showFinishedToast: Boolean) {
        findGeneration++
        clearFindRouteWaiter()
        val wasAwaiting = findAwaitingRoute
        findAwaitingRoute = false
        uiHandler.removeCallbacks(findRouteWatch)
        val playbackToken = findPlaybackToken
        findPlaybackToken = null
        if (playbackToken != null) runCatching { AudioPlayer.stopSession(playbackToken) }
        val lease = findRouteLease
        findRouteLease = null
        lease?.release()
        val wasPlaying = findPlayingChannel != FIND_CHANNEL_NONE && !wasAwaiting
        findPlayingChannel = FIND_CHANNEL_NONE
        findPlayingAddress = ""
        findControlSessionId = null
        refreshFindRows()
        if (showFinishedToast && wasPlaying) toast(getString(R.string.toast_find_finished))
    }

    private fun ownsFindPlayback(): Boolean =
        findAwaitingRoute || findPlaybackToken?.let { AudioPlayer.isPlayingSession(it) } == true

    private fun findPlaybackPhase(): FindToneSession.Phase = when {
        findAwaitingRoute -> FindToneSession.Phase.PENDING
        else -> findPlaybackToken?.let { AudioPlayer.sessionPhase(it) } ?: FindToneSession.Phase.IDLE
    }

    /**
     * 路由守护轮询（200ms）：这层是**兜底**，因为断连广播可能漏、AACP 断了但 A2DP 还在时
     * 提示音会继续放。每轮同时看三件事：服务是否仍连接、当前会话地址是否仍是本次开始地址、
     * 本界面的播放器会话是否仍有效；任一不成立就停止本次播放并把 UI 刷成停止。
     */
    private val findRouteWatch = object : Runnable {
        override fun run() {
            if (findPlayingChannel == FIND_CHANNEL_NONE) return
            if (!ownsFindPlayback()) {
                stopFindPlayback(showFinishedToast = false)
                toast(getString(when (AudioPlayer.lastFailureReason) {
                    AudioPlayer.FAILURE_COMMUNICATION_ACTIVE -> R.string.find_call_blocked
                    AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE -> R.string.find_audio_state_unavailable
                    else -> R.string.find_route_lost
                }))
                return
            }
            // 三重兜底，任一不成立就**立刻**停（200ms 轮询，比等广播更可靠）：
            //   ① 服务仍连接着 —— 断连广播可能漏掉；AACP 断了但 A2DP 没断时提示音会继续放；
            //   ② 当前会话地址仍等于**本次播放开始时的目标地址** —— 不许悄悄漂到别的设备；
            //   ③ 本次 AudioPlayer 会话还在跑 —— 旧界面不能接管其他界面的新播放。
            val connected = HpControlBus.isConnected
            val current = if (connected) HpControlBus.read("") { it.connectedDeviceAddress } else ""
            val lostTarget = current.isBlank() || !current.equals(findPlayingAddress, ignoreCase = true)
            val physical = findSnapshot()
            val changedSession = findControlSessionId != null && physical?.sessionId != findControlSessionId
            val worn = me.hyperpods.bridge.backend.FindWearSafety.isWorn(physical, findPlayingAddress,
                findControlSessionId, findPlayingChannel == FIND_CHANNEL_LEFT,
                android.os.SystemClock.elapsedRealtime())
            val call = me.hyperpods.bridge.backend.FindWearSafety.callActive(physical)
            if (!connected || lostTarget || changedSession || worn || call) {
                stopFindPlayback(showFinishedToast = false)
                toast(getString(when {
                    call -> R.string.find_call_blocked
                    worn -> R.string.find_worn_blocked
                    else -> R.string.find_route_lost
                }))
                return
            }
            if (findPlaybackPhase() != findPresentedPhase) refreshFindRows()
            uiHandler.postDelayed(this, FIND_ROUTE_WATCH_MS)
        }
    }

    private fun findSnapshot(): me.hyperpods.bridge.backend.ControlUiSnapshot? =
        HpControlBus.read(null) { me.hyperpods.bridge.backend.ControlUiSnapshotCodec.decode(it.uiSnapshot) }

    /** 目标地址必须形如 AA:BB:CC:DD:EE:FF —— 空串 / 蓝牙名字一律不算「已确认的目标」。 */
    private fun isFindTargetAddress(address: String?): Boolean =
        address != null && FIND_TARGET_MAC.matches(address.trim())

    private fun toggleFindCase() {
        val c = control ?: return
        if (!c.isCaseConnected) {
            toast(getString(R.string.toast_case_unavailable))
            return
        }
        if (casePlaying) {
            runCatching { c.stopCaseFindSound() }
            casePlaying = false
            refreshFindRows()
            toast(getString(R.string.toast_find_finished))
            return
        }
        runCatching { c.playCaseFindSound() }
            .onSuccess { code ->
                if (code == 0) {
                    casePlaying = true
                    refreshFindRows()
                } else {
                    toast(getString(R.string.toast_find_failed, code))
                }
            }
            .onFailure { toast(getString(R.string.toast_generic_failed, it.message.orEmpty())) }
    }

    /** The visible dialog is the only owner of consent until a click actually starts work. */
    private fun syncDiagnosticIssuesSheet(report: DiagnosticReport) {
        if (diagnosticsView == null || isFinishing || isDestroyed) return
        val activeSheet = diagnosticIssuesSheet
        if (activeSheet != null && activeSheet.dialog.isShowing) {
            if (!report.busy && report.scanned && report.missingItems.isEmpty()) {
                diagnosticIssuesSheet = null
                activeSheet.dialog.dismiss()
                toast(getString(R.string.diag_sheet_all_fixed))
            } else if (report.missingItems.isNotEmpty()) {
                activeSheet.update(report)
            }
            return
        }
        if (presentIssuesSheetOnScanComplete && !report.busy) {
            presentIssuesSheetOnScanComplete = false
            if (report.scanned && report.missingItems.isNotEmpty() && feedbackVisible) {
                openDiagnosticIssuesSheet(report)
            }
        }
    }

    private fun openDiagnosticIssuesSheet(report: DiagnosticReport) {
        if (report.busy || report.missingItems.isEmpty() || isFinishing || isDestroyed) return
        diagnosticIssuesSheet?.dialog?.dismiss()
        val sheet = showDiagnosticIssuesSheet(
            context = this,
            initial = report,
            onAction = ::handleDiagnosticAction,
            onRepairAll = ::repairDetectedProblems,
        )
        diagnosticIssuesSheet = sheet
        sheet.dialog.setOnDismissListener {
            if (diagnosticIssuesSheet === sheet) diagnosticIssuesSheet = null
        }
    }

    private fun confirmDiagnosticAction(
        titleRes: Int,
        messageRes: Int,
        confirmRes: Int,
        perform: () -> Unit,
    ) {
        diagnosticConsent?.dismiss()
        diagnosticConsent = showFloatingConfirmSheet(
            context = this,
            titleRes = titleRes,
            messageRes = messageRes,
            confirmRes = confirmRes,
            dismissOnConfirm = false,
        ) { dialog ->
            // Keep consent visible if a background scan is busy; never run a queued action after leaving.
            if (!dialog.isShowing || diagnosticConsent !== dialog || !feedbackVisible ||
                isFinishing || isDestroyed || diagnosticsView == null) return@showFloatingConfirmSheet
            if (diagnosticsModel.report.busy) {
                toast(getString(R.string.diag_retry_when_idle))
                return@showFloatingConfirmSheet
            }
            diagnosticConsent = null
            dialog.dismiss()
            perform()
        }.also { dialog ->
            dialog.setOnDismissListener { if (diagnosticConsent === dialog) diagnosticConsent = null }
        }
    }

    private fun handleDiagnosticAction(action: DiagnosticAction) {
        when (action) {
            DiagnosticAction.BLUETOOTH -> {
                val access = DiagnosticReader.bluetooth(this)
                if (access.granted == true && (access.off || access.scanGranted != false))
                    openSystemBluetoothSettings()
                else requestBluetoothPermissionOrOpenSettings(BluetoothAction.GRANT_ONLY)
            }
            DiagnosticAction.RECONNECT -> if (diagnosticsModel.beginConnectionRepair()) reconnect()
            DiagnosticAction.BACKGROUND -> openBatteryOptimizationSettings()
            DiagnosticAction.AUTOSTART -> openAutostartSettings()
            DiagnosticAction.NOTIFICATIONS -> openNotificationSettings()
            DiagnosticAction.SYSTEM_SETTINGS -> openSystemBluetoothSettings()
            DiagnosticAction.ENHANCEMENTS -> openPage("system_enhancements")
            DiagnosticAction.CHECK_WIDGET -> confirmDiagnosticAction(
                titleRes = R.string.diag_inspect_widget,
                messageRes = R.string.diag_widget_read_consent,
                confirmRes = R.string.diag_continue,
            ) { diagnosticsModel.inspectWidget() }
            DiagnosticAction.NONE -> Unit
        }
    }

    private fun repairDetectedProblems() {
        val report = diagnosticsModel.report
        if (!report.canRepair) return
        val repair: () -> Unit = {
            // Reuse the permission, timeout and reconnect path; never bypass it with raw commands.
            // The connection may have recovered while the confirmation dialog was open.
            val current = diagnosticsModel.report
            when {
                report.reconnectNeeded && current.reconnectNeeded ->
                    if (diagnosticsModel.beginConnectionRepair(report.widgetRepairNeeded && current.widgetRepairNeeded)) reconnect()
                report.widgetRepairNeeded && current.widgetRepairNeeded -> diagnosticsModel.repairWidget()
                else -> diagnosticsModel.scan()
            }
        }
        if (report.widgetRepairNeeded) {
            confirmDiagnosticAction(
                titleRes = R.string.diag_repair,
                messageRes = R.string.diag_widget_repair_consent,
                confirmRes = R.string.diag_repair_confirm,
            ) { repair() }
        } else repair()
    }

    // ── 服务与权限 ──────────────────────────────────────────────────────────

    /**
     * An explicit, optional onboarding action. Never chain a notification prompt onto Bluetooth
     * permission or service startup; later attempts have a real system-settings route.
     */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        val prefs = getSharedPreferences("hyperpods_settings", MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)) return
        prefs.edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
        runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    private fun startAndBind() {
        if (onboardingBlocksStartup() || passiveBluetoothPage != null) return
        val i = Intent(this, AirPodsControlService::class.java)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i)
            } else {
                startService(i)
            }
        }.onFailure {
            android.util.Log.w("HyperPods/Main", "control service start rejected", it)
        }.isSuccess
        if (!started) {
            connectionRecovery.failed()
            uiHandler.removeCallbacks(connectionTimeout)
            refresh()
            scheduleRebind()
            return
        }
        if (!serviceBindingRegistered) {
            serviceBindingRegistered = runCatching {
                bindService(Intent(this, AirPodsControlService::class.java), conn, BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (serviceBindingRegistered && !serviceBound) {
                uiHandler.removeCallbacks(bindingTimeout)
                bindingDeadlineElapsedMs = SystemClock.elapsedRealtime() + BIND_TIMEOUT_MS
                uiHandler.postDelayed(bindingTimeout, BIND_TIMEOUT_MS)
            } else if (!serviceBindingRegistered) scheduleRebind()
        }
    }

    private fun toast(text: CharSequence) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private fun readConnectionSnapshot(api: IAirPodsControl?): ControlUiSnapshot? =
            HpControlBus.presentationSnapshot(api) ?: runCatching {
                api?.uiSnapshot?.let(ControlUiSnapshotCodec::decode)
            }.getOrNull()

        /**
         * 进程内还活着的 MainActivity 实例数。
         *
         * `HpControlBus` 是进程内单例：任一实例 onDestroy 时无条件 `attach(null)`，
         * 会把**另一个还活着的实例**看到的总线清空（顶栏写「未连接」、电量「—」、40+ 行全灰，
         * 而它自己的 control 还在）。manifest 没设 launchMode，小部件/通知/半屏面板都能再起一个。
         */
        @Volatile private var liveInstances = 0
        private const val PAGE_HOME = "home"
        private const val STANDBY_TRANSITION_MS = 6_500L
        private const val STANDBY_AUTO_CONNECT_DELAY_MS = 350L
        private const val PAGE_ONBOARDING = "onboarding"
        /** 同一拍到达的状态回调/广播合并窗口（两帧左右）。 */
        private const val STATE_REFRESH_COALESCE_MS = 60L
        /** 服务进程被杀后的自动重绑：最多两次，间隔按次数递增（1s、2s）。 */
        private const val MAX_REBINDS = 2
        private const val REBIND_DELAY_MS = 1_000L
        private const val BIND_TIMEOUT_MS = 8_000L
        private const val PAGE_FIND = "find"
        private const val PAGE_RENAME = "rename"

        /** 「名称」页的设备端上限：32 字符 / 64 UTF-8 字节（ProtocolSession.kt:1755-1764）。 */
        private const val RENAME_MAX_CHARS = 32
        private const val RENAME_MAX_BYTES = 64

    private const val PAGE_EQ = "eq"
    private const val PAGE_HEARING_AID = "hha"
    private const val PAGE_HEARING_PROTECTION = "hpp"
    private const val PAGE_SOUNDS = "sounds"
    private const val PAGE_A11Y = "a11y"

        /** 页面布局里分区表头 TextView 的 tag（见 values/attrs.xml 旁注与各 page_*.xml）。 */
        private const val TAG_SECTION_HEADER = "hp_header"

        /** 「聆听模式」多选表：与首页四段同序（关闭 / 通透模式 / 自适应 / 降噪）。 */
        private class PressHoldMode(val titleRes: Int, val subtitleRes: Int, val bit: Int, val iconRes: Int)

        private val PRESS_HOLD_MODES = listOf(
            PressHoldMode(
                R.string.mode_off_ios, R.string.mode_off_ios_sub,
                ListeningModeMask.OFF, R.drawable.ic_mode_off
            ),
            PressHoldMode(
                R.string.mode_transparency_ios, R.string.mode_transparency_ios_sub,
                ListeningModeMask.TRANSPARENCY, R.drawable.hp_ios_mode_transparency
            ),
            PressHoldMode(
                R.string.mode_adaptive_ios, R.string.mode_adaptive_ios_sub,
                ListeningModeMask.ADAPTIVE, R.drawable.hp_ios_mode_adaptive
            ),
            PressHoldMode(
                R.string.mode_anc_ios, R.string.mode_anc_ios_sub,
                ListeningModeMask.ANC, R.drawable.hp_ios_mode_anc
            )
        )

        private const val ACTION_RECONNECT = "reconnect"
        private const val ACTION_COMPATIBILITY = "compatibility"
        private const val ACTION_DIAGNOSTIC_REPORT = "diagnostic_report"
        private const val ACTION_PREFERENCE_TRANSFER = "preference_transfer"
        private const val ACTION_ASSISTANT_ROOT_TEST = "assistant_root_test"
        private const val ACTION_TRANSPARENCY_TUNING = "transparency_tuning"
        private const val ACTION_SYSTEM_SETTINGS = "system_settings"
        private const val ACTION_BACKGROUND_UNRESTRICTED = "background_unrestricted"
        private const val ACTION_AUTOSTART = "autostart"
        private const val ACTION_NOTIFICATIONS = "notifications"
        /** 用户主动开启通知时问一次；拒绝后的入口转到系统设置。 */
        private const val KEY_NOTIFICATION_ASKED = "asked_notification_permission"
        private const val PREFS_NAME = "hyperpods_settings"
        private const val KEY_BLUETOOTH_PERMISSION_ASKED = "asked_bluetooth_permission"
        private const val KEY_BLE_LOCATION_ASKED = "asked_ble_location_permission"
    private const val ACTION_PATCH_WIDGET = "patch_widget"
    private const val ACTION_CHOOSE_PAIRED_AIRPODS = "choose_paired_airpods"
    private const val PAGE_PAIRED_AIRPODS = "paired_airpods"
        private const val ACTION_OPEN_GITHUB = "open_github"
        private const val ACTION_SUPPORT_DEVELOPER = "support_developer"
        private const val ACTION_CHECK_UPDATES = "check_updates"
        private const val ACTION_TAKEOVER = "takeover"
        private const val ACTION_EQ_RESET = "eq_reset"
        private const val ACTION_FIND_PODS = "find_pods"
        private const val ACTION_FIND_CASE = "find_case"

        /** 查找页的两个声道按钮：共用 `action:find_pods`，靠 row id 区分左/右。 */
        private const val FIND_CHANNEL_NONE = 0
        private const val FIND_CHANNEL_LEFT = 1
        private const val FIND_CHANNEL_RIGHT = 2

        /** 提示音 30 秒自动停止；路由/连接守护的 UI 轮询间隔（200ms 兜底漏掉的广播）。 */
        private const val FIND_AUTO_STOP_MS = 30_000L
        private const val FIND_ROUTE_WATCH_MS = 200L

        /** 目标地址必须是标准蓝牙 MAC（与 [me.hyperpods.bridge.utils.FindToneRoutePolicy] 同一口径）。 */
        private val FIND_TARGET_MAC = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        /** Apple 的推入时长与曲线（iOS 的默认弹簧近似：0.32, 0.72, 0, 1）。 */
        private const val PUSH_DURATION_MS = 340L
        private const val PARALLAX = 0.28f
        private const val TITLE_FADE_MS = 180L
        private const val HAIRLINE_FADE_MS = 160L

        /** 左缘手势：起手区 22dp、过 35% 宽度或速度 > 900px/s 就算返回，松手回弹 220ms。 */
        private const val EDGE_SWIPE_DP = 22f
        private const val EDGE_COMMIT_RATIO = 0.35f
        private const val EDGE_FLING_VELOCITY = 900f
        private const val EDGE_REVERSE_VELOCITY = 600f
        private const val EDGE_VELOCITY_WINDOW_MS = 80L
        private const val EDGE_DECEL_RATE = 0.990f
        private const val EDGE_MIN_SETTLE_MS = 120L
        private const val EDGE_SETTLE_MS = 220L
        private val EASE = PathInterpolator(0.32f, 0.72f, 0f, 1f)

        /** 页面 id → 布局。AppUiResourceTest 会按这张表与 page_*.xml 对账。 */
        private val PAGES: Map<String, Int> = linkedMapOf(
            PAGE_HOME to R.layout.page_home,

            "a11y" to R.layout.page_a11y,
            "gestures" to R.layout.page_gestures,
            "head_gestures" to R.layout.page_head_gestures,
            "calls" to R.layout.page_calls,
            "presentation" to R.layout.page_presentation,
            "sounds" to R.layout.page_sounds,            "connect" to R.layout.page_connect,
            "device" to R.layout.page_device,
            PAGE_FIND to R.layout.page_find,
            "battery" to R.layout.page_battery,
            PAGE_EQ to R.layout.page_eq,
        PAGE_HEARING_AID to R.layout.page_hha,
        PAGE_HEARING_PROTECTION to R.layout.page_hpp,
            "about" to R.layout.page_about,
            "version" to R.layout.page_version,
            "lab" to R.layout.page_lab,
            "experiments" to R.layout.page_experiments,
            "system_enhancements" to R.layout.page_system_enhancements,
            "bluetooth_preview" to R.layout.page_bluetooth_preview,
            "native_battery_preview" to R.layout.page_native_battery_preview,
            PAGE_ONBOARDING to R.layout.page_onboarding,
            "more" to R.layout.page_more
        )

        /** 页面 id → 导航栏标题。主页用设备名，不在这张表里。 */
        private val PAGE_TITLES: Map<String, Int> = mapOf(

            "a11y" to R.string.sec_a11y,
            "gestures" to R.string.page_controls_gestures_title,
            "head_gestures" to R.string.head_title,
            "calls" to R.string.sec_calls,
            "presentation" to R.string.system_display_title,
            "sounds" to R.string.sec_sounds,
            "connect" to R.string.product_connections_title,
            "device" to R.string.product_device_info,
            PAGE_FIND to R.string.sec_find,
            "battery" to R.string.sec_battery_health,
            PAGE_EQ to R.string.row_equalizer,
        PAGE_HEARING_AID to R.string.row_hearing_aid,
        PAGE_HEARING_PROTECTION to R.string.row_ppe,
            "about" to R.string.sec_about_self,
            "version" to R.string.row_version,
            "lab" to R.string.sec_advanced,
            "experiments" to R.string.product_experiments_title,
            "system_enhancements" to R.string.system_enhancements_title,
            "bluetooth_preview" to R.string.bt_preview_title,
            "native_battery_preview" to R.string.native_battery_preview_title,
            PAGE_ONBOARDING to R.string.onboarding_title,
            "more" to R.string.help_settings_title
        )
    }
}
