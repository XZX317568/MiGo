package me.hyperpods.bridge.xposed

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.widget.Toast
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.protocol.AirPodsModels

import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialog
import me.hyperpods.bridge.xposed.NativeDialogFactory.uiCtx
import me.hyperpods.bridge.xposed.NativeFeatureLog.log
import me.hyperpods.bridge.xposed.NativePreferenceAccess.findContext

/**
 * Sole owner of the currently injected page, navigation, subscription and pending UI work.
 * Collaborators do not retain Fragment/Screen/Binder truth; release invalidates all its work.
 */
internal class NativeFeaturePageSession(
    private val installNavigationHooks: (android.app.Activity) -> Unit = {},
    private val snapshotReader: NativeUiSnapshotReader = NativeUiSnapshotReader.shared
) : NativeEditorHost {
    internal val choiceEditors = NativeChoiceEditors(this)
    internal val audioEditors = NativeAudioEditors(this, choiceEditors)
    internal val gestureEditors = NativeGestureEditors(this)
    internal val holdSidePage = NativeHoldSidePage(this)
    internal val headGestureEditor = NativeHeadGestureEditor(this)
    internal val deviceActions = NativeDeviceActions(this) { task, delay -> mainHandler.postDelayed(task, delay); Unit }
    @Volatile private var snapshotSubscription: NativeUiSnapshotReader.Subscription? = null
    private val uiValues get() = snapshotSubscription?.snapshot?.let(::NativeUiValues)
    private var presentationHistory: me.hyperpods.bridge.backend.ControlUiSnapshot? = null
    internal val renderer = NativeFeatureStateRenderer({ presentationValues() },
        { screen, key -> NativePreferenceAccess.findAny(screen, key) ?: nativeNavigator?.find(key)
            ?: adoptedRename?.row?.get()?.takeIf { key == KEY_RENAME } },
        { nativeNavigator?.refreshCurrent() }, deferred = { nativeNavigator?.details })
    private val preferences = NativeFeaturePreferences({ presentationValues() }, { syncPreferenceStates(it) },
        ::performAction, ::applyFeature, ::applyBoolToggle, ::installNavigation,
        { adoptedRename = it })
    private val SERVICE_CLASS = "me.hyperpods.bridge.service.AirPodsControlService"
    private val SERVICE_ACTION = "me.hyperpods.bridge.action.BIND_CONTROL"


    /** Resolve the package that owns this injected build; never cross-bind an older install. */
    private val servicePackages = listOf(me.hyperpods.bridge.ModuleContract.APPLICATION_ID)

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Binder thread safe: the shared reader coalesces both injectors off the UI thread. */
    private fun scheduleCoalescedSync() {
        snapshotSubscription?.request()
    }

    private val pendingFeatureApply = mutableMapOf<String, Any>()

    @Volatile
    override var control: IAirPodsControl? = null

    @Volatile
    private var bound = false
    private var boundContext: Context? = null
    private var rebindAttempts = 0
    @Volatile private var registeredCallback: IAirPodsCallback? = null
    private val callbackWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-feature-subscribe").apply { isDaemon = true }
    }
    private val callbackHandler = Handler(Looper.getMainLooper())
    private var presentationPending: Runnable? = null
    private var initializationPending: Runnable? = null
    private var cancelFirstAttach: (() -> Unit)? = null
    private var pageAddress: String? = null
    private var pageSupport: DeviceSupportRegistry.Lease? = null
    private var pageModel: String? = null
    private var adoptedRename: NativeFeaturePreferences.AdoptedRename? = null
    private var removeSupportListener: (() -> Unit)? = null
    private var originalPreferences: PreferenceRestore? = null
    private var pageEpoch = 0L
    private var pageUiSeq = 0L
    @Volatile private var pagePaused = false
    private var pageViewMethod: java.lang.reflect.Method? = null
    private var pageResumedMethod: java.lang.reflect.Method? = null

    internal fun owns(owner: Any?): Boolean = DeviceSupport.target(owner)?.let {
        it.equals(pageAddress, true) && authorized()
    } == true

    private fun authorized(api: IAirPodsControl? = control): Boolean = runCatching {
        if (pagePaused) return@runCatching false
        val token = pageSupport ?: return@runCatching false
        val snapshot = uiValues?.snapshot ?: return@runCatching false
        api != null && DeviceSupport.isCurrentEnhanced(token) && api.isConnected &&
            api.connectedDeviceAddress.equals(token.address, true) && api.modelNumber == token.model &&
            snapshot.connected && snapshot.sessionId == token.session &&
            snapshot.deviceAddress.equals(token.address, true) && snapshot.textValues["model_number"] == token.model
    }.getOrDefault(false)

    /** Read-only identity can outlive a control lease; it never enters authorized(). */
    private fun presentationModel(): String? {
        val fragment = activeFragment ?: return null
        if (!pageVisible(fragment)) return null
        val ctx = findContext(fragment) ?: return null
        val target = DeviceSupport.target(fragment)
        val identity = DeviceSupport.model(pageAddress)
        if (!target.equals(pageAddress, true) ||
            !SystemEnhancementGate.isEnabled(ctx)) return null
        return identity?.takeIf { it == pageModel }
    }

    private fun presentationValues(): NativeUiValues? {
        val model = presentationModel() ?: return null
        val values = uiValues
        val token = pageSupport
        val state = values?.snapshot
        val current = control != null && token != null && DeviceSupport.isCurrentEnhanced(token) &&
            state != null && state.connected && state.sessionId == token.session &&
            state.deviceAddress.equals(token.address, true) && state.textValues["model_number"] == token.model
        // Presentation reads only local identity and one snapshot. Offline history never authorizes writes.
        return if (current) values else NativeUiValues.offline(
            pageAddress.orEmpty(), model, presentationHistory ?: state)
    }

    private fun expireControlWork() {
        controlEpoch++
        pendingFeatureApply.clear()
        runCatching { stopNativeFind() }
        if (!headGestureEditor.isOpen) closeOpenNative()
    }

    private fun withdrawPreferences() {
        expireControlWork()
        nativeNavigator?.details?.clear()
        runCatching { nativeNavigator?.close() }
        nativeNavigator = null
        originalPreferences?.restore()
        originalPreferences = null
        runCatching { adoptedRename?.release() }.onFailure { log("release rename listener: $it") }
        adoptedRename = null
        renderer.clearUnavailableState()
    }

    private fun supportChanged() {
        val fragment = activeFragment ?: return
        if (!DeviceSupport.target(fragment).equals(pageAddress, true)) { releasePage(); return }
        val current = DeviceSupport.lease(pageAddress)
        val model = DeviceSupport.model(pageAddress)
        if (pageSupport != current) expireControlWork()
        pageSupport = current
        if (pageModel != model) withdrawPreferences()
        pageModel = model
        val ctx = findContext(fragment) ?: return
        if (!SystemEnhancementGate.isEnabled(ctx)) {
            withdrawPreferences()
            return
        }
        if (!activatePage(fragment, ctx)) return
        // Existing and newly built pages both synchronize in addPrefsToFunctionSettings.
        addPrefsToFunctionSettings(fragment, ctx)
    }

    /** A retained subscription can withdraw a hidden page, but cannot recreate its UI. */
    private fun pageVisible(fragment: Any? = activeFragment): Boolean {
        if (fragment == null || fragment !== activeFragment || pagePaused) return false
        if (runCatching { pageResumedMethod?.invoke(fragment) as? Boolean }.getOrNull() == false) return false
        val view = if (pageViewMethod != null) {
            runCatching { pageViewMethod?.invoke(fragment) as? android.view.View }.getOrNull()
        } else {
            // Older host wrappers expose their Activity, without exposing a Fragment view.
            val activity = runCatching { XposedHelpers.callMethod(fragment, "getActivity") as? android.app.Activity }.getOrNull()
            activity?.takeUnless { it.isFinishing || it.isDestroyed }?.window?.peekDecorView()
        } ?: return false
        return view.isAttachedToWindow && view.isShown && view.windowVisibility == android.view.View.VISIBLE
    }

    internal fun restoreNavigation(fragment: Any, bundle: android.os.Bundle) {
        if (nativeNavigator != null) return
        navigationOwner = java.lang.ref.WeakReference(fragment)
        restoredNavigation = bundle
    }

    private fun activatePage(fragment: Any, ctx: Context): Boolean {
        val model = presentationModel()
        if (activeFragment !== fragment || model == null) return false
        if (navigationOwner?.get() !== fragment) restoredNavigation = null
        navigationOwner = java.lang.ref.WeakReference(fragment)
        nativeNavigator?.onHostUiAvailable()
        SettingsInjector.trackPageActivity(runCatching {
            XposedHelpers.callMethod(fragment, "getActivity") as? android.app.Activity
        }.getOrNull())
        runCatching { setActiveScreen(XposedHelpers.callMethod(fragment, "getPreferenceScreen")) }
            .onFailure { log("getPreferenceScreen: ${it.message}") }
        ensureService(ctx.applicationContext)
        snapshotSubscription?.setActive(true)
        snapshotSubscription?.request()
        return true
    }

    /** Keep original host rows/listeners while removing only preferences we added. */
    private class PreferenceRestore(root: Any) {
        private data class Saved(val ref: java.lang.ref.WeakReference<Any>,
            val parent: java.lang.ref.WeakReference<Any>?, val properties: Map<String, Any?>)
        private val root = java.lang.ref.WeakReference(root)
        private val states = ArrayList<Saved>()
        private fun call(owner: Any, name: String, vararg args: Any?): Any? =
            runCatching { XposedHelpers.callMethod(owner, name, *args) }.getOrNull()
        private fun children(owner: Any, count: Int = NativePreferenceAccess.childCount(owner)): List<Any> =
            (0 until count).mapNotNull { call(owner, "getPreference", it) }
        init { fun save(node: Any, parent: Any?) {
            // PreferenceCategory.isEnabled() describes its non-clickable heading, not the
            // enabled state inherited by children. Restore the dependency state, not that false heading value.
            val count = NativePreferenceAccess.groupSize(node)
            states += Saved(java.lang.ref.WeakReference(node), parent?.let { java.lang.ref.WeakReference(it) },
                listOf("Title", "Summary", "Order", "Enabled", "Visible").associateWith { suffix ->
                    if (suffix == "Enabled" && count != null) (call(node, "shouldDisableDependents") as? Boolean)?.not()
                        ?: call(node, "isEnabled")
                    else call(node, if (suffix == "Enabled" || suffix == "Visible") "is$suffix" else "get$suffix") })
            if (count != null) children(node, count).forEach { save(it, node) }
        }; save(root, null) }
        fun restore() {
            val originals = states.mapNotNull { it.ref.get() }.toSet()
            fun removeAdded(node: Any) { children(node).forEach { child ->
                if (child !in originals) {
                    val key = call(child, "getKey") as? String
                    if (key?.startsWith("hyperpods_") == true) call(node, "removePreference", child)
                } else removeAdded(child)
            } }
            root.get()?.let(::removeAdded)
            states.forEach { state ->
                val node = state.ref.get() ?: return@forEach
                val parent = state.parent?.get()
                if (parent != null && call(node, "getParent") !== parent) {
                    call(node, "getParent")?.let { call(it, "removePreference", node) }
                    call(parent, "addPreference", node)
                }
                state.properties.forEach { (name, value) -> call(node, "set$name", value) }
            }
        }
    }
    private var activeFragmentRef: java.lang.ref.WeakReference<Any>? = null
    private var activeScreenRef: java.lang.ref.WeakReference<Any>? = null

    /**
     * Fragment / PreferenceScreen 一律**弱引用**（2026-10-17 daily11，OI-K28）。
     *
     * 注入逻辑常驻设置进程，强持有它们会把整棵 Preference 页面树钉在静态字段上，
     * 页面退出后要等进程结束才放。可见期间框架自己持有强引用，读出来就是活的。
     */
    internal val activeFragment: Any? get() = activeFragmentRef?.get()
    private val activeScreen: Any? get() = activeScreenRef?.get()

    private fun setActiveFragment(value: Any?) {
        if (value != null && value === activeFragment) return
        activeFragmentRef = value?.let { java.lang.ref.WeakReference(it) }
        fun method(name: String) = value?.let {
            runCatching { it.javaClass.getMethod(name).apply { isAccessible = true } }.getOrNull()
        }
        pageViewMethod = method("getView")
        pageResumedMethod = method("isResumed")
    }

    private fun setActiveScreen(value: Any?) {
        activeScreenRef = value?.let { java.lang.ref.WeakReference(it) }
    }

    /** The PreferenceScreen we injected into, so state pushes can re-sync it.（弱引用见上） */
    internal var nativeNavigator: NativePreferenceNavigator? = null
    internal var restoredNavigation: android.os.Bundle? = null
    private var navigationOwner: java.lang.ref.WeakReference<Any>? = null
    internal var controlEpoch = 0L

    // Editors retain their authenticated session contract, including an open dialog without
    // a visible preference root. Repeated painting uses presentationValues() separately.
    override fun settingValues(): NativeUiValues? = uiValues?.takeIf { authorized() }

    override fun controlSession(): Pair<Long, String> = controlEpoch to runCatching {
        control?.takeIf { it.isConnected }?.connectedDeviceAddress.orEmpty()
    }.getOrDefault("")

    /** An open editor contains one device's values; confirming it cannot retarget those values. */
    override fun nativeEditGuard(ctx: Context, api: IAirPodsControl): () -> Boolean {
        val expected = controlSession()
        val model = runCatching { api.modelNumber.orEmpty() }.getOrNull()
        return {
            val matches = control === api && controlSession() == expected && runCatching {
                authorized(api) && (model == null || api.modelNumber.orEmpty() == model)
            }.getOrDefault(false)
            if (!matches) Toast.makeText(ctx,
                ModuleStrings.resolve(ctx, "setting_session_changed"), Toast.LENGTH_SHORT).show()
            if (matches) {
                snapshotSubscription?.changed()
                // Editors submit synchronously on main. The delayed read starts after that
                // action returns, including uncertain/exceptional writes without a callback.
                snapshotSubscription?.request()
            }
            matches
        }
    }

    fun refreshListeningPresentation() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { refreshListeningPresentation() }
            return
        }
        if (pagePaused || presentationPending != null) return
        val expectedPage = pageEpoch
        val task = Runnable {
            presentationPending = null
            if (pageEpoch == expectedPage && !pagePaused) activeScreen?.let { renderPreferenceStates(it) }
        }
        presentationPending = task
        mainHandler.post(task)
    }

    /** 当前打开的澎湃原生弹窗（MIUIX 或平台），同一时刻只留一个。 */
    @Volatile
    private var openNative: HpDialog? = null
    internal fun ownsDialog(dialog: HpDialog): Boolean = openNative === dialog
    /**
     * 弹窗一律从屏幕底部弹出（用户 2026-10-04 明确要求）。
     *
     * 此前是"从点中的那一行长出来"：记录触摸点 → show() 后把面板平移到那一行下方 →
     * 连续几百毫秒反复纠正 translationY → 再叠一段自绘的 220ms 展开动画。
     * 它必须对抗 MIUIX 自己的底部滑入动画，表现就是面板先隐身、位置跳、偶尔闪 —— 用户说的"有问题"。
     * 现已整段删除（连同 Activity.dispatchTouchEvent 的触摸点 hook），
     * 完全交给澎湃原生：窗口本来就在底部，入场也是原生的底部滑入。
     */
    override fun closeOpenNative() {
        val d = openNative
        openNative = null
        try {
            d?.dismiss()
        } catch (_: Throwable) {
        }
    }
    fun onFragmentUi(fragment: Any) {
        val ctx = findContext(fragment) ?: return
        DeviceSupport.install(ctx)
        if (activeFragment != null && activeFragment !== fragment) releasePage()
        val address = DeviceSupport.target(fragment)
        if (address == null || !DeviceSupport.isSupported(address)) {
            if (activeFragment === fragment) releasePage()
            return
        }
        if (pageAddress != null && !address.equals(pageAddress, true)) releasePage()
        setActiveFragment(fragment)
        if (pagePaused) rebindAttempts = 0
        pagePaused = false
        pageAddress = address
        val nextSupport = DeviceSupport.lease(address)
        if (pageSupport != nextSupport) expireControlWork()
        pageSupport = nextSupport
        val nextModel = DeviceSupport.model(address)
        if (pageModel != null && pageModel != nextModel) withdrawPreferences()
        pageModel = nextModel
        if (removeSupportListener == null) {
            val expectedEpoch = pageEpoch
            val expectedFragment = java.lang.ref.WeakReference(fragment)
            removeSupportListener = DeviceSupport.onChanged {
                if (pageEpoch == expectedEpoch && activeFragment === expectedFragment.get()) supportChanged()
            }
        }
        // 阶段 2D 授权闸门：未解锁 = 整页零注入（不是灰行；系统页完全原生，见 §4.4）。
        if (!SystemEnhancementGate.isEnabled(ctx)) {
            log("entitlement gate closed — page stays native")
            // Unknown on the first asynchronous read is still the current page. Keep its
            // weak identity and subscription so a later authenticated result can restore it.
            withdrawPreferences()
            return
        }
        val expectedEpoch = pageEpoch
        val expectedUi = ++pageUiSeq
        initializationPending?.let(mainHandler::removeCallbacks)
        cancelFirstAttach?.invoke()
        val injectWhenVisible = object : Runnable {
            private var attempt = 0
            override fun run() {
                initializationPending = null
                if (expectedUi != pageUiSeq || expectedEpoch != pageEpoch || activeFragment !== fragment) return
                val activated = activatePage(fragment, ctx)
                if (activated) try {
                    cancelFirstAttach?.invoke()
                    addPrefsToFunctionSettings(fragment, ctx)
                } catch (t: Throwable) {
                    log("addPrefs fail: $t")
                }
                // Returning from native help can resume before the retained view is shown.
                // Reuse the same bounded, epoch-owned initialization retry to reactivate its reader.
                if ((!activated || nativeNavigator == null) && attempt < 4) {
                    val delay = longArrayOf(150L, 200L, 350L, 500L)[attempt++]
                    initializationPending = this
                    mainHandler.postDelayed(this, delay)
                }
            }
        }
        // A new host may resume before its first traversal. Queue one build after
        // attachment: neither inflate rows inside the host's first measure nor
        // wait for the fallback timer to fire during a drag.
        val root = runCatching { pageViewMethod?.invoke(fragment) as? View }.getOrNull()
        if (root != null && !root.isAttachedToWindow && nativeNavigator == null) {
            fragment.javaClass.classLoader?.let { preferences.prepareTypes(it, callbackWorker) }
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    if (expectedUi != pageUiSeq || expectedEpoch != pageEpoch || activeFragment !== fragment) return
                    cancelFirstAttach = null
                    initializationPending?.let(mainHandler::removeCallbacks)
                    initializationPending = injectWhenVisible
                    mainHandler.post(injectWhenVisible)
                }
                override fun onViewDetachedFromWindow(v: View) = Unit
            }
            root.addOnAttachStateChangeListener(listener)
            cancelFirstAttach = {
                root.removeOnAttachStateChangeListener(listener)
                cancelFirstAttach = null
            }
        }
        injectWhenVisible.run()
    }
    /**
     * 弹窗打开前的统一守卫（2026-10-10 收敛）：服务没绑上时提示一句并延后 500ms 重试。
     *
     * 此前 10 处各写一遍，其中 6 处没有 try/catch —— 延后那一刻页面可能已经没了，
     * dialog.show() 抛 WindowManager$BadTokenException 会把设置进程带走。这里统一包住。
     * 返回 null 表示已提示/已排队重试，调用方直接 return。
     */
    override fun controlOrRetry(ctx: Context, tag: String?, retry: () -> Unit): IAirPodsControl? {
        if (pagePaused) return null
        ensureService(ctx.applicationContext)
        val c = control
        if (c != null) {
            if (authorized(c)) return c
            // 三态：`linkState == 1` 是「系统蓝牙还连着、只是控制通道待命」，音乐可能正从耳机里
            // 放着 —— 那种情形下说「未连接」是假话，而且原来这里从不 requestConnect，
            // 用户只能自己开 App 才能把控制通道救活。统一走 announceControlUnavailable。
            announceControlUnavailable(ctx, c)
            return null
        }
        // 保留拆分前各站点自己的诊断日志（tag 为空表示原来就没有这条日志）
        if (tag != null) log("$tag: control 为空，提示并重试")
        Toast.makeText(ctx, UiCopy.connecting(ctx), Toast.LENGTH_SHORT).show()
        val expectedPage = activeFragment
        val expectedSupport = pageSupport
        val expectedPageEpoch = pageEpoch
        mainHandler.postDelayed(object : Runnable {
            private var checks = 0

            override fun run() {
                if (pagePaused || pageEpoch != expectedPageEpoch || activeFragment !== expectedPage ||
                    pageSupport != expectedSupport || !DeviceSupport.isCurrentEnhanced(expectedSupport)) return
                if (control != null) {
                    runCatching { retry() }.onFailure {
                        log("dialog retry: ${it.javaClass.simpleName}")
                        Toast.makeText(ctx, UiCopy.failure(ctx, -1), Toast.LENGTH_SHORT).show()
                    }
                } else if (++checks < 2) {
                    mainHandler.postDelayed(this, 500)
                } else {
                    log("dialog retry: control still unavailable")
                    Toast.makeText(ctx, UiCopy.controlConnecting(ctx), Toast.LENGTH_SHORT).show()
                }
            }
        }, 500)
        return null
    }
    /**
     * 控制通道不可用时的统一处置（connect1）。
     *
     * 三态里 1 = 系统蓝牙还连着、只是控制通道按策略待命：这时**先请服务接管控制通道**，
     * 再提示「正在接管」；2 = 真的两边都不在，才提示重新连接。
     *
     * 为什么不统一写「耳机未连接」：待命状态下音乐照常从耳机出，说"未连接"是假话，
     * 用户会以为耳机掉了（这正是"它自己断连了"的观感来源）。
     */
    override fun announceControlUnavailable(ctx: Context, c: IAirPodsControl) {
        if (!DeviceSupport.isSupported(pageAddress) || !runCatching { c.connectedDeviceAddress.equals(pageAddress, true) }.getOrDefault(false)) return
        val state = runCatching { c.linkState }.getOrNull()
        if (state == 1) {
            val result = runCatching { c.requestConnect() }.getOrNull()
            if (result != AirPodsResult.OK) {
                Toast.makeText(ctx, UiCopy.connectionFailure(ctx, result), Toast.LENGTH_LONG).show()
                return
            }
            // 前台服务起不来时，「接管」这条也救不回来（服务随时被回收）——
            // 这时必须把用户指去 App，而不是笼统说「控制通道待命」。
            val foregroundSuspect = runCatching { c.foregroundState == 1 }.getOrDefault(false)
            Toast.makeText(
                ctx,
                if (foregroundSuspect) UiCopy.foregroundNotRunning(ctx) else UiCopy.controlStandby(ctx),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val message = if (state == 2) UiCopy.controlDisconnected(ctx) else ModuleStrings.resolve(ctx, "app_status_unknown")
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }
    /** Empty, unknown and disconnected models never advertise advanced capabilities. */
    override fun supportedModelCaps(): Set<String> {
        val c = control ?: return emptySet()
        return runCatching {
            if (!authorized(c)) emptySet()
            else me.hyperpods.bridge.protocol.AirPodsModels.of(c.modelNumber).capabilities.map { it.name }.toSet()
        }.getOrDefault(emptySet())
    }
    private fun applyBoolToggle(ctx: Context, screen: Any, id: String, enabled: Boolean): Boolean =
        submitSwitch(ctx, screen, id, enabled)

    internal fun applyFeature(ctx: Context, feature: Feature, enabled: Boolean): Boolean {
        val id = when (feature) {
            Feature.AUTO_CONNECT -> "auto_connect"
            Feature.MULTI_DEVICE -> "multi_device"
            else -> feature.settingId ?: return false
        }
        return submitSwitch(ctx, activeScreen ?: return false, id, enabled)
    }

    /** Keep the host thumb at its confirmed value until the reader publishes a new one. */
    private fun submitSwitch(ctx: Context, screen: Any, id: String, enabled: Boolean): Boolean {
        val api = control ?: return false
        val token = pageSupport ?: return false
        val subscription = snapshotSubscription ?: return false
        val snapshot = subscription.snapshot ?: return false
        if (pagePaused || !DeviceSupport.isCurrentEnhanced(token) || !snapshot.connected ||
            snapshot.sessionId != token.session || !snapshot.deviceAddress.equals(token.address, true) ||
            snapshot.textValues["model_number"] != token.model) return false
        val local = id == LOCAL_CASE_ALERT_ID || id == LOCAL_LID_POPUP_ID || id == LOCAL_LID_ISLAND_ID
        val epoch = controlEpoch
        val ticket = Any()
        pendingFeatureApply[id] = ticket
        subscription.changed()
        callbackWorker.execute {
            val code = runCatching {
                val current = api.uiSnapshot?.let(me.hyperpods.bridge.backend.ControlUiSnapshotCodec::decode)
                if (control !== api || current?.connected != true || current.sessionId != token.session ||
                    !current.deviceAddress.equals(token.address, true) || current.textValues["model_number"] != token.model)
                    AirPodsResult.ERR_SUPERSEDED
                else if (local) api.setToggle(id, enabled)
                else api.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedBooleanEditCodec.encode(
                    me.hyperpods.bridge.backend.ScopedBooleanEdit(token.address, token.session, id, enabled)))
            }.getOrDefault(AirPodsResult.ERR_PROTOCOL)
            subscription.changed()
            subscription.request()
            mainHandler.post {
                if (pendingFeatureApply[id] !== ticket) return@post
                pendingFeatureApply.remove(id)
                if (control !== api || controlEpoch != epoch || pagePaused || pageSupport != token ||
                    !DeviceSupport.isCurrentEnhanced(token) || subscription.snapshot?.sessionId != token.session) return@post
                if (!FeatureUiInjector.applyFeatureAccepted(code)) {
                    val caseMissing = id == "in_case_tone" && code == AirPodsResult.ERR_CASE_NOT_CONNECTED
                    Toast.makeText(ctx, if (caseMissing) ModuleStrings.resolve(ctx, "inject_case_tone_missing")
                        else UiCopy.failure(ctx, code), if (caseMissing) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
                    runCatching { syncPreferenceStates(screen) }
                } else if (id == "multi_device" && enabled) {
                    Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_multi_device_bt_hint"), Toast.LENGTH_LONG).show()
                }
            }
        }
        return false
    }

    fun releasePage() {
        pageEpoch++
        pageUiSeq++
        pagePaused = true
        nativeNavigator?.let { navigator ->
            runCatching { restoredNavigation = navigator.save() }.onFailure { log("navigation save: $it") }
        }
        withdrawPreferences()
        pageAddress = null; pageSupport = null; pageModel = null
        presentationHistory = null
        removeSupportListener?.invoke(); removeSupportListener = null
        controlEpoch++
        snapshotSubscription?.close()
        snapshotSubscription = null
        // 下面每一步都可能碰到宿主已经半销毁的对象；任何一步抛出都不能让后面的
        // 移除回调、注销推送、解绑服务被跳过（否则页面关了，推送与绑定还活着）。
        runCatching { stopNativeFind() }.onFailure { log("release: stop find: $it") }
        setActiveFragment(null)
        setActiveScreen(null)
        runCatching { closeOpenNative() }.onFailure { log("release: close dialog: $it") }
        mainHandler.removeCallbacksAndMessages(null)
        presentationPending = null
        initializationPending = null
        cancelFirstAttach?.invoke()
        pendingFeatureApply.clear()
        val context = boundContext
        boundContext = null
        unregisterCallbackAsync()
        registeredCallback = null
        if (bound && context != null) runCatching { context.unbindService(connection) }
        connection = newConnection()
        control = null
        bound = false
        rebindAttempts = 0
    }

    private fun ensureService(appContext: Context?) {
        if (appContext == null) return
        if (bound) return
        for (pkg in servicePackages) {
            try {
                val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(pkg, SERVICE_CLASS))
                appContext.startForegroundService(intent)
            } catch (_: Throwable) {
            }
            try {
                val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(pkg, SERVICE_CLASS))
                if (appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                    boundContext = appContext
                    bound = true
                    log("bind $pkg ok")
                    return
                }
            } catch (t: Throwable) {
                log("bind $pkg: $t")
            }
        }
    }

    private var connection: ServiceConnection = newConnection()

    private fun unregisterCallbackAsync() {
        val api = control ?: return
        val callback = registeredCallback ?: return
        callbackWorker.execute { runCatching { api.unregisterCallback(callback) } }
    }

    private fun scheduleRebind(context: Context) {
        if (rebindAttempts >= 2) return
        val expectedPage = pageEpoch
        val expectedConnection = connection
        rebindAttempts++
        mainHandler.postDelayed({
            if (pageEpoch == expectedPage && connection === expectedConnection &&
                pageVisible() && presentationModel() != null && !bound) ensureService(context)
        }, 500L * rebindAttempts)
    }

    private fun newConnection(): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (connection !== this || boundContext == null) return
            controlEpoch++
            snapshotSubscription?.close()
            unregisterCallbackAsync()
            control = IAirPodsControl.Stub.asInterface(service)
            if (control == null) { onNullBinding(name); return }
            rebindAttempts = 0
            val api = control
            var previousIdentity: Pair<Long, String>? = null
            snapshotSubscription = control?.let { api -> snapshotReader.subscribe(api) { snapshot ->
                if (snapshot != null && snapshot.deviceAddress.isNotBlank() &&
                    snapshot.deviceAddress.equals(pageAddress, true) &&
                    snapshot.textValues["model_number"].orEmpty().let { it.isBlank() || it == pageModel }) {
                    // This cache only feeds offline presentation, never authorized() or an editor.
                    val previous = presentationHistory?.takeIf {
                        it.deviceAddress.equals(snapshot.deviceAddress, true)
                    }
                    val fields = snapshot.textValues.toMutableMap()
                    if (!snapshot.connected && previous != null) {
                        for (key in listOf("device_name", "model_number", "model_name", "firmware", "serial"))
                            if (fields[key].isNullOrBlank()) previous.textValues[key]?.let { fields[key] = it }
                        for ((key, value) in previous.textValues)
                            if (key.startsWith("setting_") && key !in fields) fields[key] = value
                    }
                    presentationHistory = snapshot.copy(textValues = fields)
                }
                if (me.hyperpods.bridge.backend.FindWearSafety.callActive(snapshot)) deviceActions.stopFindForCall()
                val identity = snapshot?.let { it.sessionId to it.deviceAddress }
                if (previousIdentity != null && identity != previousIdentity) {
                    controlEpoch++
                    runCatching { stopNativeFind() }
                    if (!headGestureEditor.isOpen) runCatching { closeOpenNative() }
                }
                previousIdentity = identity
                if (originalPreferences == null && presentationModel() != null) {
                    activeFragment?.let { fragment -> findContext(fragment)?.let { ctx ->
                        addPrefsToFunctionSettings(fragment, ctx)
                    } }
                } else {
                    activeScreen?.let { renderPreferenceStates(it) }
                }
            } }?.also { it.setActive(!pagePaused) }
            bound = true
            log("control connected")
            // Subscribe, or the UI never learns that anything changed. This is what makes the
            // model filter work: the model number only arrives with the AACP INFORMATION packet,
            // long after the rows were injected, and `applyModelVisibility` can only run when
            // something tells the screen to re-sync.
            val callback = object : IAirPodsCallback.Stub() {
                    private fun current() = control === api && registeredCallback === this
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
                        if (!current() || activeScreen == null) return
                        // 断连那一拍的清理（作废在途操作、停查找、关弹窗）必须立即做，不能被合并掉。
                        if (!connected) {
                            snapshotSubscription?.invalidate()
                            mainHandler.post {
                            if (!current()) return@post
                            controlEpoch++
                            runCatching { stopNativeFind() }
                            if (!headGestureEditor.isOpen) runCatching { closeOpenNative() }
                            activeScreen?.let { renderPreferenceStates(it) }
                            }
                        }
                        if (connected) snapshotSubscription?.changed()
                        scheduleCoalescedSync()
                    }

                    /**
                     * connect1：三态变化（0 控制在线 / 1 仅系统连接 / 2 真未连接）。
                     * 注入页不需要单独画状态，但 `syncPreferenceStates` 的取值口径依赖它 ——
                     * 至少要让页面跟着重算一次，避免停在「未连接」时的旧摘要。
                     */
                    override fun onLinkState(state: Int) {
                        if (!current() || activeScreen == null) return
                        snapshotSubscription?.changed()
                        scheduleCoalescedSync()
                    }
                }
            registeredCallback = callback
            callbackWorker.execute {
                if (control !== api || registeredCallback !== callback) return@execute
                val result = runCatching { api?.registerCallback(callback) }
                if (control !== api || registeredCallback !== callback) {
                    runCatching { api?.unregisterCallback(callback) }
                    return@execute
                }
                result.exceptionOrNull()?.let { failure -> callbackHandler.post {
                    if (control === api && registeredCallback === callback) {
                        registeredCallback = null
                        log("registerCallback: ${failure.message}")
                    }
                } }
            }
            // Binding is a read-only subscription. Explicit row actions request a connection.
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (connection !== this || boundContext == null) return
            controlEpoch++
            snapshotSubscription?.close()
            snapshotSubscription = null
            val retryContext = boundContext
            unregisterCallbackAsync()
            registeredCallback = null
            runCatching { stopNativeFind() }
            runCatching { closeOpenNative() }
            control = null
            activeScreen?.let { runCatching { syncPreferenceStates(it) } }
            bound = false
            boundContext = null
            // 这条 BIND_AUTO_CREATE 绑定必须真的解掉：只把标志置 false 会把它留在设置进程里
            // （服务被反复拉起），而同一个 ServiceConnection 再 bindService 通常不会再回调
            // onServiceConnected —— control 就永远是 null，所有入口只剩「正在连接…」，
            // 必须离开页面跑一次 releasePage 才能恢复。
            // 用 `this`（本 ServiceConnection 实例）而不是外层的 `connection` 属性：
            // 在这个匿名对象的初始化体里引用那个属性会让 Kotlin 的类型推导成环（编译期报
            // "Type checking has run into a recursive problem"）。二者是同一个注册对象。
            if (retryContext != null) runCatching { retryContext.unbindService(this) }
            connection = newConnection()
            if (retryContext != null) {
                scheduleRebind(retryContext)
            }
        }

        override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)

        override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
    }

    private fun renderPreferenceStates(screen: Any) {
        if (!pageVisible()) return
        if (presentationModel() == null) { withdrawPreferences(); return }
        renderer.syncPreferenceStates(screen)
    }
    private fun syncPreferenceStates(screen: Any) {
        if (!pageVisible()) return
        if (presentationModel() == null) { withdrawPreferences(); return }
        renderer.syncPreferenceStates(screen)
        snapshotSubscription?.request()
    }
    override fun refresh(screen: Any?) { (screen ?: activeScreen)?.let { syncPreferenceStates(it) } }

    override fun showDialog(dialog: HpDialog) {
        closeOpenNative()
        openNative = dialog
        dialog.ownerDismissed = { dismissed -> if (openNative === dismissed) openNative = null }
        dialog.show()
    }

    private fun addPrefsToFunctionSettings(fragment: Any, ctx: Context) {
        if (activeFragment !== fragment || presentationModel() == null) return
        if (originalPreferences == null) runCatching { XposedHelpers.callMethod(fragment, "getPreferenceScreen") }
            .getOrNull()?.let { originalPreferences = PreferenceRestore(it) }
        nativeNavigator?.let { syncPreferenceStates(it.currentScreen); return }
        // build ends by syncing the screen; the renderer refreshes navigation there.
        preferences.build(fragment, ctx)
    }

    internal fun performAction(key: String, ctx: Context, screen: Any) {
        if (key == KEY_HEAD_GESTURES) {
            if (DeviceSupport.isSupported(pageAddress)) headGestureEditor.show(ctx, screen)
            return
        }
        if (!authorized()) return
        if (key.startsWith("unread-feature:") || key.startsWith("unread-toggle:")) {
            showUnreadToggle(key, ctx, screen)
            return
        }
        when (key) {
            KEY_RENAME -> deviceActions.showRenameDialog(ctx, screen)
            KEY_FIND -> deviceActions.showFindAirPods(ctx)
            KEY_FIND_CASE -> deviceActions.showFindCase(ctx)
            KEY_MIC -> audioEditors.showMicModeDialog(ctx, screen)
            KEY_CHIME_VOLUME -> audioEditors.showChimeVolumeDialog(ctx, screen)
            KEY_EQUALIZER -> audioEditors.showEqualizerDialog(ctx, screen)
            KEY_CONTROLS_GESTURES -> openHoldPage(ctx, screen, NativeHoldSidePage.Mode.LEFT)
            KEY_HOLD_RIGHT -> openHoldPage(ctx, screen, NativeHoldSidePage.Mode.RIGHT)
            KEY_STEM_ACTIONS -> gestureEditors.showControlsGesturesHub(ctx, screen)
            KEY_HEAD_GESTURES -> headGestureEditor.show(ctx, screen)
            else -> CHOICE_UI.firstOrNull { "choice:${it.id}" == key }?.let { choiceEditors.showChoiceDialog(ctx, screen, it) }
        }
    }

    /** Unknown switches require an explicit choice; opening a row never guesses or writes a value. */
    private fun showUnreadToggle(key: String, ctx: Context, screen: Any) {
        val api = control ?: return
        val feature = key.takeIf { it.startsWith("unread-feature:") }
            ?.substringAfter(':')?.let { name -> Feature.entries.firstOrNull { it.name == name } }
        val toggle = key.takeIf { it.startsWith("unread-toggle:") }
            ?.substringAfter(':')?.let { id -> BOOL_TOGGLE_UI.firstOrNull { it.id == id } }
        val titleKey = when (feature) {
            Feature.EAR_DETECTION -> "row_ear_detection"
            Feature.CONVERSATION -> "row_conversation"
            Feature.ADAPTIVE_VOLUME -> "row_adaptive_volume"
            Feature.IN_CASE_TONE -> "row_in_case_tone"
            Feature.HEARING_AID -> "row_hearing_aid"
            else -> toggle?.title ?: return
        }
        val guard = nativeEditGuard(ctx, api)
        val labels = arrayOf(ModuleStrings.resolve(ctx, "setting_option_on"),
            ModuleStrings.resolve(ctx, "setting_option_off"))
        val dialog = NativeDialogFactory.HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, titleKey))
            .setSingleChoiceItems(labels, -1) { d, which ->
                d.dismiss()
                if (which !in labels.indices || !guard()) return@setSingleChoiceItems
                if (feature != null) applyFeature(ctx, feature, which == 0)
                else if (toggle != null) applyBoolToggle(ctx, screen, toggle.id, toggle.deviceValue(which == 0))
                refresh(screen)
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        showDialog(dialog)
    }

    internal fun pause() {
        pagePaused = true
        pageUiSeq++
        snapshotSubscription?.setActive(false)
        expireControlWork()
        closeOpenNative()
        mainHandler.removeCallbacksAndMessages(null)
        presentationPending = null
        initializationPending = null
        cancelFirstAttach?.invoke()
    }
    private fun openHoldPage(ctx: Context, screen: Any, mode: NativeHoldSidePage.Mode) {
        val navigator = nativeNavigator
        if (navigator != null) holdSidePage.open(navigator, ctx, mode)
        else gestureEditors.showPressHoldSide(ctx, screen, mode == NativeHoldSidePage.Mode.LEFT)
    }

    private fun stopNativeFind() = deviceActions.stopNativeFind()
    private fun installNavigation(fragment: Any, ctx: Context, screen: Any, plainPrefClass: Class<*>,
        categoryClass: Class<*>?, groups: Map<String, Any?>, grpBase: Int, details: NativeDetailContent) {
        if (categoryClass != null) {
            val navigator = NativePreferenceNavigator(fragment, ctx, screen, plainPrefClass, categoryClass, details = details,
                onScreen = { next -> setActiveScreen(next); syncPreferenceStates(next) },
                onLeave = { stopNativeFind(); closeOpenNative() })
            try {
                nativeNavigator = navigator
                // 2026-10-19 layout2：升级清理 —— 老版本在主页放过一张「更多设置」入口卡（1 行），
                // 现在整卡取消。它按 key 复用不会被新表重新创建，所以要显式摘掉（新装时是空操作）。
                // 必须放在本地图建完卡**之后**再摘，避免影响 ensureGroup 的复用判断。
                preferences.dropLegacyEmptyGroup(screen, KEY_MORE)
                navigator.configure(groups.mapNotNull { (key, value) -> value?.let { key to it } }.toMap(),
                    // 阶段 3：GROUP_TITLES 存资源 key，进导航器前解析成当前语言的文案
                    GROUP_TITLES.mapValues { (_, key) -> key?.let { ModuleStrings.resolve(ctx, it) } },
                    grpBase + 2, PAGE_CONTENTS,
                    NAV_SUMMARY.mapValues { (_, key) -> ModuleStrings.resolve(ctx, key) },
                    NAV_TITLE.mapValues { (_, key) -> ModuleStrings.resolve(ctx, key) }, NAV_DIRECTORY_GROUPS)
                val activity = XposedHelpers.callMethod(fragment, "getActivity") as? android.app.Activity
                if (activity != null) installNavigationHooks(activity)
                navigator.registerPage("hold_true") { openHoldPage(uiCtx(ctx), screen, NativeHoldSidePage.Mode.LEFT) }
                navigator.registerPage("hold_false") { openHoldPage(uiCtx(ctx), screen, NativeHoldSidePage.Mode.RIGHT) }
                navigator.registerPage("mic") { audioEditors.showMicModeDialog(uiCtx(ctx), screen) }
                CHOICE_UI.forEach { item ->
                    navigator.registerPage("choice:${item.id}") { choiceEditors.showChoiceDialog(uiCtx(ctx), screen, item) }
                }
                navigator.restore(restoredNavigation)
                restoredNavigation = null
                return
            } catch (t: Throwable) {
                runCatching { navigator.close() }
                nativeNavigator = null
                log("native navigation unavailable: $t")
            }
        }
        // No navigator on this host: build the ordinary flat preference tree.
        details.expandFlat(screen)
    }
}
