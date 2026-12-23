package me.hyperpods.bridge.ui

import android.content.Context
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.Toast
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.Capability
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class AdaptiveStrengthObservation(val value: Int, val capturedAtElapsedMs: Long = 0L)

/** State/transport seam: Settings cannot use the App process's HpControlBus singleton. */
internal interface AdaptiveStrengthSource {
    fun active(): Boolean
    fun value(): Int
    fun session(): Pair<Long, String>
    /** Value and capture time must come from the same immutable snapshot. */
    fun observation(): AdaptiveStrengthObservation = AdaptiveStrengthObservation(value())
    fun write(value: Int): Int
    fun write(value: Int, expectedSession: Pair<Long, String>): Int =
        if (session() == expectedSession) write(value) else -1
}

internal object AppAdaptiveStrengthSource : AdaptiveStrengthSource {
    override fun active() = HpControlBus.isConnected &&
        HpControlBus.displayedNoiseMode() == NoiseMode.ADAPTIVE &&
        HpControlBus.supportsCapability(Capability.ADAPTIVE_AUDIO.name)
    override fun value() = HpControlBus.displayedAdaptiveStrength().value
    override fun session() = HpControlBus.sessionToken()
    override fun observation() = HpControlBus.adaptiveStrengthObservation()
    override fun write(value: Int) = HpControlBus.selectAdaptiveStrength(value)
    override fun write(value: Int, expectedSession: Pair<Long, String>) =
        HpControlBus.selectAdaptiveStrength(value, expectedSession)
}

