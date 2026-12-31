package me.hyperpods.bridge.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.PathInterpolator
import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.view.ViewCompat
import android.content.res.ColorStateList
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.Capability

internal data class ListeningRowState(
    val connected: Boolean, val listening: Boolean, val adaptive: Boolean,
    val mode: Int,
    val strengthUnknown: Boolean = false,
    /** allow_off 三态折算后的「关闭」格是否可用：只有设备**确认不允许**才收起。 */
    val offAvailable: Boolean = true,
    /** Whether selecting Off is authorized; null/unread remains visible but disabled. */
    val offActionAllowed: Boolean = true,
    val transparency: Boolean = true,
    val modePending: Boolean = false,
    val modeFailure: ModeRequestFeedback.Failure? = null
)

/**
 * allow_off 三态：true=允许关闭 / false=设备明确不允许 / null=固件未回报（如 A3049 不回报 0x34）。
 * 默认保留「关闭」格且允许点击；仅在设备**确认不允许（false）**时直接隐藏，不再出现灰色死格。
 */
internal fun offSegmentVisible(allowOff: Boolean?): Boolean = allowOff != false
internal fun offSegmentEnabled(allowOff: Boolean?): Boolean = allowOff != false

/** Host-owned icons and typography; animation and transport stay shared. */
internal interface ListeningRowAppearance {
    fun icon(mode: Int, selected: Boolean): android.graphics.drawable.Drawable?
    fun labelColor(selected: Boolean): Int
    val textSize: Float
    val typeface: android.graphics.Typeface
}

/** Settings supplies its own state/transport; it must not use the App singleton. */
internal interface ListeningRowSource {
    fun state(): ListeningRowState
    fun select(mode: Int): Boolean
    val strength: AdaptiveStrengthSource
}

/**
 * 聆听模式的分段控件（Apple 的"图标在上、文字在下"那一种）。
 *
 * 常态四键；选中自适应时收起关闭，切走恢复。型号能力决定是否保留通透/自适应。
 *
 * App uses the reference capsule (25dp outer / 23dp selected radius), with labels
 * outside the track. Pending selection and adaptive visibility share HpControlBus.
 * Settings mounts this same widget with its own AIDL source.
 */
