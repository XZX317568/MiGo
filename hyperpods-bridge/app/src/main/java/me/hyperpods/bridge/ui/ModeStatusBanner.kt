package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * 设置页里的「暂时性状态」提示（如「耳机未确认切换，已显示当前模式」）。
 *
 * 以前这行字作为页脚塞在模式行下面，会把卡片撑高、让版面跳动；现在统一改为窗口顶部的悬浮横幅：
 * 深色胶囊、白字、约 3 秒自动消失，App 页面与系统设置注入页共用此表现。
 *
 * 所有异常都吞掉：这段代码跑在设置进程里，一次抛出就是设置闪退。
 */
internal object ModeStatusBanner {
    private const val HOLD_MS = 3000L
    private const val FADE_IN_MS = 180L
    private const val FADE_OUT_MS = 160L
    private val APPLE_SPRING = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)

    private val main = Handler(Looper.getMainLooper())

    private class Entry(root: FrameLayout, owner: View, banner: TextView) {
        val rootRef = WeakReference(root)
        var ownerRef = WeakReference(owner)
        val bannerRef = WeakReference(banner)
        var hideTask: Runnable? = null
        var generation = 0L
    }

    // 每个实际窗口独立计时；静态条目和延迟任务都不强持有宿主视图。
    private val entries = ArrayList<Entry>()

    fun show(anchor: View, text: String) {
        if (text.isBlank()) return
        try {
            prune()
            val root = overlayRoot(anchor) ?: return
            val existing = entries.firstOrNull { it.rootRef.get() === root }
            val entry = existing ?: createBanner(anchor, root).let { banner ->
                root.addView(banner)
                Entry(root, anchor, banner).also(entries::add)
            }
            val banner = entry.bannerRef.get() ?: return
            // 先撤销旧一代，再 cancel：迟到的淡出结束回调不能删复用后的条。
            entry.generation++
            val generation = entry.generation
            entry.hideTask?.let(main::removeCallbacks)
            entry.hideTask = null
            banner.animate().withEndAction(null).cancel()
            entry.ownerRef = WeakReference(anchor)
            banner.text = text
            if (existing == null) {
                if (ValueAnimator.areAnimatorsEnabled()) {
                    banner.alpha = 0f
                    banner.scaleX = 0.96f
                    banner.scaleY = 0.96f
                    banner.translationY = dp(banner, 24).toFloat()
                    banner.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                        .setDuration(FADE_IN_MS).setInterpolator(APPLE_SPRING).start()
                } else {
                    banner.alpha = 1f
                    banner.scaleX = 1f
                    banner.scaleY = 1f
                    banner.translationY = 0f
                }
            } else {
                banner.alpha = 1f
                banner.scaleX = 1f
                banner.scaleY = 1f
                banner.translationY = 0f
            }
            val task = Runnable { dismiss(entry, generation) }
            entry.hideTask = task
            main.postDelayed(task, HOLD_MS)
        } catch (_: Throwable) {
            // 宿主视图异常时宁可不提示，也不能影响设置页。
        }
    }

    internal fun clear(anchor: View) {
        try {
            // detach 时 rootView 已可能变回 anchor；使用显示时记录的 owner/root。
            entries.toList().filter { it.ownerRef.get() === anchor }.forEach(::retire)
        } catch (_: Throwable) {
            // 页面清理同样不能向宿主抛出异常。
        }
    }

    private fun prune() {
        entries.toList().forEach { entry ->
            val root = entry.rootRef.get()
            val banner = entry.bannerRef.get()
            if (root == null || entry.ownerRef.get() == null || banner == null ||
                banner.parent !== root || !banner.isAttachedToWindow) {
                retire(entry)
            }
        }
    }

    private fun retire(entry: Entry) {
        if (!entries.remove(entry)) return
        entry.generation++
        val generation = entry.generation
        val hideTask = entry.hideTask
        entry.hideTask = null
        try {
            hideTask?.let(main::removeCallbacks)
            entry.bannerRef.get()?.let { banner ->
                // 先不可见，再取消动画；动画异常也不能留下已失去 timer 的常驻条。
                banner.visibility = View.GONE
                banner.animate().withEndAction(null).cancel()
            }
        } catch (_: Throwable) {
            try { entry.bannerRef.get()?.visibility = View.GONE } catch (_: Throwable) { }
        } finally {
            // 整窗 detach 正在遍历 decor 的 children，不能在回调中同步移除兄弟。
            // 提示立即不可见；即使取消动画失败，仍排队清理这个旧条。
            // 闭包只持有弱引用条目和代号，不强持宿主，也不可能删除后来新建的条。
            main.post {
                try {
                    if (entry.generation != generation) return@post
                    val target = entry.bannerRef.get()
                    val root = entry.rootRef.get()
                    if (root != null && target != null && target.parent === root) root.removeView(target)
                } catch (_: Throwable) {
                    // 延后的页面清理也不能使宿主闪退。
                }
            }
        }
    }

    /**
     * 横幅的宿主容器：App 的根布局是 LinearLayout，此时退回到 Activity 的 decorView
     * （它本身是 FrameLayout，也是系统的悬浮层），保证 App 页面同样能用横幅。
     */
    private fun overlayRoot(anchor: View): FrameLayout? {
        (anchor.rootView as? FrameLayout)?.let { return it }
        var context = anchor.context
        while (context is android.content.ContextWrapper) {
            if (context is android.app.Activity) return context.window?.decorView as? FrameLayout
            context = context.baseContext
        }
        return null
    }

    private fun createBanner(anchor: View, root: FrameLayout): TextView {
        val context = anchor.context
        val banner = TextView(context)
        banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        banner.setTextColor(Color.WHITE)
        banner.gravity = Gravity.CENTER
        banner.setPadding(dp(banner, 18), dp(banner, 11), dp(banner, 18), dp(banner, 11))
        banner.background = GradientDrawable().apply {
            cornerRadius = dp(banner, 22).toFloat()
            val surface = runCatching { context.getColor(me.hyperpods.bridge.R.color.hp_banner_surface) }
                .getOrDefault(0xF02C2C2E.toInt())
            val stroke = runCatching { context.getColor(me.hyperpods.bridge.R.color.hp_banner_stroke) }
                .getOrDefault(0x26FFFFFF)
            setColor(surface)
            setStroke(dp(banner, 1).coerceAtLeast(1), stroke)
        }
        banner.elevation = dp(banner, 12).toFloat()
        banner.isClickable = false
        banner.isFocusable = false
        banner.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val metrics = context.resources.displayMetrics
        banner.maxWidth = metrics.widthPixels - dp(banner, 48)
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        params.bottomMargin = navigationBarInset(root) + dp(banner, 24)
        params.leftMargin = dp(banner, 24)
        params.rightMargin = dp(banner, 24)
        banner.layoutParams = params
        return banner
    }

    private fun dismiss(entry: Entry, generation: Long) {
        try {
            if (entry.generation != generation || !entries.contains(entry)) return
            entry.hideTask = null
            val root = entry.rootRef.get()
            val banner = entry.bannerRef.get()
            if (root == null || entry.ownerRef.get() == null || banner == null ||
                banner.parent !== root || !banner.isAttachedToWindow) {
                retire(entry)
                return
            }
            banner.animate().withEndAction(null).cancel()
            if (ValueAnimator.areAnimatorsEnabled()) {
                banner.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f)
                    .translationY(dp(banner, 16).toFloat())
                    .setDuration(FADE_OUT_MS)
                    .setInterpolator(APPLE_SPRING)
                    .withEndAction {
                        if (entry.generation == generation && entries.contains(entry)) retire(entry)
                    }
                    .start()
            } else {
                retire(entry)
            }
        } catch (_: Throwable) {
            try { retire(entry) } catch (_: Throwable) { }
        }
    }

    private fun navigationBarInset(root: View): Int {
        if (Build.VERSION.SDK_INT >= 30) {
            val insets = root.rootWindowInsets
            if (insets != null) {
                val bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                if (bottom > 0) return bottom
            }
        }
        return dp(root, 24)
    }

    private fun dp(view: View, value: Int): Int =
        (value * view.resources.displayMetrics.density).toInt()
}
