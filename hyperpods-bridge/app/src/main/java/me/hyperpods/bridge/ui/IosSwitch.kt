package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import me.hyperpods.bridge.R

/**
 * 胶囊开关：56x28 轨道、34x24 椭圆滑块。整行提供至少 48dp 的触控区域。
 *
 * 为什么不用 SwitchCompat：Material 主题会通过 `switchStyle` 给 SwitchCompat 灌 thumbTint/trackTint，
 * 把自绘的轨道和旋钮**染回 Material 的配色**，而且各版本主题改法不一样 —— 这和"一比一还原"的目标互斥。
 * 自己画一遍反而更短：只有一条圆角轨道 + 一个圆。
 *
 * 开关状态变化只在**用户点击**时回调（[onUserToggle]）；服务端同步走 [setCheckedSilently]，
 * 不回调 —— 否则刷新一次界面就会把状态再写回服务一遍，形成回环。
 */
class IosSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onUserToggle: ((Boolean) -> Unit)? = null

    var isChecked: Boolean = false
        private set

    private val trackOff = ContextCompat.getColor(context, R.color.hp_switch_off)
    private val trackOn = ContextCompat.getColor(context, R.color.hp_switch_on)
    private val thumbFill = ContextCompat.getColor(context, R.color.hp_switch_thumb_color)
    private val thumbShadow = ContextCompat.getColor(context, R.color.hp_switch_shadow)

    private val desiredWidth = resources.getDimensionPixelSize(R.dimen.hp_switch_width)
    private val desiredHeight = resources.getDimensionPixelSize(R.dimen.hp_switch_height)
    private val thumbWidth = resources.getDimensionPixelSize(R.dimen.hp_switch_thumb_width)
    private val thumbHeight = resources.getDimensionPixelSize(R.dimen.hp_switch_thumb_height)
    private val thumbInset = resources.getDimensionPixelSize(R.dimen.hp_switch_thumb_inset)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = thumbFill }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** 0 = 关，1 = 开；动画就是它从 0 走到 1。 */
    private var fraction = 0f
    private var animator: ValueAnimator? = null
    /** Apple UISwitch tactile liquid-pill horizontal stretch on touch-down (0..1). */
    private var stretch = 0f
    private var stretchAnimator: ValueAnimator? = null
    private var downX = 0f
    private var downY = 0f
    private var dragStartFraction = 0f
    private var dragging = false
    private var dragCrossedOn = false

    init {
        isClickable = true
        isFocusable = true
        // Hardware-accelerated canvas drawing avoids per-switch software bitmap allocation.
    }

    /** 服务端 → 界面。**不**触发 [onUserToggle]。 */
    fun setCheckedSilently(checked: Boolean, animate: Boolean = false) {
        val target = if (checked) 1f else 0f
        if (isChecked == checked && animator == null && !dragging) {
            if (fraction != target) {
                fraction = target
                invalidate()
            }
            return
        }
        val changed = isChecked != checked
        isChecked = checked
        // 状态是被**别处**改的（系统设置页/耳机柄切了降噪）：焦点若正停在这个开关上，
        // TalkBack 会一直念旧值。值真的变了就补一个事件，让它重新播报。
        if (changed) {
            sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            animator?.cancel()
            animator = null
            fraction = target
            invalidate()
            return
        }
        animateTo(target)
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled() || abs(fraction - target) < 0.001f) {
            animator = null
            fraction = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = TOGGLE_DURATION_MS
            interpolator = APPLE_SPRING
            addUpdateListener { fraction = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animator === animation) animator = null
                }
            })
            start()
        }
    }

    private fun animateStretch(pressed: Boolean) {
        val target = if (pressed) 1f else 0f
        stretchAnimator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled() || abs(stretch - target) < 0.001f) {
            stretchAnimator = null
            stretch = target
            invalidate()
            return
        }
        stretchAnimator = ValueAnimator.ofFloat(stretch, target).apply {
            duration = if (pressed) STRETCH_IN_MS else STRETCH_OUT_MS
            interpolator = APPLE_SPRING
            addUpdateListener { stretch = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (stretchAnimator === animation) stretchAnimator = null
                }
            })
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f
        trackPaint.color = ColorUtils.blendARGB(trackOff, trackOn, fraction)
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, trackPaint)

        val thumbRadius = thumbHeight / 2f
        val inset = thumbInset.toFloat()
        val maxTravel = (w - thumbWidth - inset * 2f).coerceAtLeast(0f)
        val extraWidth = minOf(thumbWidth * THUMB_STRETCH_RATIO, maxTravel * 0.6f) * stretch
        val drawnWidth = thumbWidth + extraWidth
        // Anchor stretch toward the active side so the pill expands inward like iOS UISwitch.
        val travel = (w - drawnWidth - inset * 2f).coerceAtLeast(0f)
        val left = inset + travel * fraction
        val top = (h - thumbHeight) / 2f
        val bottom = top + thumbHeight
        val baseShadowAlpha = android.graphics.Color.alpha(thumbShadow)
        if (baseShadowAlpha > 0) {
            // Soft hardware-accelerated two-pass shadow (ambient + key drop) without LAYER_TYPE_SOFTWARE.
            val spread = density * 0.75f
            shadowPaint.color = ColorUtils.setAlphaComponent(thumbShadow, (baseShadowAlpha * 0.45f).toInt())
            canvas.drawRoundRect(
                left - spread, top + density * 0.6f,
                left + drawnWidth + spread, bottom + density * 1.4f,
                thumbRadius + spread, thumbRadius + spread, shadowPaint
            )
            shadowPaint.color = ColorUtils.setAlphaComponent(thumbShadow, (baseShadowAlpha * 0.75f).toInt())
            canvas.drawRoundRect(
                left, top + density * 0.5f,
                left + drawnWidth, bottom + density * 1.0f,
                thumbRadius, thumbRadius, shadowPaint
            )
        }
        canvas.drawRoundRect(left, top, left + drawnWidth, bottom, thumbRadius, thumbRadius, thumbPaint)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                isPressed = true
                downX = event.x
                downY = event.y
                dragging = false
                dragStartFraction = fraction
                dragCrossedOn = fraction >= 0.5f
                animateStretch(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (!dragging) {
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.3f) {
                        isPressed = false
                        animateStretch(false)
                        return false
                    }
                    if (abs(dx) > touchSlop * 0.5f && abs(dx) >= abs(dy)) {
                        dragging = true
                        animator?.cancel()
                        animator = null
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) {
                    val travel = (width - thumbWidth - thumbInset * 2f).coerceAtLeast(1f)
                    fraction = (dragStartFraction + dx / travel).coerceIn(0f, 1f)
                    val crossedOn = fraction >= 0.5f
                    if (crossedOn != dragCrossedOn) {
                        dragCrossedOn = crossedOn
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    invalidate()
                }
                return true
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                val wasDragging = dragging
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                animateStretch(false)
                if (wasDragging) animateTo(if (isChecked) 1f else 0f)
                return true
            }
            android.view.MotionEvent.ACTION_UP -> {
                isPressed = false
                val wasDragging = dragging
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                animateStretch(false)
                if (wasDragging) {
                    val targetChecked = fraction >= 0.5f
                    if (targetChecked != isChecked) {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        isChecked = targetChecked
                        animateTo(if (isChecked) 1f else 0f)
                        onUserToggle?.invoke(isChecked)
                        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
                    } else {
                        animateTo(if (isChecked) 1f else 0f)
                    }
                } else {
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        super.performClick()
        performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        isChecked = !isChecked
        animateTo(if (isChecked) 1f else 0f)
        onUserToggle?.invoke(isChecked)
        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
        return true
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        stretchAnimator?.cancel()
        stretchAnimator = null
        dragging = false
        stretch = 0f
        super.onDetachedFromWindow()
    }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = isChecked
        // 行被置灰时（未连接/不支持）不能报"可点"：读屏双击会走 performClick，
        // 而它因为 !isEnabled 直接 return false —— 用户得到的是"双击没反应"。
        info.isClickable = isEnabled
        info.isEnabled = isEnabled
    }

    private companion object {
        const val TOGGLE_DURATION_MS = 240L
        const val STRETCH_IN_MS = 110L
        const val STRETCH_OUT_MS = 180L
        const val THUMB_STRETCH_RATIO = 0.18f
        val APPLE_SPRING = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    }
}
