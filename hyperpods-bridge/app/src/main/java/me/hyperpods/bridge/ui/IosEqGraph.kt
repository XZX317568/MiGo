package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import me.hyperpods.bridge.R

/**
 * 自定义均衡器：蓝色曲线、三个可拖动节点，下方显示低频 / 中频 / 高频。
 *
 * 取值口径与 AIDL 一致：0..100，中性 50。拖动时整数变化才回调（免得一帧写几十次 Binder）。
 */
class IosEqGraph @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val curve = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.hp_eq_curve)
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 0.33f
        color = ContextCompat.getColor(context, R.color.hp_separator)
    }
    private val reference = Paint(grid).apply {
        strokeWidth = resources.displayMetrics.density
        color = ContextCompat.getColor(context, R.color.hp_label2)
    }
    private val nodeOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        color = ContextCompat.getColor(context, R.color.hp_card_bg)
    }
    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = resources.getDimension(R.dimen.hp_text_footnote)
        color = ContextCompat.getColor(context, R.color.hp_text_primary)
        textAlign = Paint.Align.CENTER
    }
    private val messagePaint = TextPaint(labelPaint).apply {
        // StaticLayout handles ALIGN_CENTER internally; Paint.Align.LEFT avoids shifting off-center.
        textAlign = Paint.Align.LEFT
        textSize = resources.getDimension(R.dimen.hp_text_body)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private val labels = arrayOf(
        context.getString(R.string.eq_band_low),
        context.getString(R.string.eq_band_mid),
        context.getString(R.string.eq_band_high)
    )

    /** 0..100，中性 50（AIDL 口径）。 */
    private val bands = intArrayOf(NEUTRAL, NEUTRAL, NEUTRAL)
    private var unavailableMessage: String? = null
    private var unavailableLayout: StaticLayout? = null
    private var unavailableLayoutWidth = -1
    private var unavailableLayoutText: String? = null
    private var knownLayoutHeight: Int? = null

    // Geometry and drawing objects are owned by the View, never allocated per frame.
    private val curvePath = Path()
    private val nodeXs = FloatArray(3)
    private val nodeYs = FloatArray(3)
    private val labelMetrics = Paint.FontMetrics().also { labelPaint.getFontMetrics(it) }
    private val graphPadding = resources.getDimension(R.dimen.hp_eq_graph_padding)
    private val nodeRadius = resources.getDimension(R.dimen.hp_eq_node_radius)
    private val graphLabelGap = resources.getDimension(R.dimen.hp_eq_graph_label_gap)
    private val horizontalInset = EqGraphBounds.horizontalInset(
        maxOf(graphPadding, nodeRadius), labels.maxOf { labelPaint.measureText(it) })
    private var cachedBounds = EqGraphBounds(0f, 0f, 0f, 0f)
    private var boundsWidth = -1
    private var boundsHeight = -1
    private var boundsPaddingLeft = -1
    private var boundsPaddingRight = -1
    private var boundsPaddingTop = -1
    private var boundsPaddingBottom = -1

    /** 拖动把值改到整数就回调一次（low, mid, high）。**不节流**，只报告当前值。 */
    var onBandChanged: ((Int, Int, Int) -> Unit)? = null

    /**
     * 抬手（ACTION_UP）或拖动节流时回调最终值；取消不追加写入。
     *
     * 2026-10-20 审查 S2-13：[onBandChanged] 每 1 个整数台阶回调一次，而它的消费者
     * （MainActivity.writeEq）每次要打约 7 次主线程同步 Binder（sessionToken 1 + 读 4 + 写 1），
     * 一次全幅拖动 ≈ 700 次跨进程往返。现在拖动中只重绘曲线，写入只在抬手（或节流窗口到期）发生。
     */
    var onBandCommitted: ((Int, Int, Int) -> Unit)? = null

    /** 需要一次完整提交的调用方可关闭中途提交；预览仍逐帧更新，取消不写入。 */
    var commitWhileDragging = true

    /** 拖动过程中的节流提交判据（纯逻辑，行为见 EqWriteThrottleTest）。 */
    private val throttle = EqWriteThrottle()
    /** 上一次**真正提交出去**的三档值；null = 本次拖动还没提交过。 */
    private var lastSubmitted: IntArray? = null

    /** 当前画面属于哪个控制会话；换会话先结束旧手势，再接收新频段。 */
    internal var controlSession: Pair<Long, String>? = null
        set(value) {
            if (field != value) cancelDrag()
            field = value
        }

    /** 关掉「自定义」时整体变灰且不可拖（Apple 的行为：不让用户以为能调）。 */
    var graphEnabled = true
        set(value) {
            field = value
            if (!value) cancelDrag()
            alpha = 1f
            invalidate()
        }

    fun setBands(low: Int, mid: Int, high: Int) {
        // 拖动中的回读是上一档提交值，写回来节点会一跳一跳。抬手后 dragging 已清，正常对齐。
        if (dragging >= 0) return
        unavailableMessage = null
        unavailableLayout = null
        knownLayoutHeight?.let { original ->
            layoutParams?.takeIf { it.height != original }?.let { it.height = original; layoutParams = it }
        }
        bands[0] = low.coerceIn(0, 100); bands[1] = mid.coerceIn(0, 100); bands[2] = high.coerceIn(0, 100)
        invalidate()
        // 2026-10-20 审查 S3-1：读屏文本要跟着服务端回报的值走，否则从别处（另一台设备 / 页面重进）
        // 改了 EQ，TalkBack 读到的还是旧值。
        updateA11yDescription()
    }

    /** A missing device/read is not the neutral curve or the previous device's curve. */
    fun showUnavailable(message: CharSequence) {
        unavailableMessage = message.toString()
        unavailableLayout = null
        graphEnabled = false
        layoutParams?.takeIf { it.height > 0 }?.let { params ->
            if (knownLayoutHeight == null) knownLayoutHeight = params.height
            val compact = resources.getDimensionPixelSize(R.dimen.hp_eq_unread_height)
            if (params.height != compact) { params.height = compact; layoutParams = params }
        }
        // Keep the status text readable; only a known inactive curve is dimmed.
        alpha = 1f
        updateA11yDescription()
        invalidate()
    }

    private var dragging = -1

    /** A rejected write or disabled mode ends this gesture without another control write. */
    fun cancelDrag() {
        dragging = -1
        dragStartBands = null
        lastSubmitted = null
        throttle.reset()
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    /** 绘制与手势共用边界；大字体时给两端标签留出实际宽度。 */
    private fun graphBounds(): EqGraphBounds {
        if (boundsWidth != width || boundsHeight != height ||
            boundsPaddingLeft != paddingLeft || boundsPaddingRight != paddingRight ||
            boundsPaddingTop != paddingTop || boundsPaddingBottom != paddingBottom) {
            boundsWidth = width; boundsHeight = height
            boundsPaddingLeft = paddingLeft; boundsPaddingRight = paddingRight
            boundsPaddingTop = paddingTop; boundsPaddingBottom = paddingBottom
            cachedBounds = EqGraphBounds(
                left = paddingLeft + horizontalInset,
                right = width - paddingRight - horizontalInset,
                top = paddingTop + maxOf(graphPadding / 2f, nodeRadius),
                bottom = height - paddingBottom - (labelMetrics.bottom - labelMetrics.top) -
                    graphLabelGap - nodeRadius
            )
        }
        return cachedBounds
    }

    internal fun unavailableTextLayout(availableWidth: Int): StaticLayout? {
        val message = unavailableMessage ?: return null
        val widthPx = availableWidth.coerceAtLeast(1)
        val cached = unavailableLayout
        if (cached != null && unavailableLayoutWidth == widthPx && unavailableLayoutText == message) {
            return cached
        }
        return StaticLayout.Builder.obtain(message, 0, message.length, messagePaint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .build().also {
                unavailableLayout = it
                unavailableLayoutWidth = widthPx
                unavailableLayoutText = message
            }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        unavailableMessage?.let {
            val availableWidth = width - paddingLeft - paddingRight
            val availableHeight = height - paddingTop - paddingBottom
            if (availableWidth <= 0 || availableHeight <= 0) return
            val layout = unavailableTextLayout(availableWidth) ?: return
            val top = paddingTop + ((availableHeight - layout.height) / 2f).coerceAtLeast(0f)
            canvas.save()
            canvas.translate(paddingLeft.toFloat(), top)
            layout.draw(canvas)
            canvas.restore()
            return
        }
        val bounds = graphBounds()
        if (!bounds.hasArea) return

        // Neutral guide and three band columns, not a fabricated live spectrum.
        for (i in 0..2) {
            val y = bounds.yForValue(100 - i * 50)
            canvas.drawLine(bounds.left, y, bounds.right, y, grid)
            val x = bounds.xForBand(i)
            canvas.drawLine(x, bounds.top, x, bounds.bottom, grid)
        }
        canvas.drawLine(bounds.left, bounds.yForValue(50), bounds.right, bounds.yForValue(50), reference)

        for (i in 0..2) {
            nodeXs[i] = bounds.xForBand(i)
            nodeYs[i] = bounds.yForValue(bands[i])
        }

        // Two cubic segments meet at the middle node; rewind retains Path storage.
        curvePath.rewind()
        curvePath.moveTo(nodeXs[0], nodeYs[0])
        for (i in 0..1) {
            val middle = (nodeXs[i] + nodeXs[i + 1]) / 2f
            curvePath.cubicTo(middle, nodeYs[i], middle, nodeYs[i + 1], nodeXs[i + 1], nodeYs[i + 1])
        }
        curve.alpha = if (graphEnabled) 255 else (255 * DISABLED_ALPHA).toInt()
        canvas.drawPath(curvePath, curve)

        // 三个节点
        for (i in 0..2) {
            nodePaint.color = curve.color
            canvas.drawCircle(nodeXs[i], nodeYs[i], nodeRadius, nodePaint)
            canvas.drawCircle(nodeXs[i], nodeYs[i], nodeRadius - nodeOutline.strokeWidth / 2f, nodeOutline)
        }

        // 频段标签
        val baseline = height - paddingBottom - labelMetrics.bottom
        for (i in 0..2) canvas.drawText(labels[i], nodeXs[i], baseline, labelPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!graphEnabled) return false
        val bounds = graphBounds()
        if (!bounds.hasArea) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 从标签区起手仍可滚动页面，不把滚动误当成调音。
                val radius = resources.getDimension(R.dimen.hp_eq_node_radius)
                if (event.y < bounds.top - radius || event.y > bounds.bottom + radius) return false
                var best = -1; var bestDx = Float.MAX_VALUE
                for (i in 0..2) {
                    val cx = bounds.xForBand(i)
                    val dx = abs(event.x - cx)
                    if (dx < bestDx) { bestDx = dx; best = i }
                }
                // 只认落在这一列附近的按下（否则会误抓）
                if (bestDx > (bounds.right - bounds.left) / 4f) return false
                dragging = best
                dragStartBands = bands.copyOf()
                lastSubmitted = null
                throttle.reset()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging < 0) return false
                val next = bounds.valueAt(event.y)
                if (next != bands[dragging]) {
                    bands[dragging] = next
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    onBandChanged?.invoke(bands[0], bands[1], bands[2])
                    // 2026-10-20 审查 S2-13：拖动中**不再每次写**，只按窗口节流提交。
                    // 原来这里每变 1 个整数台阶就打约 7 次主线程同步 Binder。
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (commitWhileDragging && throttle.shouldSubmitWhileDragging(now, bands, lastSubmitted)) {
                        lastSubmitted = bands.copyOf()
                        throttle.markSubmitted(now)
                        onBandCommitted?.invoke(bands[0], bands[1], bands[2])
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging >= 0) {
                    dragging = -1
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        // 取消不追加写入。途中可能已经提交过，画面只能退回最后提交值，
                        // 不能退到按下前的旧值、假装耳机也回滚了。
                        (lastSubmitted ?: dragStartBands)?.let { it.copyInto(bands) }
                        cancelDrag()
                        invalidate()
                        updateA11yDescription()
                        return true
                    }
                    val previous = lastSubmitted ?: dragStartBands
                    dragStartBands = null
                    // 抬手**立刻**提交最终值：这是唯一保证「用户看到的就是写下去的」的时点。
                    if (throttle.shouldSubmitOnRelease(previous, bands)) {
                        lastSubmitted = bands.copyOf()
                        throttle.markSubmitted(android.os.SystemClock.elapsedRealtime())
                        onBandCommitted?.invoke(bands[0], bands[1], bands[2])
                    }
                    lastSubmitted = null
                    updateA11yDescription()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }


    // ── 无障碍（2026-10-20 审查 S3-1）────────────────────────────────────
    //
    // 原来这个 View 对读屏是**完全不可操作**的：没有 contentDescription、不可聚焦、
    // 没有 RangeInfo、没有键盘入口。TalkBack 用户进到均衡器页只能听到三行文字标签，
    // 曲线本身既读不出当前值也改不了 —— 而同页的强度滑杆（IosAdaptiveStrengthControl）
    // 早就做全了。这里按同一套模式补齐。
    //
    // 设计取舍：三条频段没法塞进一个 RangeInfo（RangeInfo 只能表达**一个**值）。
    // 所以对外表现为一个可聚焦的"复合控件"：读屏一次读出三档值，
    // 用「上一档 / 下一档」切换当前编辑的频段，用增减动作改值。
    // 焦点进入时先报整体，聚焦到某档时再报该档的具体值。

    /** 按下时的三档快照；取消时还没提交过才恢复它，不能盖掉已经提交的档位。 */
    private var dragStartBands: IntArray? = null

    /** 无障碍编辑时"当前选中哪一档"（0=低频 1=中频 2=高频）。手指拖动不影响它。 */
    private var a11yBand = 0

    /** 「切换频段」自定义无障碍动作（自定义 id 必须 >= 0x01000000）。 */
    private val switchBandAction = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
        0x01000001, context.getString(me.hyperpods.bridge.R.string.eq_graph_switch_band)
    )

    init {
        // 单点可聚焦：整个图是一个控件，而不是三个独立节点（三节点要自绘可聚焦区域，
        // 在没有真机核对 TalkBack 焦点遍历顺序之前，那比一个复合控件更容易出问题）。
        isFocusable = true
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        // 拖动结束后同步一次描述；setBands 里也会刷。
        updateA11yDescription()
    }

    /** 把三档值写成一句话，并且**只在值真的变了**的时候说（避免拖动期间刷屏）。 */
    private fun updateA11yDescription() {
        val text = unavailableMessage ?: (context.getString(
            R.string.a11y_eq_summary,
            labels[0], bands[0], labels[1], bands[1], labels[2], bands[2]
        ) + "\n" + context.getString(R.string.a11y_eq_band, labels[a11yBand]))
        if (text != contentDescription) contentDescription = text
    }

    private fun setBand(band: Int, value: Int): Boolean {
        val target = value.coerceIn(0, 100)
        if (bands[band] == target) return false
        bands[band] = target
        invalidate()
        updateA11yDescription()
        // 无障碍/键盘改写直接提交（没有"抬手"这个时点），且要清掉节流状态，
        // 否则紧接着的手指拖动会被上一条的 lastSubmitted 误判。
        lastSubmitted = null
        throttle.reset()
        onBandCommitted?.invoke(bands[0], bands[1], bands[2])
        return true
    }

    override fun onDetachedFromWindow() {
        // 拖动中途被 detach（换页/重建）而系统没补发 ACTION_CANCEL 时，`dragging` 会一直 >= 0，
        // 之后 setBands 因早退全部失效，曲线停在上次拖动值。
        cancelDrag()
        super.onDetachedFromWindow()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!graphEnabled) return super.onKeyDown(keyCode, event)
        return when (keyCode) {
        // 左右换频段，上下改值 —— 与 iOS 同类控件的惯例一致，也和本工程既有实现同向。
        KeyEvent.KEYCODE_DPAD_LEFT -> {
            if (a11yBand > 0) { a11yBand--; updateA11yDescription() }
            true
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            if (a11yBand < 2) { a11yBand++; updateA11yDescription() }
            true
        }
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PLUS -> setBand(a11yBand, bands[a11yBand] + 5)
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MINUS -> setBand(a11yBand, bands[a11yBand] - 5)
        else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        // 报成 SeekBar 而不是自定义类：读屏对 SeekBar 有现成的"增减"手势话术，
        // 报成未知类的话 TalkBack 只会说"双击以激活"，用户不知道能调。
        info.className = android.widget.SeekBar::class.java.name
        if (!graphEnabled) {
            // 停用（选了「推荐」/断连）时不能报成可调的 SeekBar：三个动作都被摘掉，
            // 读屏却说"SeekBar，50%"，用户会一直试。这里如实报成"已停用"。
            info.isEnabled = false
            return
        }
        info.isEnabled = true
        info.rangeInfo = android.view.accessibility.AccessibilityNodeInfo.RangeInfo.obtain(
            android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
            0f, 100f, bands[a11yBand].toFloat()
        )
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        // 换档入口：没有它，TalkBack 用户只能改**低频**（a11yBand 只被键盘改），中/高频完全不可达。
        info.addAction(switchBandAction)
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
        if (!graphEnabled) return super.performAccessibilityAction(action, arguments)
        return when (action) {
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> setBand(a11yBand, bands[a11yBand] + 5)
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> setBand(a11yBand, bands[a11yBand] - 5)
            switchBandAction.id -> {
                a11yBand = (a11yBand + 1) % labels.size
                updateA11yDescription()
                sendAccessibilityEvent(
                    android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SELECTED
                )
                true
            }
            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                val key = android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
                if (arguments == null || !arguments.containsKey(key)) false
                else {
                    val v = arguments.getFloat(key)
                    v.isFinite() && setBand(a11yBand, v.roundToInt())
                }
            }
            else -> super.performAccessibilityAction(action, arguments)
        }
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private companion object {
        const val NEUTRAL = 50
        const val DISABLED_ALPHA = 0.35f
    }
}

/** 图形与手势的同一套坐标；保留 AIDL 的 0..100、50 中性口径。 */
internal data class EqGraphBounds(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float
) {
    val hasArea: Boolean get() = right > left && bottom > top

    fun xForBand(band: Int): Float = left + (right - left) * band / 2f

    fun yForValue(value: Int): Float =
        top + (bottom - top) * (100 - value.coerceIn(0, 100)) / 100f

    fun valueAt(y: Float): Int {
        val fraction = ((y - top) / (bottom - top)).coerceIn(0f, 1f)
        return (100 - fraction * 100).roundToInt().coerceIn(0, 100)
    }

    companion object {
        fun horizontalInset(minimum: Float, widestLabel: Float): Float =
            maxOf(minimum, widestLabel / 2f)
    }
}