/** Expanded adaptive track. Both App and Settings use the same drawing and gesture logic. */
internal class IosAdaptiveStrengthControl(
    context: Context,
    private val source: AdaptiveStrengthSource = AppAdaptiveStrengthSource
) : View(context) {
    private val gesture = AdaptiveStrengthGesture()
    private val density = resources.displayMetrics.density
    private val glyphSize = resources.getDimensionPixelSize(R.dimen.hp_segment_icon)

    /**
     * 拇指相对轨道的内缩，**上下左右同一个值**。
     *
     * 只缩上下、不缩左右时，滑到两端拇指圆头会与轨道圆头不同心，端部露出一块灰色月牙
     * ——用户 2026-10-19 原话「边缘有缝隙」。四个方向一致才是同心胶囊，看着才干净。
     */
    private val thumbInset = 2 * density
    private var glyph = ContextCompat.getDrawable(context, R.drawable.hp_ios_mode_adaptive)!!.mutate().apply {
        setTint(ContextCompat.getColor(context, R.color.hp_adaptive_glyph))
    }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.hp_adaptive_track)
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.hp_adaptive_thumb)
    }

    /** 拇指下方一层极淡的接触阴影：白胶囊压在灰轨道上才"浮"得起来（Apple 那种质感）。 */
    private val thumbShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x14000000
    }
    private var touchAnimator: ValueAnimator? = null
    private var lifted = false
    private var lift = 0f
    private var edgeOffset = 0f

    /**
     * 绘制用的浮点进度（真值仍是 [progress]，下发也只用它）。
     *
     * 2026-10-19 实测（`raw move gap` 探针钩在 `Activity.dispatchTouchEvent` 上）：
     * 这台机器这个页面交给我们的触摸本身就是 **80~120ms 一批**，绘制节奏与它完全同步。
     * 试过两种插值都被否掉：逐帧 40% 指数逼近 →「不跟手」，90ms 减速滑行 →「太不跟手」。
     * 结论：**保持 1:1 直通**（浮点绘制，避免整数台阶）。输入稀疏是设备侧的事实，
     * 用插值去掩盖只会牺牲跟手感 —— 宁可跳格，也不要滞后。
     */
    private var displayProgress = 50f
    private var displayAnimator: ValueAnimator? = null
    private val hints = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.hp_gray)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downValue = 50
    private var moved = false
    private var pointerId = -1
    private val sendLatestStrength = Runnable { sampleStrength() }

    /**
     * 强度编辑的写入队列（**不在 UI 线程上写**）。
     *
     * 2026-10-19 用户口径：「拖动感觉很不丝滑，卡卡的」。
     * 原因：之前每个采样点都在 UI 线程直接调用 `source.write()` —— 那是跨进程 Binder，
     * 服务侧还要走 AACP 队列（`synchronized(pendingControls)`），一次几十毫秒，手指就被顶住了。
     * 现在拖动期间把值丢给单线程队列，只保留**最新值**（旧的直接丢弃），UI 线程立刻返回。
     */
    /** 队列用的线程池来自 companion 的**进程内共享**单线程池，见 [WRITER]。 */
    private val writer get() = WRITER
    private val writeQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    private data class StrengthWrite(
        val value: Int,
        val session: Pair<Long, String>,
        val generation: Long,
        val interaction: Long
    ) {
        @Volatile var acceptedAtElapsedMs: Long? = null
    }
    private val queueLock = Any()
    @Volatile private var writeLatest: StrengthWrite? = null
    @Volatile private var writeGeneration = 0L
    @Volatile private var interactionGeneration = 0L
    @Volatile private var failedWriteGeneration = Long.MIN_VALUE
    /** Finger/key/accessibility target until the shared state catches up with its write. */
    private var pendingWrite: StrengthWrite? = null
    private var gestureWriteStarted = false
    internal val progress get() = gesture.progress

    /** 手指正按着拖动时，父级分段控件应当暂停宽度动画（否则整排会跟着抖）。 */
    internal val isDragging get() = gesture.dragging
    internal var onDraggingChanged: ((Boolean) -> Unit)? = null
    internal var fixedThumbWidth = 64 * density
        set(value) { field = value; invalidate() }
    private val thumbWidth get() = fixedThumbWidth.coerceAtMost(width.toFloat())
    /**
     * 拇指的**真实行程**：从 left+thumbInset 走到 right-thumbInset-thumbWidth。
     *
     * 2026-10-21：原来是 `width - thumbWidth`（没扣两侧内缩），而绘制/命中用的都是扣过内缩的
     * 位置 —— 手指到拇指的增益差 2~3%（2.6x 屏约 10px），端点还会比手指早到约 4dp，
     * "1:1 直通"其实不成立。现在两边同一把尺子。
     */
    private val span get() = (width - 2 * thumbInset - thumbWidth).coerceAtLeast(1f)
    private fun active() = isAttachedToWindow && isShown && isEnabled && source.active()

    init {
        isFocusable = true
        isClickable = true
    }

    internal fun useHostGlyph() {
        glyph = ContextCompat.getDrawable(context, R.drawable.hp_native_adaptive_glyph)!!.mutate().apply {
            setTint(ContextCompat.getColor(context, R.color.hp_adaptive_glyph))
        }
        invalidate()
    }

    internal fun sync() {
        // 拖动期间的外部回读只当作"参考"，绝不重排/不改显示值：
        // 否则一次协议回读就能把拇指拽回去（用户感受到的"迟滞"就是这么来的）。
        val currentSession = source.session()
        val available = active()
        if (gesture.dragging && (!available || gestureSession != currentSession)) {
            cancelGesture()
            return
        }
        if (gesture.dragging) {
            invalidate()
            return
        }
        var pending = pendingWrite?.takeIf {
            available && it.generation == writeGeneration && it.session == currentSession
        }
        if (pending == null && pendingWrite != null) discardQueuedWrites()
        val observation = source.observation()
        val observed = observation.value
        pending?.acceptedAtElapsedMs?.let { acceptedAt ->
            // Binder acceptance precedes Settings' coalesced snapshot refresh. An old
            // capture must not undo the released target, even after the worker finishes.
            // A post-acceptance capture may contain a failure or a newer external edit.
            if (observed == pending?.value || observation.capturedAtElapsedMs > acceptedAt) {
                pendingWrite = null
                pending = null
            }
        }
        gesture.sync(pending?.value ?: observed, available, currentSession)
        if (!gesture.dragging) {
            // 外部状态同步时直接对齐显示值，别让"回读"把拇指慢慢拽过去。
            displayAnimator?.cancel()
            displayProgress = gesture.progress.toFloat()
            removeCallbacks(sendLatestStrength)
            parent?.requestDisallowInterceptTouchEvent(false)
            animateLift(false)
        }
        contentDescription = context.getString(R.string.adaptive_icon_strength, progress)
        invalidate()
    }

    /** 绘制用的浮点中心（跟随 [displayProgress]，浮点定位避免 1% 一格的台阶感）。 */
    private fun xForDisplay(value: Float): Float =
        thumbInset + thumbWidth / 2 +
            (width - 2 * thumbInset - thumbWidth).coerceAtLeast(0f) * (value.coerceIn(0f, 100f) / 100f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cy = height / 2f
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), cy, cy, track)
        canvas.drawCircle(14 * density, cy, 5 * density, hints)
        canvas.drawCircle(width - 14 * density, cy, 5 * density, hints)
        val x = xForDisplay(displayProgress) + edgeOffset
        val halfWidth = thumbWidth / 2 * AdaptiveThumbFeedback.widthScale(lift)
        val halfHeight = (height / 2f - thumbInset).coerceAtLeast(0f) *
            AdaptiveThumbFeedback.heightScale(lift)
        thumb.alpha = (255 * AdaptiveThumbFeedback.opacity(lift)).roundToInt()
        // 阴影的**几何固定**（只改浓度）：按下时若阴影也跟着位移，视觉上又是一次"在动"。
        val shadowDrop = density * .6f
        thumbShadow.alpha = ((14 + 24 * lift).toInt()).coerceIn(0, 48)
        canvas.drawRoundRect(x - halfWidth, cy - halfHeight + shadowDrop,
            x + halfWidth, cy + halfHeight + shadowDrop, halfHeight, halfHeight, thumbShadow)
        canvas.drawRoundRect(x - halfWidth, cy - halfHeight,
            x + halfWidth, cy + halfHeight, halfHeight, halfHeight, thumb)
        glyph.setBounds((x - glyphSize / 2f).roundToInt(), ((height - glyphSize) / 2f).roundToInt(),
            (x + glyphSize / 2f).roundToInt(), ((height + glyphSize) / 2f).roundToInt())
        glyph.draw(canvas)
    }

    private fun animateLift(pressed: Boolean) {
        if (lifted == pressed) return
        lifted = pressed
        touchAnimator?.cancel()
        val fromLift = lift
        val fromOffset = edgeOffset
        touchAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (pressed) 110 else 240
            interpolator = if (pressed) DecelerateInterpolator() else OvershootInterpolator(.35f)
            addUpdateListener {
                val fraction = it.animatedValue as Float
                lift = fromLift + ((if (pressed) 1f else 0f) - fromLift) * fraction
                if (!pressed) edgeOffset = fromOffset * (1f - fraction)
                invalidate()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 2026-10-19 实测：`active()` 每次都要跨进程问服务（isConnected + modelNumber），
        // 而这里原来**每个 MOVE 都调一次**。真机日志里触摸事件因此被拖成 60~130ms 一批，
        // 用户感受到的就是"拖动迟滞"。现在按下的那一刻取一次快照，整个拖动都用缓存。
        if (!gesture.dragging && !active()) { cancelGesture(); return false }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(sendLatestStrength)
                // A new touch owns its feedback, but does not revoke a previous released
                // value until it actually edits. Merely touching must not lose that value.
                interactionGeneration++
                gestureWriteStarted = false
                pointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                downValue = progress
                moved = false
                // 一次取齐拖动期间要用的状态（active/session 都是跨进程调用）。
                gestureActive = active()
                gestureSession = source.session()
                gesture.begin(requireNotNull(gestureSession))
                onDraggingChanged?.invoke(true)
                edgeOffset = 0f
                animateLift(true)
                // 2026-10-19：一开始就把父容器（设置页的滚动视图）的拦截关掉。
                // 之前要等手指移过 touchSlop 才抢，那一小段会被滚动视图吃掉，拖起来就是"第一下卡住"。
                parent?.requestDisallowInterceptTouchEvent(true)
                // 拿起：与开关/分段控件同一记轻反馈，让"能拖"这件事有触感。
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                return true
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (!gesture.dragging) return true
                val index = event.findPointerIndex(pointerId)
                if (index < 0) { cancelGesture(); return true }
                val dx = event.getX(index) - downX
                val dy = event.getY(index) - downY
                // 竖向意图明显时才把事件让给滚动视图；**横向一有位移就跟手**。
                // 2026-10-19 用户口径「拖动时有不跟手的感觉」：原来要求 |dx| 超过 touchSlop
                // 才开始动，等于前 8dp 手指白划，拇指原地不动 —— 那就是"黏"的来源。
                if (!moved && abs(dy) > slop && abs(dy) > abs(dx) * 1.5f) {
                    cancelGesture()
                    return false
                }
                if (abs(dx) > 1f) moved = true
                if (moved) {
                    beginGestureWrite()
                    val rawProgress = downValue + dx / span * 100
                    gesture.move(rawProgress.roundToInt())
                    // 1:1 直通。试过三种"让它更顺"的办法（逐帧 40% 逼近、90ms 滑行、14ms 速度外推），
                    // 用户全部否掉（"不跟手 / 太不跟手 / 不太行"）。结论：宁可跳格，也不要滞后。
                    displayAnimator?.cancel()
                    displayProgress = rawProgress.coerceIn(0f, 100f)
                    edgeOffset = AdaptiveThumbFeedback.edgeOffset(rawProgress, span, density)
                    invalidate()
                    // 无障碍文本只在松手时更新：拖动期间每帧改 contentDescription 会触发
                    // 一次无障碍内容变更事件，在系统设置进程里是纯浪费。
                    if (event.actionMasked == MotionEvent.ACTION_MOVE) sampleStrength()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    removeCallbacks(sendLatestStrength)
                    val value = gesture.release(gestureActive, gestureSession ?: source.session())
                    displayAnimator?.cancel()
                    displayProgress = progress.toFloat()
                    animateLift(false)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (value != null) {
                        // 释放确认：只在真的要下发一个值时给一记细反馈，拖动过程保持安静。
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        // 最终值**必须走同一条队列**：在 UI 线程直接写会和在途/排队中的采样值赛跑，
                        // 慢一步落地的旧采样值会把最终值盖回去（拖快以后松开，强度停在中间值）。
                        // 队列串行，所以最终值一定最后落地。enqueueWrite 只保留最新值，
                        // 排队中的旧采样会被这次赋值直接丢掉。
                        displayProgress = value.toFloat()
                        contentDescription = context.getString(R.string.adaptive_icon_strength, value)
                        enqueueWrite(value)
                    } else {
                        if (!moved) performClick()
                        sync()
                    }
                    onDraggingChanged?.invoke(false)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> { cancelGesture(); return true }
        }
        return true
    }

    internal fun cancelInput() = cancelGesture()

    private fun cancelGesture() {
        removeCallbacks(sendLatestStrength)
        discardQueuedWrites()
        interactionGeneration++
        val wasDragging = gesture.dragging
        gesture.cancel()
        if (wasDragging) onDraggingChanged?.invoke(false)
        parent?.requestDisallowInterceptTouchEvent(false)
        sync()
    }

    private fun sampleStrength() {
        removeCallbacks(sendLatestStrength)
        val now = SystemClock.uptimeMillis()
        // 用按下时的快照，别在拖动过程中跨进程再问一遍。
        val session = gestureSession ?: source.session().also { gestureSession = it }
        val value = gesture.sample(now, gestureActive, session)
        if (value != null) enqueueWrite(value)
        gesture.nextSampleDelay(now)?.let { postDelayed(sendLatestStrength, it) }
    }

    /** 串行化"写设备"这件事：拖动队列与键盘/读屏路径共用，保证最终值最后落地。 */
    private val writeLock = Any()

    /** 视图离开窗口后不再写设备、也不再往它身上 post 提示。 */
    @Volatile private var abandoned = false

    /** 拖动期间缓存的「是否可用 / 会话标识」，避免每个触摸事件都走 Binder。 */
    private var gestureActive = false
    private var gestureSession: Pair<Long, String>? = null

    private fun beginGestureWrite() {
        if (gestureWriteStarted) return
        discardQueuedWrites()
        gestureWriteStarted = true
    }

    /** Invalidates unsent work without waiting for a Binder call already in progress. */
    private fun discardQueuedWrites() {
        pendingWrite = null
        synchronized(queueLock) {
            writeGeneration++
            writeLatest = null
        }
    }

    /** Worker-side validation: never add live Binder reads to every UI MOVE. */
    private fun canSend(pending: StrengthWrite): Boolean = !abandoned &&
        pending.generation == writeGeneration && pending.generation != failedWriteGeneration &&
        runCatching { source.active() && source.session() == pending.session }.getOrDefault(false)

    private fun writeGuarded(pending: StrengthWrite): Int? = synchronized(writeLock) {
        if (!canSend(pending) || abandoned || pending.generation != writeGeneration) null
        else runCatching { source.write(pending.value, pending.session) }.getOrDefault(-1)
    }

    private fun canShowFailure(pending: StrengthWrite): Boolean = !abandoned &&
        pending.generation == writeGeneration && pending.interaction == interactionGeneration &&
        runCatching { source.session() == pending.session }.getOrDefault(false)

    /**
     * 拖动期间的值只进队列、**不阻塞 UI**；队列里永远只保留最新一个值，
     * 手指划快时中间值丢掉也无所谓（耳机端本来也来不及处理）。
     */
    private fun enqueueWrite(value: Int) {
        if (abandoned) return
        val expectedSession = gestureSession ?: return
        enqueueWrite(StrengthWrite(value, expectedSession, writeGeneration, interactionGeneration))
    }

    private fun enqueueWrite(pending: StrengthWrite) {
        synchronized(queueLock) {
            if (abandoned || writeGeneration == failedWriteGeneration) return
            pendingWrite = pending
            writeLatest = pending
        }
        scheduleWrites()
    }

    private fun scheduleWrites() {
        if (!writeQueued.compareAndSet(false, true)) return
        pendingWriters.incrementAndGet()
        writer.execute {
            try {
                while (true) {
                    val pending = synchronized(queueLock) {
                        writeLatest.also { writeLatest = null }
                    } ?: break
                    // Finger, keyboard and accessibility edits share the same worker and guard.
                    val code = writeGuarded(pending)
                    if (code == null || code == 0) {
                        if (code == 0) pending.acceptedAtElapsedMs = SystemClock.elapsedRealtime()
                        post {
                            if (pendingWrite === pending) {
                                if (code == null) pendingWrite = null
                                if (!abandoned && !gesture.dragging) sync()
                            }
                        }
                        continue
                    }
                    failedWriteGeneration = pending.generation
                    synchronized(queueLock) {
                        if (writeLatest?.generation == pending.generation) writeLatest = null
                    }
                    post {
                        if (!canShowFailure(pending)) return@post
                        cancelGesture()
                        showWriteFailure(code)
                    }
                    break
                }
            } finally {
                writeQueued.set(false)
                // Do not re-wrap a stale request with a newer interaction/session token.
                if (writeLatest != null && !abandoned) scheduleWrites()
                pendingWriters.decrementAndGet()
            }
        }
    }

    private fun showWriteFailure(code: Int) {
        Toast.makeText(context,
            if (code == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                R.string.scoped_control_service_unsupported else R.string.adaptive_strength_failed,
            Toast.LENGTH_SHORT).show()
    }

    private fun commit(value: Int): Boolean {
        val target = value.coerceIn(0, 100)
        if (!active()) { cancelGesture(); return false }
        val currentSession = source.session()
        if (!gesture.dragging && pendingWrite?.let {
                it.value == target && it.session == currentSession && it.generation == writeGeneration
            } == true) return true
        val writeInProgress = pendingWriters.get() > 0
        // A keyboard/accessibility edit supersedes any finger gesture still in flight.
        removeCallbacks(sendLatestStrength)
        discardQueuedWrites()
        interactionGeneration++
        val wasDragging = gesture.dragging
        gesture.cancel()
        if (wasDragging) onDraggingChanged?.invoke(false)
        parent?.requestDisallowInterceptTouchEvent(false)
        // Boundary keys and accessibility can request the value already on the device.
        // An older write can still change that value; queue the explicit target after it.
        if (target == source.value() && !writeInProgress) {
            sync()
            return true
        }
        val pending = StrengthWrite(target, currentSession, writeGeneration, interactionGeneration)
        pendingWrite = pending
        // Show this input immediately without treating it as a confirmed headset value.
        // Reuse the drag writer so keyboard/TalkBack never wait on its in-flight Binder call.
        sync()
        enqueueWrite(pending)
        return true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 同一个 View 被重新挂上（页面重建复用了实例）：把放弃标志复位，否则它再也不会写设备。
        abandoned = false
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDetachedFromWindow() {
        removeCallbacks(sendLatestStrength)
        // 行已经离开窗口：排队里的拖动采样值不再有意义，丢掉别让它写进设备。
        discardQueuedWrites()
        interactionGeneration++
        // 但"已经离开队列、正在 worker 里写"的那条拦不住 —— 用一个放弃标志，让它在失败时
        // 也不要往这个（可能再也不 attach 的）View 上 post Toast：View.post 对已 detach 的视图
        // 只是塞进 RunQueue，重进设置页才弹出一条过期的「设置失败」，或者永远不弹。
        abandoned = true
        val wasDragging = gesture.dragging
        gesture.cancel()
        if (wasDragging) onDraggingChanged?.invoke(false)
        touchAnimator?.cancel()
        lifted = false
        lift = 0f
        edgeOffset = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
        super.onDetachedFromWindow()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> commit(progress - 5)
        KeyEvent.KEYCODE_DPAD_RIGHT -> commit(progress + 5)
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, 100f, progress.toFloat())
        if (isEnabled) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> commit(progress + 5)
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> commit(progress - 5)
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
            // `Bundle.getFloat(key)` 在**缺键**时返回 0f —— 原来 `value != null && isFinite()` 恒真，
            // 于是不带参数的服务/脚本会把强度静默写成 0（最低），读屏还收到"已调整"。
            val value = arguments?.takeIf {
                it.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
            }?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
            value != null && value.isFinite() && commit(value.roundToInt())
        }
        else -> super.performAccessibilityAction(action, arguments)
    }

    private companion object {
        /** Includes an old page's in-flight write until the shared worker has completed it. */
        val pendingWriters = java.util.concurrent.atomic.AtomicInteger()
        /**
         * 拖动用**进程内共享**的单线程写队列。
         *
         * 原来是每个 View 实例都自建一个单线程池：这一行在设置页与 App 里每次重建页面都会
         * 新建一个实例，而 `onDetachedFromWindow` 从不 shutdown —— 线程（都叫
         * HyperPods-strength-write）只增不减。写本来就必须串行（AACP 一次处理一条），
         * 共享一个池既省线程又保序。
         */
        val WRITER: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "HyperPods-strength-write").apply { isDaemon = true }
            }
    }
}
