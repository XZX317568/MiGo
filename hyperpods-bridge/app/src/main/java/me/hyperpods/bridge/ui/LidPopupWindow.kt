package me.hyperpods.bridge.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ImageView
import androidx.core.widget.TextViewCompat
import kotlin.math.abs
import me.hyperpods.bridge.protocol.CustomLidPopupPolicy
import me.hyperpods.bridge.widget.BatterySnapshotStore

/**
 * 开盖卡片：悬浮窗（`TYPE_APPLICATION_OVERLAY`），不是 Activity。
 *
 * 为什么不用 Activity：Android 17 上从后台起 Activity 会被直接拦掉 ——
 * 真机实测 `Abort background activity starts from 10298`，日志里我们的「已显示」都打出来了，
 * 屏幕上什么都没有（悬空窗口靠的是 `TYPE_APPLICATION_OVERLAY` + 悬浮窗权限，不走那条判定）。
 *
 * 生命周期由调用方（前台服务）负责；本对象保证同一时刻只有一张卡片，并在 4 秒后自己撤掉。
 */
object LidPopupWindow {

    private const val TAG = "HyperPods/LidPopup"

    private var current: View? = null
    private var manager: WindowManager? = null
    private val main = Handler(Looper.getMainLooper())
    private val dismiss = Runnable { dismissAnimated() }
    // Deliberately a finite ease-out, not a physical spring simulation.
    private val CARD_EASE_OUT = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private const val ENTER_MS = 260L
    private const val EXIT_MS = 180L

    /** 主线程调用。snapshot 为 null 时卡片只显示设备和占位。 */
    fun show(context: Context, snapshot: BatterySnapshotStore.Snapshot?) {
        val appContext = context.applicationContext ?: context
        main.post { show(appContext, snapshot, Long.MAX_VALUE) }
    }