class IosSegmented private constructor(
    context: Context, attrs: AttributeSet?, defStyleAttr: Int, forSettings: Boolean
) : LinearLayout(context, attrs, defStyleAttr), HpControlBus.Client {

    @JvmOverloads
    constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
        this(context, attrs, defStyleAttr, false)

    private class Segment(
        val mode: Int,
        val iconRes: Int,
        val labelRes: Int,
        val container: View,
        val icon: ImageView,
        val label: TextView,
        val strength: IosAdaptiveStrengthControl?,
        var lastIconSelected: Boolean? = null,
        var lastIconUiMode: Int = 0,
        var lastStateDesc: CharSequence? = null,
        var hasStateDesc: Boolean = false
    )

    private val segments = ArrayList<Segment>(4)
    private val appAppearance = !forSettings
    private val segmentModes = ArrayList<Int>(4)

    private var includeOff = true
    private var offActionAllowed = true

    /** 底槽里有没有「自适应」那一格（由型号是否支持 ADAPTIVE_AUDIO 决定）。 */
    private var includeAdaptive = false
    private var includeTransparency = true
    private var strengthUnknown = false
    private var modePending = false
    private var modeFailure: ModeRequestFeedback.Failure? = null

    private val tintSelected = ContextCompat.getColor(context, R.color.hp_segment_selected_tint)
    private val tintUnselected = ContextCompat.getColor(context, R.color.hp_segment_unselected_tint)

    /** 图标那一行（带底槽背景）。标签在它下面、**不进底槽** —— 官方主页截图就是这样。 */
    private val iconRow = AnimatedCellRow(context)

    /** The ordinary horizontal layout keeps labels immediately below their icons. */
    private val labelRow = AnimatedCellRow(context)
    private val selection = View(context).apply {
        if (!forSettings) setBackgroundResource(R.drawable.hp_ios_segment_item_selected)
    }
    private var externalSource: ListeningRowSource? = null
    private var hostAppearance: ListeningRowAppearance? = null
    private var stackedLayout = false
    private var layoutAnimation: ValueAnimator? = null
    internal var previewTransitionDurationMs: Long? = null
    internal var previewTransitionInterpolator: android.animation.TimeInterpolator? = null
    private val resumeAfterDrag = Runnable {
        if (isAttachedToWindow && !isDraggingStrength) {
            syncFromState()
            layoutAnimation?.resume()
        }
    }
    private var displayedWidths = emptyList<Float>()
    private var selectionCenter = 0f
    private var adaptiveFraction = 0f
    private var geometryWidth = 0
    private var renderedMode = -1
    private var renderedEnabled = false
    private val modeStatus = TextView(context, null, 0, R.style.HpText_SectionFooter).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private var activeMode = -1

    /**
     * 宿主页面（设置页）的暂时性状态回调：文字改为顶部悬浮提示，不再显示行内页脚。
     * App 页面不设置它，保持原来的行内页脚。
     */
    internal var onHostTransientStatus: ((String) -> Unit)? = null
    private var lastHostStatus: String? = null
    private var lastAppStatus: String? = null

    init {
        orientation = VERTICAL
        // The lifted thumb may overhang its cell by a few pixels, not the row/card.
        clipChildren = false
        iconRow.clipChildren = false
        iconRow.clipToPadding = false
        if (!forSettings) iconRow.setBackgroundResource(R.drawable.hp_ios_segment_track)
        val pad = resources.getDimensionPixelSize(R.dimen.hp_segment_padding)
        iconRow.setPadding(pad, pad, pad, pad)
        iconRow.layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT,
            resources.getDimensionPixelSize(R.dimen.hp_segment_icon_row)
        )
        addView(iconRow)

        labelRow.setPadding(pad, 0, pad, 0)
        // Labels wrap to their measured height, including large text on narrow screens.
        labelRow.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = resources.getDimensionPixelSize(R.dimen.hp_segment_label_gap)
        }
        labelRow.minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_segment_label_row)
        addView(labelRow)
        addView(modeStatus, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = resources.getDimensionPixelSize(R.dimen.hp_segment_label_gap)
        })

        // The Settings row needs its host style and live source before creating cells.
        if (!forSettings) rebuildSegments(withOff = true, withAdaptive = true)
    }

    /**
     * 按型号能力重建底槽：固定顺序是 关闭 → 通透模式 → [自适应?] → 降噪。
     * 哪几格由纯策略 [noiseSegmentModes] 决定（可单测），这里只负责把它们画出来。
     * ⚠️ 下面四个 `addSegment(...)` 的字面调用形式被 AppUiResourceTest 的顺序守卫钉住，别改成循环。
     */
    private fun rebuildSegments(withOff: Boolean, withAdaptive: Boolean, withTransparency: Boolean = true) {
        layoutAnimation?.cancel()
        setStackedLayout(false)
        iconRow.removeAllViews()
        labelRow.removeAllViews()
        segments.clear()
        segmentModes.clear()
        iconRow.addView(selection, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT))
        displayedWidths = emptyList()
        geometryWidth = 0
        val modes = noiseSegmentModes(withOff, withAdaptive, withTransparency)
        if (NoiseMode.OFF in modes) addSegment(NoiseMode.OFF, R.drawable.ic_mode_off, R.string.mode_off)
        if (NoiseMode.TRANSPARENCY in modes) addSegment(NoiseMode.TRANSPARENCY, R.drawable.hp_ios_mode_transparency, R.string.mode_transparency)
        if (NoiseMode.ADAPTIVE in modes) addSegment(NoiseMode.ADAPTIVE, R.drawable.hp_ios_mode_adaptive, R.string.mode_adaptive)
        if (NoiseMode.NOISE_CANCELLATION in modes) addSegment(NoiseMode.NOISE_CANCELLATION, R.drawable.hp_ios_mode_anc, R.string.mode_anc)
        includeOff = withOff
        includeAdaptive = withAdaptive
        includeTransparency = withTransparency
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun addSegment(mode: Int, iconRes: Int, labelRes: Int) {
        val iconSize = resources.getDimensionPixelSize(R.dimen.hp_segment_icon)
        val icon = ImageView(context).apply {
            if (hostAppearance == null) setImageResource(iconRes)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val strength = if (mode == NoiseMode.ADAPTIVE) IosAdaptiveStrengthControl(context, externalSource?.strength ?: AppAdaptiveStrengthSource) else null
        strength?.onDraggingChanged = { dragging ->
            removeCallbacks(resumeAfterDrag)
            if (dragging) layoutAnimation?.pause()
            else if (isAttachedToWindow) post(resumeAfterDrag)
        }
        // Transparent targets sit over one shared moving selection pill.
        val cell = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(labelRes)
            layoutParams = FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT)
            addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
            strength?.let {
                it.visibility = View.GONE
                addView(it, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            setOnClickListener { select(mode) }
            // Instant pointer-down scale feedback without delaying click commitment.
            setOnTouchListener { v, ev ->
                if (v.isEnabled && android.animation.ValueAnimator.areAnimatorsEnabled() && !isDraggingStrength) {
                    when (ev.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            icon.animate().cancel()
                            icon.animate().scaleX(PRESS_SCALE).scaleY(PRESS_SCALE)
                                .setDuration(PRESS_IN_MS).setInterpolator(PRESS_EASE).start()
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                            icon.animate().cancel()
                            icon.animate().scaleX(1f).scaleY(1f)
                                .setDuration(PRESS_OUT_MS).setInterpolator(PRESS_EASE).start()
                        }
                    }
                }
                false
            }
        }
        // Keep the full mode name readable when system text size needs more than two lines.
        val label = TextView(context, null, 0, R.style.HpText_Footnote).apply {
            setText(labelRes)
            gravity = Gravity.CENTER
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_FULL
            setTextColor(ContextCompat.getColor(context, R.color.hp_label))
            layoutParams = FrameLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT)
            isClickable = true
            setOnClickListener { select(mode) }
            // Explicitly opt out of SDK 26+ AUTO focusability without losing touch clicks.
            isFocusable = false
            // 读屏只认**一格一个焦点**：标签也挂在另一个父节点上、且可点，不屏蔽的话
            // 四段控件会变成 8 个焦点、同名播两遍（点击交给上面的格）。
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        iconRow.addView(cell)
        labelRow.addView(label)
        hostAppearance?.let { appearance ->
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, appearance.textSize)
            label.typeface = appearance.typeface
            icon.layoutParams = (icon.layoutParams as FrameLayout.LayoutParams).apply {
                width = (48 * resources.displayMetrics.density).toInt()
                height = width
            }
            strength?.useHostGlyph()
        }
        segments.add(Segment(mode, iconRes, labelRes, cell, icon, label, strength))
        segmentModes.add(mode)
    }

    private fun select(mode: Int) {
        // 断连 / 型号不支持时不响应（整条控件的可点态由 applyEnabled 控制，这里再兜一道）。
        if (!isEnabled || (mode == NoiseMode.OFF && (!includeOff || !offActionAllowed))) return
        externalSource?.let {
            if (it.select(mode)) performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
            syncFromState()
            return
        }
        val result = HpControlBus.selectNoiseMode(mode)
        if (result != me.hyperpods.bridge.AirPodsResult.OK) {
            syncFromState()
            android.widget.Toast.makeText(
                context, context.getString(
                    if (result == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                        R.string.scoped_control_service_unsupported else R.string.toast_set_failed,
                    result), android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (externalSource == null) HpControlBus.register(this)
        syncFromState()
    }

    override fun onDetachedFromWindow() {
        ModeStatusBanner.clear(this)
        lastHostStatus = null
        lastAppStatus = null
        removeCallbacks(resumeAfterDrag)
        layoutAnimation?.cancel()
        if (externalSource == null) HpControlBus.unregister(this)
        super.onDetachedFromWindow()
    }

    override fun onHpStateChanged() = syncFromState()

    internal fun useHostAppearance(appearance: ListeningRowAppearance) {
        check(!isAttachedToWindow)
        hostAppearance = appearance
        // Settings has individual native discs, never the App's cross-cell capsule.
        iconRow.background = null
        selection.visibility = View.GONE
        if (segments.isNotEmpty()) rebuildSegments(includeOff, includeAdaptive, includeTransparency)
    }

    internal fun useExternalSource(source: ListeningRowSource) {
        check(!isAttachedToWindow)
        externalSource = source
        val initial = source.state()
        rebuildSegments(withOff = initial.offAvailable, withAdaptive = initial.adaptive,
            withTransparency = initial.transparency)
        syncFromState()
    }

    internal fun refresh() = syncFromState()

    internal fun cancelInput() {
        segments.forEach { it.strength?.cancelInput() }
    }

    /** 自适应强度滑块是否正被手指按住（设置页据此跳过跨进程状态刷新）。 */
    internal val isDraggingStrength: Boolean
        get() = segments.any { it.strength?.isDragging == true }

    private fun syncFromState() {
        // 拖动期间保留手指下的值与几何，不让异步设备报告重排控件。
        // Settings 的 externalSource 现在只读本地不可变快照，不再逐项跨进程取值。
        if (isDraggingStrength) {
            // A real disconnect/target change still revokes input while ordinary
            // strength readback leaves the finger's geometry and value alone.
            segments.forEach { it.strength?.takeIf { editor -> editor.isDragging }?.sync() }
            if (isDraggingStrength) return
        }
        val strength = if (externalSource == null) HpControlBus.displayedAdaptiveStrength() else null
        val state = externalSource?.state() ?: run {
            val requiresOffPermission = HpControlBus.supportsCapability(Capability.OFF_MODE_PERMISSION.name)
            val allowOff = if (requiresOffPermission) HpControlBus.allowOffOrNull() else true
            ListeningRowState(
                HpControlBus.isConnected,
                HpControlBus.supportsCapability(Capability.LISTENING_MODE.name),
                HpControlBus.supportsCapability(Capability.ADAPTIVE_AUDIO.name),
                HpControlBus.displayedNoiseMode() ?: -1,
                strength?.phase == AdaptiveStrengthFeedback.Phase.UNKNOWN,
                offAvailable = offSegmentVisible(allowOff),
                offActionAllowed = offSegmentEnabled(allowOff),
                transparency = HpControlBus.displayedTransparency(),
                modePending = HpControlBus.displayedNoiseModePending(),
                modeFailure = HpControlBus.displayedNoiseModeFailure()
            )
        }
        val showOff = state.offAvailable
        offActionAllowed = state.offActionAllowed
        val adaptiveOk = state.adaptive
        if (showOff != includeOff || adaptiveOk != includeAdaptive || state.transparency != includeTransparency) {
            rebuildSegments(withOff = showOff, withAdaptive = adaptiveOk, withTransparency = state.transparency)
        }

        // 整条控件只在「耳机连着 + 型号支持聆听模式」时出现且可点。型号压根没有 ANC 时，留一条
        // 点不动的分段控件没有意义 —— 收起（外层 padding 容器的收拢由父代理的「空组」负责）。
        val listeningOk = state.listening
        visibility = if (listeningOk) View.VISIBLE else View.GONE
        applyEnabled(state.connected && listeningOk)
        applyVisual(state.mode, state.strengthUnknown, state.modePending, state.modeFailure,
            strength?.phase == AdaptiveStrengthFeedback.Phase.EDITOR)
        recomputeContainingCard()
    }

    /** 整条控件可点与否：连子格一起关 —— LinearLayout 的 isEnabled=false 挡不住子 View 的点击。 */
    private fun applyEnabled(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else DISABLED_ALPHA
        for (s in segments) {
            val canSelect = enabled && (s.mode != NoiseMode.OFF || offActionAllowed)
            s.container.isEnabled = canSelect
            s.label.isEnabled = canSelect
            s.container.isClickable = canSelect
            s.strength?.isEnabled = canSelect
            s.label.isClickable = canSelect
            s.container.alpha = if (enabled && !canSelect) DISABLED_ALPHA else 1f
            s.label.alpha = s.container.alpha
        }
    }

    private fun applyVisual(activeMode: Int, strengthUnknown: Boolean, modePending: Boolean,
        modeFailure: ModeRequestFeedback.Failure?, editorOnly: Boolean) {
        this.activeMode = activeMode
        this.strengthUnknown = strengthUnknown
        this.modePending = modePending
        this.modeFailure = modeFailure
        val status = when {
            modePending && activeMode in 0..3 -> context.getString(R.string.notification_card_pending,
                context.getString(me.hyperpods.bridge.widget.ModeVisuals.labelRes(activeMode)))
            modeFailure == ModeRequestFeedback.Failure.UNCONFIRMED ->
                context.getString(R.string.mode_change_unconfirmed)
            modeFailure == ModeRequestFeedback.Failure.SEND_FAILED ->
                context.getString(R.string.mode_change_send_failed)
            activeMode == NoiseMode.ADAPTIVE && (strengthUnknown || editorOnly) ->
                context.getString(R.string.adaptive_strength_unknown)
            else -> null
        }
        // Native controls keep their ordinary selection, without a transient footer
        // or pending appearance. Keep the full state for accessibility/errors.
        //
        // 2026-11-13：模式行下面不再有任何常驻小字。
        // - 宿主页面的暂时性提示（未确认/发送失败/强度未知）→ 顶部悬浮横幅；
        // - App 页面同样走顶部横幅；「正在切换…」这种一闪而过的状态也不再写文字
        //   （选中态动画本身就是反馈）。读屏仍从 stateDescription 拿到完整状态。
        val hostSurface = hostAppearance != null
        val stickyStatus = status?.takeUnless { modePending }
        modeStatus.visibility = View.GONE
        if (hostSurface) {
            val transient = status?.takeUnless { modePending }
            if (transient == null || !isAttachedToWindow) {
                ModeStatusBanner.clear(this)
                lastHostStatus = null
            } else if (transient != lastHostStatus) {
                onHostTransientStatus?.let { callback ->
                    callback(transient)
                    lastHostStatus = transient
                }
            }
        } else {
            if (stickyStatus == null || !isAttachedToWindow) {
                ModeStatusBanner.clear(this)
                lastAppStatus = null
            } else if (stickyStatus != lastAppStatus) {
                ModeStatusBanner.show(this, stickyStatus)
                lastAppStatus = stickyStatus
            }
        }
        placeStatusParent()
        val uiModeNight = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        for (s in segments) {
            val selected = s.mode == activeMode
            if (s.container.isSelected != selected) s.container.isSelected = selected
            val offUnavailable = s.mode == NoiseMode.OFF && !offActionAllowed
            val nextDesc = when {
                offUnavailable -> context.getString(R.string.off_mode_permission_unread)
                selected && (modePending || modeFailure != null || strengthUnknown) -> status
                else -> null
            }
            if (!s.hasStateDesc || s.lastStateDesc != nextDesc) {
                ViewCompat.setStateDescription(s.container, nextDesc)
                s.lastStateDesc = nextDesc
                s.hasStateDesc = true
            }
            if (s.container.elevation != 0f) s.container.elevation = 0f
            val nextColor = labelColor(selected)
            if (s.label.currentTextColor != nextColor) s.label.setTextColor(nextColor)
            if (appAppearance && hostAppearance == null) s.label.typeface = android.graphics.Typeface.create(
                if (selected) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
            // 图标沿用选中配色；窄布局的标签由 labelColor 匹配胶囊前景色。
            val tint = if (selected) tintSelected else tintUnselected
            val appearance = hostAppearance
            if (s.lastIconSelected != selected || s.lastIconUiMode != uiModeNight) {
                if (appearance == null) ImageViewCompat.setImageTintList(s.icon, ColorStateList.valueOf(tint))
                else {
                    ImageViewCompat.setImageTintList(s.icon, null)
                    // A missing asset must clear the previous selection image as well.
                    s.icon.setImageDrawable(appearance.icon(s.mode, selected))
                }
                s.lastIconSelected = selected
                s.lastIconUiMode = uiModeNight
            }
            s.strength?.let {
                androidx.core.view.ViewCompat.setStateDescription(it,
                    status.takeIf { selected })
                s.container.isFocusable = !selected || !isEnabled || strengthUnknown
                s.container.importantForAccessibility = if (selected && isEnabled && !strengthUnknown)
                    IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_AUTO
                it.sync()
            }
        }
        // 拖自适应强度时不要重排/重跑宽度动画（上面已整体跳过状态刷新，这里只是兜底）。
        if (segments.none { it.strength?.isDragging == true }) {
            updateWidths()
            placeSegments()
        }
    }

    private fun labelColor(selected: Boolean): Int = hostAppearance?.labelColor(selected)
        ?: if (appAppearance && selected) ContextCompat.getColor(context, R.color.hp_action_text)
        else if (selected && stackedLayout) tintSelected
        else ContextCompat.getColor(context, if (selected) R.color.hp_label else R.color.hp_label2)

    private fun revealedStrengthFraction(fraction: Float): Float {
        if (hostAppearance == null || fraction <= 0f) return fraction
        val start = HOST_STRENGTH_REVEAL_START
        val progress = ((fraction - start) / (1f - start)).coerceIn(0f, 1f)
        return progress * progress * (3f - 2f * progress)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Assign widths before LinearLayout measures its children. onSizeChanged runs
        // after measurement, leaving the first adaptive frame at equal cell widths.
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            // 测量过程中只更新宽度账本，不能再往下发 requestLayout。
            measuringLayout = true
            try {
                updateWidths(MeasureSpec.getSize(widthMeasureSpec))
            } finally {
                measuringLayout = false
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /** 正在本行 onMeasure 里；此时应用宽度不能触发 requestLayout。 */
    private var measuringLayout = false

    private fun updateWidths(totalWidth: Int = width) {
        if (isDraggingStrength) return
        val available = totalWidth - paddingLeft - paddingRight - iconRow.paddingLeft - iconRow.paddingRight
        if (available <= 0 || segments.isEmpty()) return
        setStackedLayout(needsStackedLayout(available))
        if (stackedLayout) {
            layoutAnimation?.cancel()
            geometryWidth = available
            renderedMode = activeMode
            renderedEnabled = isEnabled
            placeStackedSegments()
            return
        }
        val modes = segmentModes
        val target = AppleModeGeometry.widths(available.toFloat(), modes, activeMode)
        val center = AppleModeGeometry.selectedCenter(target, modes, activeMode)
        val fraction = if (activeMode == NoiseMode.ADAPTIVE && isEnabled) 1f else 0f
        if (geometryWidth == available && renderedMode == activeMode && renderedEnabled == isEnabled && target == displayedWidths) return
        if (geometryWidth == available && renderedMode == activeMode && renderedEnabled == isEnabled && layoutAnimation?.isRunning == true) return
        layoutAnimation?.cancel()
        val animate = isLaidOut && geometryWidth == available &&
            displayedWidths.size == target.size &&
            (previewTransitionDurationMs != null || ValueAnimator.areAnimatorsEnabled())
        geometryWidth = available
        renderedMode = activeMode
        renderedEnabled = isEnabled
        if (!animate) {
            displayedWidths = target
            selectionCenter = center
            adaptiveFraction = fraction
            placeSegments()
            return
        }
        val from = displayedWidths.toList()
        val fromCenter = selectionCenter
        val fromFraction = adaptiveFraction
        layoutAnimation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            previewTransitionDurationMs?.let { duration = it }
            previewTransitionInterpolator?.let { interpolator = it }
            addUpdateListener {
                val t = it.animatedValue as Float
                displayedWidths = AppleModeGeometry.interpolate(from, target, t)
                selectionCenter = fromCenter + (center - fromCenter) * t
                adaptiveFraction = (fromFraction + (fraction - fromFraction) * t).coerceIn(0f, 1f)
                placeSegments()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    displayedWidths = target
                    selectionCenter = center
                    adaptiveFraction = fraction
                    placeSegments()
                }
            })
            start()
        }
    }

    private fun placeSegments() {
        if (stackedLayout) { placeStackedSegments(); return }
        if (displayedWidths.size != segments.size) return
        val thumbWidth = AppleModeGeometry.thumbWidth(geometryWidth.toFloat(), resources.displayMetrics.density)
        val animating = layoutAnimation?.isRunning == true
        // 逐格宽度写进行级账本：动画帧只在本行内重排，不再每帧把 requestLayout 传给宿主。
        val cellWidths = IntArray(segments.size + 1)
        cellWidths[0] = thumbWidth.toInt().coerceAtLeast(0)
        var left = 0f
        segments.forEachIndexed { index, segment ->
            val cellWidth = displayedWidths[index].coerceAtLeast(0f)
            val hidden = cellWidth < 1f
            setLabelLineMode(segment.label, stacked = false)
            cellWidths[index + 1] = cellWidth.toInt()
            // 标签的横向位置由 placeNativeLabels 统一给；这里只给图标格，避免 120Hz 动画帧内反复分配列表。
            val cellVis = if (hidden) View.INVISIBLE else View.VISIBLE
            segment.container.translationX = left
            segment.container.visibility = cellVis
            if (hostAppearance == null) segment.label.translationX = left
            segment.label.visibility = cellVis
            if (segment.mode == NoiseMode.OFF) {
                val normal = geometryWidth / segments.size.toFloat()
                val unavailableUnselectedOff = !offActionAllowed && segment.mode != activeMode
                segment.container.alpha = (cellWidth / normal).coerceIn(0f, 1f) *
                    if (unavailableUnselectedOff) DISABLED_ALPHA else 1f
                segment.label.alpha = segment.container.alpha
                // Disable the shrinking target immediately, including accessibility clicks.
                val available = isEnabled && activeMode != NoiseMode.ADAPTIVE && offActionAllowed
                for (view in listOf(segment.container, segment.label)) {
                    // 手指正按在这个格子上时**不改可点态**：动画第一帧 activeMode 就已经是新值，
                    // 把正在按住的 View 置成 DISABLED 会让 UP 被 View.onTouchEvent 直接丢掉
                    // （不 performClick）—— 用户感觉"点了关闭没反应"。抬手后的下一帧会补上。
                    if (view.isPressed) continue
                    view.isEnabled = available
                    view.isClickable = available
                    view.isFocusable = (available || !offActionAllowed) && view === segment.container
                    view.importantForAccessibility = when {
                        view === segment.label -> IMPORTANT_FOR_ACCESSIBILITY_NO
                        available -> IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        view === segment.container && !offActionAllowed -> IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        else -> IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    }
                }
            }
            segment.strength?.let { editor ->
                // An unknown snapshot must not expose the gesture's clamped placeholder as 0%.
                // Keep the adaptive icon + existing unread label until a real value arrives.
                val fraction = if (strengthUnknown) 0f else adaptiveFraction
                val reveal = revealedStrengthFraction(fraction)
                editor.visibility = if (reveal > 0f) View.VISIBLE else View.GONE
                editor.isEnabled = !strengthUnknown && isEnabled && activeMode == NoiseMode.ADAPTIVE
                editor.importantForAccessibility = if (editor.isEnabled) IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    else IMPORTANT_FOR_ACCESSIBILITY_NO
                segment.icon.visibility = if (reveal >= 1f) View.GONE else View.VISIBLE
                segment.icon.alpha = 1f - reveal
                editor.fixedThumbWidth = thumbWidth
                editor.alpha = reveal
            }
            left += cellWidth
        }
        // 标签行与图标行共用同一份宽度账本：设置页（host 外观）与 App 首页走同一条路径。
        placeNativeLabels(animating)
        applyRowWidths(cellWidths, animating)
        selection.translationX = selectionCenter - thumbWidth / 2
        val selectionVisible = AppleModeGeometry.hasVisibleSelection(segmentModes, activeMode)
        val editorFraction = if (strengthUnknown) 0f else adaptiveFraction
        selection.alpha = if (activeMode < 0 || !selectionVisible) 0f else 1f - editorFraction
    }

    /** 把一行的宽度账本交给行控件：动画中就地重排，其它时候最多一次 requestLayout。 */
    private fun applyRowWidths(widths: IntArray, animating: Boolean) {
        when {
            measuringLayout -> iconRow.applyCellWidthsForMeasure(widths)
            animating -> iconRow.setCellWidthsNow(widths)
            else -> iconRow.setCellWidths(widths)
        }
    }

    /** Keep whole words readable in both states, avoiding mode-dependent layout changes. */
    private fun needsStackedLayout(available: Int): Boolean {
        val modes = segments.map { it.mode }
        val states = if (includeAdaptive) listOf(-1, NoiseMode.ADAPTIVE) else listOf(-1)
        return states.any { mode ->
            val widths = AppleModeGeometry.widths(available.toFloat(), modes, mode)
            segments.indices.any { index ->
                widths[index] > 0f && labelMinimumWidth(segments[index].label) > widths[index]
            }
        }
    }

    // Horizontal cells are single-line. Measuring only the longest word clips CJK and multiword labels.
    private fun labelMinimumWidth(label: TextView): Int =
        kotlin.math.ceil(android.text.Layout.getDesiredWidth(label.text, label.paint)).toInt() +
            label.compoundPaddingLeft + label.compoundPaddingRight + 1

    /** Narrow layouts keep each complete label inside its actual mode target. */
    private fun setStackedLayout(stacked: Boolean) {
        if (stackedLayout == stacked) return
        layoutAnimation?.cancel()
        stackedLayout = stacked
        displayedWidths = emptyList()
        geometryWidth = 0
        // 纵向堆叠由逐格 layoutParams 表达；回到横向时继续用行内宽度账本。
        iconRow.clearCellWidths()
        labelRow.clearCellWidths()
        labelRow.visibility = if (stacked) View.GONE else View.VISIBLE
        iconRow.layoutParams = (iconRow.layoutParams as LayoutParams).apply {
            height = if (stacked) LayoutParams.WRAP_CONTENT else
                resources.getDimensionPixelSize(R.dimen.hp_segment_icon_row)
        }
        if (!stacked) {
            selection.layoutParams = FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT)
            selection.translationY = 0f
        }
        for (segment in segments) {
            (segment.label.parent as? ViewGroup)?.removeView(segment.label)
            val parent = if (stacked) segment.container as FrameLayout else labelRow
            parent.addView(segment.label, FrameLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT))
            segment.label.gravity = if (stacked) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
            segment.label.setTextColor(labelColor(segment.mode == activeMode))
            segment.label.translationX = 0f
            segment.label.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            segment.label.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            segment.container.translationX = 0f
            segment.container.layoutParams = FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT)
            if (!stacked) {
                val iconSize = if (hostAppearance != null) (48 * resources.displayMetrics.density).toInt()
                    else resources.getDimensionPixelSize(R.dimen.hp_segment_icon)
                segment.icon.layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                segment.strength?.layoutParams = FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }
        }
        placeStatusParent()
    }

    private fun placeStatusParent() {
        val statusParent = if (stackedLayout && !modePending && modeFailure == null) {
            (segments.firstOrNull { it.mode == NoiseMode.ADAPTIVE }?.container as? ViewGroup) ?: this
        } else this
        if (modeStatus.parent !== statusParent) {
            (modeStatus.parent as? ViewGroup)?.removeView(modeStatus)
            val params = if (statusParent === this)
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = resources.getDimensionPixelSize(R.dimen.hp_segment_label_gap)
                }
            else FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            statusParent.addView(modeStatus, params)
        }
    }

    private fun placeStackedSegments() {
        if (geometryWidth <= 0) return
        val density = resources.displayMetrics.density
        val iconSize = (48 * density).toInt()
        val glyphSize = if (hostAppearance != null) iconSize
            else resources.getDimensionPixelSize(R.dimen.hp_segment_icon)
        val gap = (12 * density).toInt()
        val labelLeft = iconSize + gap
        val labelWidth = (geometryWidth - labelLeft).coerceAtLeast(1)
        var top = 0
        selection.alpha = 0f
        for (segment in segments) {
            val hidden = segment.mode == NoiseMode.OFF && activeMode == NoiseMode.ADAPTIVE
            val label = segment.label
            setLabelLineMode(label, stacked = true)
            label.visibility = if (hidden) View.GONE else View.VISIBLE
            label.measure(MeasureSpec.makeMeasureSpec(labelWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val headerHeight = maxOf(iconSize, label.measuredHeight)
            val showEditor = segment.mode == NoiseMode.ADAPTIVE && activeMode == NoiseMode.ADAPTIVE &&
                isEnabled && !strengthUnknown
            val showStatus = modeStatus.parent === segment.container && modeStatus.visibility == View.VISIBLE
            if (showStatus) {
                val statusParams = modeStatus.layoutParams as FrameLayout.LayoutParams
                val statusTop = headerHeight + gap
                if (statusParams.width != geometryWidth || statusParams.topMargin != statusTop) {
                    statusParams.width = geometryWidth
                    statusParams.topMargin = statusTop
                    modeStatus.layoutParams = statusParams
                }
                modeStatus.measure(MeasureSpec.makeMeasureSpec(geometryWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            }
            val detailHeight = if (showEditor) iconSize else if (showStatus) modeStatus.measuredHeight else 0
            val cellHeight = if (hidden) 0 else headerHeight + if (detailHeight > 0) gap + detailHeight else 0
            if (!hidden && segment.mode == activeMode && hostAppearance == null) {
                val selectedParams = selection.layoutParams as FrameLayout.LayoutParams
                if (selectedParams.width != geometryWidth || selectedParams.height != headerHeight) {
                    selectedParams.width = geometryWidth
                    selectedParams.height = headerHeight
                    selection.layoutParams = selectedParams
                }
                selection.translationX = 0f
                selection.translationY = top.toFloat()
                selection.alpha = 1f
            }
            val cell = segment.container
            val cellParams = cell.layoutParams as FrameLayout.LayoutParams
            val cellWidth = if (hidden) 0 else geometryWidth
            if (cellParams.width != cellWidth || cellParams.height != cellHeight || cellParams.topMargin != top) {
                cellParams.width = cellWidth
                cellParams.height = cellHeight
                cellParams.topMargin = top
                cell.layoutParams = cellParams
            }
            cell.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            val locked = segment.mode == NoiseMode.OFF && !offActionAllowed
            val selectable = isEnabled && !hidden && !locked
            cell.alpha = if (locked && isEnabled && segment.mode != activeMode) DISABLED_ALPHA else 1f
            label.alpha = 1f
            if (!cell.isPressed || locked) {
                cell.isEnabled = selectable
                cell.isClickable = selectable
                label.isEnabled = selectable
                label.isClickable = selectable
            }
            cell.isFocusable = isEnabled && !hidden && !showEditor
            cell.importantForAccessibility = if (hidden) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                else if (showEditor) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_AUTO
            val labelParams = label.layoutParams as FrameLayout.LayoutParams
            val labelTop = (headerHeight - label.measuredHeight) / 2
            if (labelParams.width != labelWidth || labelParams.leftMargin != labelLeft || labelParams.topMargin != labelTop) {
                labelParams.width = labelWidth
                labelParams.leftMargin = labelLeft
                labelParams.topMargin = labelTop
                label.layoutParams = labelParams
            }
            val iconParams = segment.icon.layoutParams as FrameLayout.LayoutParams
            val iconTop = (headerHeight - glyphSize) / 2
            val iconLeft = (iconSize - glyphSize) / 2
            if (iconParams.gravity != (Gravity.TOP or Gravity.LEFT) || iconParams.topMargin != iconTop ||
                iconParams.leftMargin != iconLeft || iconParams.width != glyphSize || iconParams.height != glyphSize) {
                iconParams.gravity = Gravity.TOP or Gravity.LEFT
                iconParams.topMargin = iconTop
                iconParams.leftMargin = iconLeft
                iconParams.width = glyphSize
                iconParams.height = glyphSize
                segment.icon.layoutParams = iconParams
            }
            segment.icon.visibility = View.VISIBLE
            segment.icon.alpha = 1f
            segment.strength?.let { editor ->
                val editorParams = editor.layoutParams as FrameLayout.LayoutParams
                val editorTop = headerHeight + gap
                if (editorParams.width != geometryWidth || editorParams.height != iconSize || editorParams.topMargin != editorTop) {
                    editorParams.width = geometryWidth
                    editorParams.height = iconSize
                    editorParams.topMargin = editorTop
                    editor.layoutParams = editorParams
                }
                editor.visibility = if (showEditor) View.VISIBLE else View.GONE
                editor.isEnabled = showEditor
                editor.importantForAccessibility = if (showEditor) IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    else IMPORTANT_FOR_ACCESSIBILITY_NO
                editor.alpha = 1f
                editor.fixedThumbWidth = AppleModeGeometry.thumbWidth(geometryWidth.toFloat(), density)
            }
            if (!hidden) top += cellHeight + gap
        }
        val height = (top - gap).coerceAtLeast(0) + iconRow.paddingTop + iconRow.paddingBottom
        val rowParams = iconRow.layoutParams as LayoutParams
        if (rowParams.height != height) { rowParams.height = height; iconRow.layoutParams = rowParams }
    }

    /** Horizontal native labels stay inside, and centered on, their own icon columns. */
    private fun placeNativeLabels(animating: Boolean = false) {
        val widths = IntArray(segments.size)
        var cellLeft = 0f
        for ((index, segment) in segments.withIndex()) {
            val label = segment.label
            val cellWidth = displayedWidths[index].coerceAtLeast(0f)
            setLabelLineMode(label, stacked = false)
            label.visibility = if (cellWidth < 1f) View.GONE else View.VISIBLE
            label.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            val lp = label.layoutParams as FrameLayout.LayoutParams
            if (lp.topMargin != 0) {
                lp.topMargin = 0
                label.layoutParams = lp
            }
            widths[index] = cellWidth.toInt()
            label.translationX = cellLeft
            cellLeft += cellWidth
        }
        when {
            measuringLayout -> labelRow.applyCellWidthsForMeasure(widths)
            animating -> labelRow.setCellWidthsNow(widths)
            else -> labelRow.setCellWidths(widths)
        }
    }

    private fun setLabelLineMode(label: TextView, stacked: Boolean) {
        if (stacked) {
            if (label.isSingleLine) label.setSingleLine(false)
            if (label.maxLines != Int.MAX_VALUE) label.maxLines = Int.MAX_VALUE
        } else {
            if (!label.isSingleLine) label.setSingleLine(true)
            if (label.maxLines != 1) label.maxLines = 1
        }
    }

    companion object {
        internal fun forSettings(context: Context) = IosSegmented(context, null, 0, true)

        private const val DISABLED_ALPHA = 0.35f

        /**
         * Settings 的选中自适应先画原生蓝环图标。让宽度先走完大半段，再把蓝环交叉淡成
         * 强度滑块的白色拇指，避免几何、选中色和滑块同时变化，看起来像“弹开”。
         * App 外观保持原来的同步交叉淡入。
         */
        private const val HOST_STRENGTH_REVEAL_START = 0.55f
        private const val PRESS_SCALE = 0.92f
        private const val PRESS_IN_MS = 90L
        private const val PRESS_OUT_MS = 160L
        private val PRESS_EASE = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    }
}

/**
 * 底槽里该出现哪几格（纯策略，可单测）：官方顺序 [关闭?] → 通透模式 → [自适应?] → 降噪。
 * 关闭遵循设备许可；通透/自适应遵循型号能力，Studio3只有关闭与降噪。
 */
internal fun noiseSegmentModes(withOff: Boolean, withAdaptive: Boolean, withTransparency: Boolean = true): List<Int> = buildList {
    if (withOff) add(NoiseMode.OFF)
    if (withTransparency) add(NoiseMode.TRANSPARENCY)
    if (withAdaptive) add(NoiseMode.ADAPTIVE)
    add(NoiseMode.NOISE_CANCELLATION)
}
