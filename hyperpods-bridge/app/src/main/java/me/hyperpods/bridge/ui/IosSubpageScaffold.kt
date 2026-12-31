package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Rect
import android.view.TouchDelegate
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import me.hyperpods.bridge.R
import kotlin.math.roundToInt

/**
 * 独立 Activity 的 iOS 子页壳：与 `activity_main.xml` 的导航栏同规格 ——
 * 52dp 顶栏、左侧 44dp 圆形返回、居中 NavTitle（布局后按返回按钮宽度对称限制 maxWidth，
 * 长标题不会压到按钮）、滚动后底部 0.33dp 分隔线渐显。
 *
 * 下方是 `id = pageScroll` 的 [NestedScrollView]（fillViewport、clipToPadding=false）：
 * 内容容器只留页面横向/顶部/基础底部 padding，手势条 inset 叠加到
 * `scroll.paddingBottom` —— 滚到底部最后一行不会被系统手势区遮住。
 *
 * 用法：
 *   val scaffold = IosSubpageScaffold(this)
 *   scaffold.setTitle(R.string.transparency_title)
 *   scaffold.onBack = { finish() }
 *   scaffold.content.addView(pageView)
 *   setContentView(scaffold)
 */
class IosSubpageScaffold(context: Context) : LinearLayout(context) {

    /** 返回回调；宿主一般接 `finish()` 或自己的返回栈。 */
    var onBack: (() -> Unit)? = null

    val scrollView: NestedScrollView
    /** 页面内容容器（纵向 LinearLayout，页面横向/上下 padding 已按令牌加好）。 */
    val content: LinearLayout
    val navBar: FrameLayout
    val backButton: FrameLayout
    private val title: TextView
    private val hairline: View
    private var lastFitKey = 0L
    private val navLayoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener { fitTitle() }
    private var bottomInset = 0

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.hp_grouped_bg)

        navBar = FrameLayout(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            minimumHeight = dimen(R.dimen.hp_nav_height)
        }

        backButton = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(dimen(R.dimen.hp_nav_button), dimen(R.dimen.hp_nav_button)).apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                marginStart = dimen(R.dimen.hp_nav_button_margin)
            }
            setBackgroundResource(R.drawable.hp_ios_nav_circle)
            elevation = resources.displayMetrics.density * 2f
            addView(ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = android.view.Gravity.CENTER
                    marginStart = -(resources.displayMetrics.density * 2f).toInt()
                }
                setImageResource(R.drawable.hp_ios_chevron_left)
                contentDescription = context.getString(R.string.app_nav_back)
            })
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                onBack?.invoke()
            }
        }

        val navTitleVPad = (resources.displayMetrics.density * 4f).roundToInt()
        title = TextView(context, null, 0, R.style.HpText_NavTitle).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.CENTER }
            setPadding(paddingLeft, navTitleVPad, paddingRight, navTitleVPad)
            if (resources.configuration.fontScale > 1.2f) {
                setSingleLine(false)
                maxLines = 2
                ellipsize = null
                breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
            }
        }

        hairline = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dimen(R.dimen.hp_separator_height)
            ).apply { gravity = android.view.Gravity.BOTTOM }
            setBackgroundResource(R.color.hp_separator)
            alpha = 0f
        }

        navBar.addView(backButton)
        navBar.addView(title)
        navBar.addView(hairline)
        addView(navBar)

        content = LinearLayout(context).apply {
            orientation = VERTICAL
            val pad = dimen(R.dimen.hp_page_margin)
            setPadding(pad, dimen(R.dimen.hp_page_top_padding), pad, dimen(R.dimen.hp_page_bottom_padding))
        }
        scrollView = NestedScrollView(context).apply {
            id = R.id.pageScroll
            isFillViewport = true
            clipToPadding = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            addView(content)
        }
        addView(scrollView)

        var hairlineShown = false
        scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val wantShown = scrollY > 0
            if (hairlineShown != wantShown) {
                hairlineShown = wantShown
                hairline.animate().cancel()
                hairline.animate().alpha(if (wantShown) 1f else 0f).setDuration(HAIRLINE_FADE_MS).start()
            }
        }

        // 根吃左右/顶部 systemBars；底部 inset 落到滚动区 paddingBottom，
        // clipToPadding=false 保证内容能滚进手势条区域、末行不被常驻遮挡。
        ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            bottomInset = bars.bottom
            val base = dimen(R.dimen.hp_page_bottom_padding)
            scrollView.setPadding(0, 0, 0, base + bars.bottom)
            insets
        }

        // 布局完成后按返回按钮边缘对称限制标题宽度（MainActivity.fitNavTitle 同款）。
        navBar.viewTreeObserver.addOnGlobalLayoutListener(navLayoutListener)
    }

    override fun onDetachedFromWindow() {
        if (navBar.viewTreeObserver.isAlive) {
            navBar.viewTreeObserver.removeOnGlobalLayoutListener(navLayoutListener)
        }
        super.onDetachedFromWindow()
    }

    fun setTitle(@StringRes titleRes: Int) {
        title.setText(titleRes)
        fitTitle()
    }

    fun setTitle(text: CharSequence) {
        title.text = text
        fitTitle()
    }

    /** Reserve both sides symmetrically so a long title never paints under the back button. */
    private fun fitTitle() {
        if (navBar.width <= 0) return
        val rtl = navBar.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val backVis = backButton.visibility == View.VISIBLE
        val key = (navBar.width.toLong() shl 40) xor
            (navBar.height.toLong() shl 28) xor
            ((if (backVis) backButton.right else -1).toLong() shl 14) xor
            ((if (backVis) backButton.left else -1).toLong() shl 1) xor
            (if (rtl) 1L else 0L)
        if (key == lastFitKey && title.maxWidth != Int.MAX_VALUE) return
        lastFitKey = key
        val edge = dimen(R.dimen.hp_page_margin)
        val back = if (backVis) {
            (if (rtl) navBar.width - backButton.left else backButton.right) + edge
        } else edge
        val width = (navBar.width - back * 2).coerceAtLeast(0)
        if (title.maxWidth != width) title.maxWidth = width
        expandBackTouchTarget(navBar, backButton)
    }

    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)

    internal companion object {
        private const val HAIRLINE_FADE_MS = 120L
        private const val MIN_TOUCH_TARGET_DP = 48f

        /** Keep the 44dp visual circle while expanding its clickable hit rect to at least 48x48dp. */
        internal fun expandBackTouchTarget(navBar: View, backButton: View) {
            if (backButton.visibility != View.VISIBLE || navBar.width <= 0 || navBar.height <= 0 ||
                backButton.width <= 0 || backButton.height <= 0) {
                navBar.touchDelegate = null
                return
            }
            val minTouch = (navBar.resources.displayMetrics.density * MIN_TOUCH_TARGET_DP).roundToInt()
            val hit = Rect()
            backButton.getHitRect(hit)
            val extraX = ((minTouch - hit.width()).coerceAtLeast(0) + 1) / 2
            val extraY = ((minTouch - hit.height()).coerceAtLeast(0) + 1) / 2
            hit.left = (hit.left - extraX).coerceAtLeast(0)
            hit.top = (hit.top - extraY).coerceAtLeast(0)
            hit.right = (hit.right + extraX).coerceAtMost(navBar.width)
            hit.bottom = (hit.bottom + extraY).coerceAtMost(navBar.height)
            navBar.touchDelegate = TouchDelegate(hit, backButton)
        }
    }
}