    /** Ordered broadcast runs on the main thread: report actual addView, not a queued call. */
    fun show(context: Context, snapshot: BatterySnapshotStore.Snapshot?, deadline: Long): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper() || android.os.SystemClock.elapsedRealtime() > deadline) return false
        val appContext = context.applicationContext ?: context
        return try {
                remove()
                val wm = appContext.getSystemService(WindowManager::class.java) ?: return false
                val view = build(appContext, snapshot)
                val params = WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = topOffsetPx(appContext)
                }
                attach(wm, view, params, deadline)
            } catch (t: Throwable) {
                Log.w(TAG, "overlay failed: " + t.javaClass.simpleName)
                false
            }
    }

    /** Own the attachment and its lifetime together; callers only acknowledge real success. */
    internal fun attach(wm: WindowManager, view: View, params: WindowManager.LayoutParams, deadline: Long): Boolean {
        if (android.os.SystemClock.elapsedRealtime() > deadline) return false
        return try {
            wm.addView(view, params)
            current = view
            manager = wm
            if (android.os.SystemClock.elapsedRealtime() > deadline) {
                remove()
                false
            } else {
                animateEnter(view)
                main.removeCallbacks(dismiss)
                main.postDelayed(dismiss, CustomLidPopupPolicy.VISIBLE_MS)
                Log.i(TAG, "overlay shown")
                true
            }
        } catch (t: Throwable) {
            if (current === view) remove()
            Log.w(TAG, "overlay attachment failed: " + t.javaClass.simpleName)
            false
        }
    }

    /** 服务停止时清理，避免窗口泄漏。 */
    fun hide() {
        if (Looper.myLooper() == Looper.getMainLooper()) remove() else main.post { remove() }
    }

    private fun remove() {
        main.removeCallbacks(dismiss)
        val view = current ?: return
        current = null
        (view as? PopupContainer)?.motion?.dispose()
        runCatching { manager?.removeView(view) }
        manager = null
    }

    private fun animatorsEnabled(): Boolean =
        runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(false)

    private fun animateEnter(view: View) {
        (view as? PopupContainer)?.motion?.enter()
    }

    private fun dismissAnimated() {
        val view = current ?: return
        main.removeCallbacks(dismiss)
        (view as? PopupContainer)?.motion?.exit() ?: remove()
    }

    internal class PopupContainer(context: Context) : LinearLayout(context) {
        internal lateinit var motion: PopupMotion
        override fun onDetachedFromWindow() {
            if (::motion.isInitialized) motion.dispose()
            if (current === this) {
                main.removeCallbacks(dismiss)
                current = null
                manager = null
            }
            super.onDetachedFromWindow()
        }
    }

    /** One owner for touch, presentation properties, animator completion and teardown. */
    internal class PopupMotion(private val outer: PopupContainer, private val card: View) : View.OnTouchListener {
        internal var animation: ValueAnimator? = null
            private set
        private val slop = ViewConfiguration.get(card.context).scaledTouchSlop
        private val dismissThreshold = dp(card.context, 28).toFloat()
        private var downX = 0f
        private var downY = 0f
        private var grabbedY = 0f
        private var grabbedAlpha = 1f
        private var grabbedScaleX = 1f
        private var grabbedScaleY = 1f
        private var dragging = false
        private var tracking = false
        private var tapEligible = false
        private var tracker: VelocityTracker? = null

        private fun cancelAnimation() {
            val old = animation
            // Revoke completion before cancel invokes onAnimationEnd.
            animation = null
            old?.cancel()
        }

        private fun properties(alpha: Float, scaleX: Float, scaleY: Float, y: Float, x: Float = 0f) {
            card.alpha = alpha
            card.scaleX = scaleX
            card.scaleY = scaleY
            card.translationX = x
            card.translationY = y
        }

        private fun animateTo(alpha: Float, scale: Float, y: Float, duration: Long,
            finished: (() -> Unit)? = null) {
            cancelAnimation()
            if (!animatorsEnabled()) {
                properties(alpha, scale, scale, y)
                finished?.invoke()
                return
            }
            val fromAlpha = card.alpha
            val fromScaleX = card.scaleX
            val fromScaleY = card.scaleY
            val fromX = card.translationX
            val fromY = card.translationY
            val running = ValueAnimator.ofFloat(0f, 1f)
            animation = running
            running.duration = duration
            running.interpolator = CARD_EASE_OUT
            running.addUpdateListener {
                if (animation === running) {
                    val fraction = it.animatedValue as Float
                    properties(fromAlpha + (alpha - fromAlpha) * fraction,
                        fromScaleX + (scale - fromScaleX) * fraction,
                        fromScaleY + (scale - fromScaleY) * fraction,
                        fromY + (y - fromY) * fraction, fromX * (1f - fraction))
                }
            }
            running.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animator: Animator) {
                    if (animation !== running) return
                    animation = null
                    properties(alpha, scale, scale, y)
                    finished?.invoke()
                }
            })
            running.start()
        }

        fun enter() {
            cancelAnimation()
            if (animatorsEnabled()) properties(0f, .94f, .94f, -dp(card.context, 24).toFloat())
            else properties(1f, 1f, 1f, 0f)
            restore(ENTER_MS)
        }

        fun exit() {
            animateTo(0f, .96f, -dp(card.context, 20).toFloat(), EXIT_MS) {
                if (current === outer) remove()
            }
        }

        private fun restore(duration: Long = 200L) = animateTo(1f, 1f, 0f, duration)

        private fun reschedule() {
            if (current !== outer) return
            main.removeCallbacks(dismiss)
            main.postDelayed(dismiss, CustomLidPopupPolicy.VISIBLE_MS)
        }

        fun dispose() {
            cancelAnimation()
            tracker?.recycle()
            tracker = null
            tracking = false
            dragging = false
            tapEligible = false
            properties(1f, 1f, 1f, 0f)
        }

        private fun withinCard(event: MotionEvent): Boolean =
            event.x >= 0f && event.x < card.width && event.y >= 0f && event.y < card.height

        private fun updateTapEligibility(event: MotionEvent) {
            // Once cancelled, returning inside the card never turns a swipe back into a tap.
            if (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop || !withinCard(event)) {
                tapEligible = false
            }
        }

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelAnimation()
                    // Android's View properties are the current presentation, not the target.
                    grabbedY = card.translationY
                    grabbedAlpha = card.alpha
                    grabbedScaleX = card.scaleX
                    grabbedScaleY = card.scaleY
                    downX = event.rawX; downY = event.rawY
                    dragging = false; tracking = true
                    tapEligible = withinCard(event)
                    if (current === outer) main.removeCallbacks(dismiss)
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return false
                    tracker?.addMovement(event)
                    updateTapEligibility(event)
                    val dy = event.rawY - downY
                    val dx = event.rawX - downX
                    if (!dragging && abs(dy) > slop && abs(dy) >= abs(dx)) dragging = true
                    if (dragging) {
                        val h = card.height.coerceAtLeast(dp(card.context, 120)).toFloat()
                        val delta = if (dy < 0f) dy else rubberband(dy, h)
                        properties((grabbedAlpha * (1f + minOf(dy, 0f) / (h * 1.4f)))
                            .coerceIn(0f, 1f), grabbedScaleX, grabbedScaleY, grabbedY + delta)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!tracking) return false
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val velocity = tracker?.yVelocity ?: 0f
                    tracker?.recycle(); tracker = null
                    tracking = false
                    val wasDragging = dragging
                    dragging = false
                    // UP may arrive without the final MOVE; validate its position too.
                    updateTapEligibility(event)
                    val wasTap = tapEligible
                    tapEligible = false
                    val dy = event.rawY - downY
                    if (event.actionMasked == MotionEvent.ACTION_UP && wasDragging &&
                        (dy < -dismissThreshold || velocity < -800f)) {
                        if (current === outer) dismissAnimated() else exit()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP && !wasDragging && wasTap) {
                        card.performClick()
                    } else {
                        // CANCEL, including a grab without a MOVE, restores every presentation property.
                        restore()
                        reschedule()
                    }
                    return true
                }
            }
            return false
        }
    }

    private fun rubberband(overshoot: Float, dimension: Float): Float {
        val c = 0.55f
        val d = dimension.coerceAtLeast(1f)
        return (overshoot * d * c) / (d + c * abs(overshoot))
    }

    @SuppressLint("ClickableViewAccessibility")
    internal fun build(context: Context, snap: BatterySnapshotStore.Snapshot?): View {
        val surface = context.getColor(me.hyperpods.bridge.R.color.hp_lid_popup_surface)
        val stroke = context.getColor(me.hyperpods.bridge.R.color.hp_lid_popup_stroke)
        val primary = context.getColor(me.hyperpods.bridge.R.color.hp_label)
        val secondary = context.getColor(me.hyperpods.bridge.R.color.hp_label2)

        val outer = PopupContainer(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
        }
        // 固定宽度：三格用 weight 平分，父容器若是 WRAP_CONTENT 会被系统算成「铺满整屏」。
        val screenWidth = context.resources.displayMetrics.widthPixels
        val cardWidth = minOf(dp(context, 320), screenWidth - dp(context, 32))
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(dp(context, 18), dp(context, 14), dp(context, 18), dp(context, 14))
            background = GradientDrawable().apply {
                cornerRadius = context.resources.getDimension(me.hyperpods.bridge.R.dimen.hp_card_radius)
                setColor(surface)
                setStroke(dp(context, 1).coerceAtLeast(1), stroke)
            }
            elevation = dp(context, 8).toFloat()
        }

        card.addView(text(context, if (snap?.name.isNullOrBlank()) "AirPods" else snap.name, 16f, primary, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val status = snap?.status.orEmpty()
        if (status.isNotEmpty()) {
            card.addView(text(context, status, 12f, secondary, false).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(context, 2), 0, 0)
            })
        }

        val art = AppleDeviceArt.of(snap?.modelNumber)
        if (art != null) {
            card.addView(ImageView(context).apply {
                setImageDrawable(AppleDeviceArt.drawable(context, art.product))
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = if (art.overEar) context.getString(me.hyperpods.bridge.R.string.app_battery_headphones)
                    else snap?.name.orEmpty().ifBlank { "AirPods" }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 104)).apply {
                topMargin = dp(context, 10)
            })
        }

        // 三格等宽、单行：上一版 100% 会折成「100 / %」，就是因为没约束单行与最小宽度。
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, dp(context, 12), 0, 0)
        }
        if (AppleDeviceArt.singleBattery(snap?.modelNumber)) {
            row.addView(cell(context, context.getString(me.hyperpods.bridge.R.string.app_battery_headphones),
                snap?.left ?: -1, primary, secondary), weight())
        } else {
            row.addView(cell(context, context.getString(me.hyperpods.bridge.R.string.lid_popup_left), snap?.left ?: -1, primary, secondary), weight())
            row.addView(cell(context, context.getString(me.hyperpods.bridge.R.string.lid_popup_right), snap?.right ?: -1, primary, secondary), weight())
            if (AppleDeviceArt.hasCaseBattery(snap?.modelNumber))
                row.addView(cell(context, context.getString(me.hyperpods.bridge.R.string.lid_popup_case), snap?.caseBatt ?: -1, primary, secondary), weight())
        }
        card.addView(row)

        outer.addView(card)
        outer.setOnClickListener { openApp(context) }
        card.setOnClickListener { openApp(context) }
        outer.motion = PopupMotion(outer, card)
        card.setOnTouchListener(outer.motion)
        val dismissLabel = context.getString(me.hyperpods.bridge.R.string.lid_popup_dismiss)
        card.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, dismissLabel))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (action == AccessibilityNodeInfo.ACTION_DISMISS) {
                    if (current === outer) remove()
                    return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        return outer
    }

    private fun cell(
        context: Context,
        label: String,
        level: Int,
        primary: Int,
        secondary: Int
    ): ViewGroup {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val shown = if (level in 0..100) level.toString() + "%" else "—"
        val spokenLevel = if (level in 0..100) shown
            else context.getString(me.hyperpods.bridge.R.string.device_info_unread)
        box.contentDescription = context.getString(
            me.hyperpods.bridge.R.string.lid_popup_battery_a11y, label, spokenLevel
        )
        box.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        box.addView(text(context, shown, 15f, primary, true).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER_HORIZONTAL
            isSingleLine = true
            maxLines = 1
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(text(context, label, 12f, secondary, false).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER_HORIZONTAL
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return box
    }

    private fun text(
        context: Context,
        value: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean
    ): TextView = TextView(context).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun weight(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    /** 点卡片打开 App。若系统仍拦后台启动，只记日志 —— 卡片本身已经展示过信息。 */
    private fun openApp(context: Context) {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { Log.i(TAG, "open app blocked: " + it.javaClass.simpleName) }
        remove()
    }

    private fun topOffsetPx(context: Context): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBar = if (id > 0) context.resources.getDimensionPixelSize(id) else 0
        return maxOf(statusBar + dp(context, 12), dp(context, 48))
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
