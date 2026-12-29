package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.Configuration
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.CurrentAdaptiveStrength
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.ui.AdaptiveStrengthSource
import me.hyperpods.bridge.ui.AdaptiveStrengthObservation
import me.hyperpods.bridge.ui.IosSegmented
import me.hyperpods.bridge.ui.ListeningRowAppearance
import me.hyperpods.bridge.ui.ListeningRowSource
import me.hyperpods.bridge.ui.ListeningRowState
import me.hyperpods.bridge.ui.ModeStatusBanner
import me.hyperpods.bridge.ui.offSegmentVisible
import me.hyperpods.bridge.ui.offSegmentEnabled

/** Mount the App's complete row, retaining native identity/state hooks for Settings. */
internal class NativeAdaptiveStrength(
    private val control: () -> IAirPodsControl?,
    private val mode: () -> Int?,
    private val session: () -> Pair<Long, String>,
    private val snapshot: () -> ControlUiSnapshot?,
    private val beforeWrite: () -> Unit = {},
    private val afterWrite: () -> Unit = {},
    /** allow_off 三态来自后台快照；null=读不到，按「保持可见」处理。 */
    private val offAllowed: () -> Boolean? = { null },
    private val modePending: () -> Boolean = { false }
) : AdaptiveStrengthSource {
    private var widget: IosSegmented? = null
    private var nativeRow: ViewGroup? = null
    private var wrapper: FrameLayout? = null
    private var originalParams: ViewGroup.LayoutParams? = null
    private var originalVisibility = View.VISIBLE
    private var routingTouch = false
    private val touchLocation = IntArray(2)
    private data class RenderSignature(
        val state: ListeningRowState,
        val strengthValue: Int,
        val capturedAtElapsedMs: Long,
        val session: Pair<Long, String>,
        val night: Boolean,
        val attached: Boolean
    )
    private var lastRenderSignature: RenderSignature? = null

    /** Fast zero-reflection pre-filter for Activity.dispatchTouchEvent scroll hot path. */
    internal fun mayHandleTouch(event: MotionEvent): Boolean {
        val view = widget ?: return false
        if (routingTouch) return true
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return false
        if (!view.isShown || !view.isEnabled) return false
        val location = touchLocation
        view.getLocationOnScreen(location)
        return event.rawX >= location[0] && event.rawX < location[0] + view.width &&
            event.rawY >= location[1] && event.rawY < location[1] + view.height
    }

    override fun active(): Boolean = mode() == NoiseMode.ADAPTIVE && runCatching {
        val state = snapshot() ?: return@runCatching false
        state.connected && strengthValue(state) in 0..100 &&
            Capability.ADAPTIVE_AUDIO in AirPodsModels.of(state.textValues["model_number"].orEmpty()).capabilities
    }.getOrDefault(false)

    private fun strengthValue(state: ControlUiSnapshot?): Int = CurrentAdaptiveStrength.editorValue(state) ?: -1

    override fun value() = strengthValue(snapshot())
    override fun session() = session.invoke()
    override fun observation(): AdaptiveStrengthObservation {
        val state = snapshot()
        return AdaptiveStrengthObservation(strengthValue(state), state?.capturedAtElapsedMs ?: 0L)
    }
    override fun write(value: Int): Int = write(value, session())
    override fun write(value: Int, expectedSession: Pair<Long, String>): Int {
        val target = snapshot() ?: return -1
        if (session() != expectedSession || !active() || !target.connected ||
            target.sessionId <= 0 || target.deviceAddress != expectedSession.second) return -1
        return runCatching {
            val c = control() ?: return@runCatching -1
            // Snapshot availability never authorizes a command. Keep the live target guard.
            if (!c.isConnected || c.connectedDeviceAddress.orEmpty() != target.deviceAddress) return@runCatching -1
            if (Capability.ADAPTIVE_AUDIO !in AirPodsModels.of(c.modelNumber.orEmpty()).capabilities) return@runCatching -1
            if (session() != expectedSession) return@runCatching -1
            beforeWrite()
            try {
                c.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedStrengthEditCodec.encode(
                    me.hyperpods.bridge.backend.ScopedStrengthEdit(target.deviceAddress, target.sessionId, value)))
            } finally { afterWrite() }
        }.getOrDefault(-4)
    }

    /**
     * 挂上 App 那套模式行。**任何异常都不许穿出去**：这里由宿主的布局监听、点击、onResume 等
     * 十几个非 hook 入口叫起，外面没有框架兜底 —— 一次抛出就是设置闪退。
     * 典型触发：更新模块后没重启设置，旧 dex 拿新 APK 的资源表取色/取图（`R.*` 对不上）。
     * 失败时退回宿主原生那一行（调用方 `equalizeWeights` 收到 false 就按原生几何排）。
     */
    fun mount(row: ViewGroup, select: (Int) -> Boolean): Boolean {
        val parentBefore = runCatching { row.parent as? ViewGroup }.getOrNull()
        val indexBefore = runCatching { parentBefore?.indexOfChild(row) ?: -1 }.getOrDefault(-1)
        val paramsBefore = runCatching { row.layoutParams }.getOrNull()
        val visibilityBefore = runCatching { row.visibility }.getOrDefault(View.VISIBLE)
        return try {
            mountUnsafe(row, select)
        } catch (t: Throwable) {
            fail("mount", t)
            runCatching { release() }
            // 换行做到一半（宿主行已摘下、还没挂进 wrapper）时 release() 找不到它：按原位放回。
            runCatching {
                if (row.parent == null && parentBefore != null) {
                    row.visibility = visibilityBefore
                    val at = indexBefore.coerceIn(0, parentBefore.childCount)
                    if (paramsBefore != null) parentBefore.addView(row, at, paramsBefore)
                    else parentBefore.addView(row, at)
                }
            }
            false
        }
    }

    private fun mountUnsafe(row: ViewGroup, select: (Int) -> Boolean): Boolean {
        if (nativeRow === row) { refresh(); return true }
        val parent = row.parent as? ViewGroup ?: return false
        val ctx = moduleContext(row.context) ?: return false
        release()
        val view = IosSegmented.forSettings(ctx)
        // 宿主页面：暂时性状态改为窗口顶部悬浮提示（见 ModeStatusBanner），不占卡片下方版面。
        view.onHostTransientStatus = { text -> ModeStatusBanner.show(view, text) }
        val icons = NativeModeDrawables(row.context, ctx)
        view.useHostAppearance(object : ListeningRowAppearance {
            private fun label(view: View): android.widget.TextView? {
                if (view is android.widget.TextView) return view
                if (view is ViewGroup) for (i in 0 until view.childCount)
                    label(view.getChildAt(i))?.let { return it }
                return null
            }
            private fun cells() = (0 until row.childCount).map { row.getChildAt(it) }
            override fun icon(mode: Int, selected: Boolean) = icons.icon(mode, selected)
            override fun labelColor(selected: Boolean): Int {
                val native = cells().firstOrNull { it.isSelected == selected }?.let { label(it) }
                return native?.currentTextColor ?: if (selected) 0xFF0D84FF.toInt() else 0xFF8C93B0.toInt()
            }
            private val reference get() = cells().firstNotNullOfOrNull { label(it) }
            override val textSize get() = reference?.textSize ?: 13f * ctx.resources.displayMetrics.scaledDensity
            override val typeface get() = reference?.typeface ?: android.graphics.Typeface.DEFAULT
        })
        view.useExternalSource(object : ListeningRowSource {
            override val strength: AdaptiveStrengthSource = this@NativeAdaptiveStrength
            override fun state(): ListeningRowState = currentRowState()
            override fun select(mode: Int): Boolean = select.invoke(mode)
        })
        val frame = FrameLayout(row.context)
        val index = parent.indexOfChild(row)
        originalParams = row.layoutParams
        originalVisibility = row.visibility
        parent.removeView(row)
        parent.addView(frame, index, originalParams)
        frame.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        nativeRow = row
        wrapper = frame
        widget = view
        lastRenderSignature = null
        refresh()
        return true
    }

    private fun currentRowState(): ListeningRowState = runCatching {
        val state = snapshot()
        val connected = state?.connected == true
        val model = AirPodsModels.of(state?.textValues?.get("model_number").orEmpty())
        val caps = model.capabilities
        val allowOff = if (Capability.OFF_MODE_PERMISSION in caps) offAllowed() else true
        ListeningRowState(connected, Capability.LISTENING_MODE in caps,
            Capability.ADAPTIVE_AUDIO in caps, mode() ?: -1,
            strengthUnknown = strengthValue(state) !in 0..100,
            offAvailable = offSegmentVisible(allowOff),
            offActionAllowed = offSegmentEnabled(allowOff), transparency = model.transparency,
            modePending = modePending(),
            modeFailure = me.hyperpods.bridge.ui.ModeOperationFeedback.currentFailure(state))
    }.getOrDefault(ListeningRowState(false, true, true, -1))

    fun owns(view: View) = view === widget

    fun render(selected: Boolean) { refresh() }

    /** 手指正按着强度滑块：设置页这期间保留拖动值和控件几何。 */
    val isDraggingStrength: Boolean get() = widget?.isDraggingStrength == true

    fun refresh() {
        try {
            val row = nativeRow
            if (row != null && row.visibility != View.GONE) row.visibility = View.GONE
            val view = widget
            if (view != null) {
                val rowState = currentRowState()
                val snap = if (rowState.mode == NoiseMode.ADAPTIVE) snapshot() else null
                val signature = RenderSignature(
                    state = rowState,
                    strengthValue = if (rowState.mode == NoiseMode.ADAPTIVE) strengthValue(snap) else -1,
                    capturedAtElapsedMs = if (rowState.mode == NoiseMode.ADAPTIVE) snap?.capturedAtElapsedMs ?: 0L else 0L,
                    session = session(),
                    night = row?.context?.let { NightMode.isNight(it) } ?: false,
                    attached = view.isAttachedToWindow
                )
                if (view.isDraggingStrength || signature != lastRenderSignature) {
                    view.refresh()
                    // During a drag, refresh can return after checking input ownership only.
                    lastRenderSignature = if (view.isDraggingStrength) null else signature
                }
            }
            // 宿主行被藏起来之后，**包着它的 wrapper 也必须一起收起来**：
            // 真机 2026-10-22 观测到断连后原位置留下一条空圆角胶囊 —— 宿主行 GONE 了，
            // 但 wrapper 仍按 originalParams 占位（它自己没有内容可画），于是画出一条空轨。
            // 连通/支持时 wrapper 必须恢复 VISIBLE，否则整条模式行会一直不出现。
            val wanted = if (view?.visibility == View.VISIBLE) View.VISIBLE else View.GONE
            wrapper?.let { if (it.visibility != wanted) it.visibility = wanted }
        } catch (t: Throwable) {
            // 每次服务推送都会走到这里：异常只记一次（同一原因不重复），不让设置进程崩。
            fail("refresh", t)
        }
    }

    /** Some headset plugin parents swallow child touches. Route this row only, not the page. */
    fun routeTouch(event: MotionEvent): Boolean = try {
        routeTouchUnsafe(event)
    } catch (t: Throwable) {
        // 每次触摸都经过这里（Activity.dispatchTouchEvent 的 hook）：失败就把这一下交还宿主。
        routingTouch = false
        fail("routeTouch", t)
        false
    }

    private fun routeTouchUnsafe(event: MotionEvent): Boolean {
        val view = widget ?: return false
        val location = touchLocation
        view.getLocationOnScreen(location)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            routingTouch = view.isShown && view.isEnabled &&
                event.rawX >= location[0] && event.rawX < location[0] + view.width &&
                event.rawY >= location[1] && event.rawY < location[1] + view.height
        }
        if (!routingTouch) return false
        val local = MotionEvent.obtain(event)
        local.offsetLocation(event.rawX - event.x - location[0], event.rawY - event.y - location[1])
        val handled = try { view.dispatchTouchEvent(local) } finally { local.recycle() }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
            routingTouch = false
        // On a vertical gesture, let the host scroll; the editor has already cancelled its drag.
        if (!handled && event.actionMasked == MotionEvent.ACTION_MOVE) routingTouch = false
        return handled
    }

    /** 设置页里那套模式行当前是否挂上并在窗口上（决定失败提示走悬浮横幅还是兜底 Toast）。 */
    /** The hidden vendor row and our replacement must still belong to this page. */
    internal fun mountedFor(row: ViewGroup): Boolean {
        val frame = wrapper ?: return false
        return nativeRow === row && row.parent === frame && row.visibility == View.GONE &&
            widget?.parent === frame && frame.isAttachedToWindow
    }

    internal fun mountedIn(root: View): Boolean {
        val row = nativeRow ?: return false
        return mountedFor(row) && row.rootView === root.rootView
    }

    internal val isMounted: Boolean get() = widget?.isAttachedToWindow == true

    fun cancelInput() {
        routingTouch = false
        try {
            widget?.cancelInput()
        } catch (t: Throwable) {
            fail("cancelInput", t)
        }
    }

    /**
     * 离开页面时还原宿主行。`SettingsInjector.releasePage()` 的第一步就是它：这里一抛，
     * 后面的解绑、移除轮询、`FeatureUiInjector/BatteryUiInjector.releasePage()` 全被跳过，
     * 页面关了 1 秒一拍的电量轮询和两路服务绑定还活着。所以引用在 finally 里**一定**清掉。
     */
    fun release() {
        try {
            cancelInput()
            widget?.isEnabled = false
            val row = nativeRow
            val frame = wrapper
            val parent = frame?.parent as? ViewGroup
            if (row != null && frame != null && parent != null) {
                val index = parent.indexOfChild(frame)
                frame.removeView(row)
                parent.removeView(frame)
                row.visibility = originalVisibility
                parent.addView(row, index, originalParams)
            }
        } catch (t: Throwable) {
            fail("release", t)
        } finally {
            widget = null
            nativeRow = null
            wrapper = null
            originalParams = null
            lastRenderSignature = null
        }
    }

    /** 上一次记下的失败原因：同一原因只记一行（refresh / routeTouch 每次推送、每次触摸都会走）。 */
    private var lastFailure: String? = null

    private fun fail(where: String, t: Throwable) {
        val reason = where + ": " + t.javaClass.simpleName + " " + t.message
        if (reason == lastFailure) return
        lastFailure = reason
        Log.w(TAG, "adaptive strength row $reason", t)
    }

    private companion object {
        const val TAG = "HyperPods/Strength"
    }

    private fun moduleContext(host: Context): Context? {
        for (pkg in listOf(me.hyperpods.bridge.ModuleContract.APPLICATION_ID)) {
            runCatching {
                val base = host.createPackageContext(pkg, 0)
                val config = Configuration(host.resources.configuration)
                config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (NightMode.isNight(host)) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                return base.createConfigurationContext(config)
            }
        }
        return null
    }
}
