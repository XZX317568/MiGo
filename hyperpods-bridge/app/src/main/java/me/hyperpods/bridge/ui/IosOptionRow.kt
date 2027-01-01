package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import android.content.res.ColorStateList
import me.hyperpods.bridge.R

/**
 * Apple「单选 / 多选页」里的一行：左边可选图标，中间标题（可带副标题），右边选中对勾
 * （未选中**什么都不显示**，不是灰勾）。
 *
 * 为什么单独一个类：这一行的状态由页面自己管（点一下 = 写一次 + 可能退回上一页），
 * 不需要跟 AIDL 总线同步，硬塞进 [IosRow] 的状态机会让那个类更绕。
 */
class IosOptionRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val iconView = ImageView(context)
    private val titleView = TextView(context, null, 0, R.style.HpText_Body)
    private val subtitleView = TextView(context, null, 0, R.style.HpText_Footnote)
    private val checkView = ImageView(context)
    private val dividerPaint: Paint = IosDivider.newPaint(context)
    private var representsChoice = true
    private var appearanceReady = false

    /** 点这一行要干什么（页面负责写值 / 切换选中 / 返回）。 */
    /** @return true = 这次选择真的被接受了（宿主据此决定是否给"成功"反馈）。 */
    var onSelected: (() -> Boolean)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        val padH = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        val padV = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
        setPadding(padH, padV, padH, padV)
        setBackgroundResource(R.drawable.hp_ios_option_row_bg)
        isClickable = true
        isFocusable = true

        val iconSize = resources.getDimensionPixelSize(R.dimen.hp_row_icon)
        iconView.layoutParams = LayoutParams(iconSize, iconSize).apply {
            marginEnd = resources.getDimensionPixelSize(R.dimen.hp_row_icon_gap)
        }
        iconView.visibility = GONE
        iconView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(iconView)

        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        subtitleView.visibility = GONE
        column.addView(
            subtitleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = resources.getDimensionPixelSize(R.dimen.hp_row_subtitle_gap)
            }
        )
        addView(column)

        checkView.setImageResource(R.drawable.hp_ios_check)
        checkView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        checkView.visibility = INVISIBLE
        addView(checkView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            // 先回调、成功了再震动：原来无条件先震，而宿主在"绑定后到下一次状态广播之间断连/换型号"
            // 时会直接失败（页面不关、勾不上）—— 用户感到的却是"成功"的震感，且没有任何提示。
            val accepted = onSelected?.invoke() ?: false
            if (accepted) performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        }
        appearanceReady = true
        updateAppearance()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (appearanceReady) updateAppearance()
    }

    private fun updateAppearance() {
        titleView.setTextColor(ContextCompat.getColor(context,
            if (isSelected || !representsChoice) R.color.hp_action_text else R.color.hp_text_primary))
        titleView.typeface = android.graphics.Typeface.create(
            if (isSelected || !representsChoice) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        // Values/status remain readable. Only the non-operable glyphs lose emphasis.
        checkView.alpha = if (isEnabled) 1f else .35f
        iconView.alpha = if (isEnabled) 1f else .35f
    }

    fun bind(
        title: CharSequence,
        checked: Boolean,
        subtitle: CharSequence? = null,
        iconRes: Int = 0,
        iconTint: Int = 0
    ) {
        representsChoice = true
        titleView.text = title
        if (subtitle.isNullOrEmpty()) {
            subtitleView.visibility = GONE
        } else {
            subtitleView.text = subtitle
            subtitleView.visibility = VISIBLE
        }
        if (iconRes != 0) {
            iconView.setImageResource(iconRes)
            if (iconTint != 0) {
                ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(iconTint))
            } else {
                ImageViewCompat.setImageTintList(iconView, null)
            }
            iconView.visibility = VISIBLE
        } else {
            iconView.visibility = GONE
        }
        checkView.visibility = if (checked) VISIBLE else INVISIBLE
        isSelected = checked
        // One target includes the meaning of the option, not only its short title.
        contentDescription = listOfNotNull(title.toString(), subtitle?.toString()?.takeIf { it.isNotBlank() })
            .joinToString("，")
        updateAppearance()
    }

    /** Update only check state without touching an attached application icon or triggering relayout. */
    fun setCheckedOnly(checked: Boolean) {
        val wantVis = if (checked) VISIBLE else INVISIBLE
        if (checkView.visibility != wantVis) checkView.visibility = wantVis
        if (isSelected != checked) isSelected = checked
    }

    /** Navigation and one-off operations use button semantics while keeping the same row style. */
    fun bindAction(title: CharSequence, subtitle: CharSequence? = null) {
        bind(title, checked = false, subtitle = subtitle)
        representsChoice = false
        updateAppearance()
    }

    override fun performClick(): Boolean = isEnabled && super.performClick()

    /** Installed application icons retain their original colours. Call after bind(). */
    fun setApplicationIcon(icon: android.graphics.drawable.Drawable?) {
        ImageViewCompat.setImageTintList(iconView, null)
        iconView.setImageDrawable(icon)
        iconView.visibility = if (icon == null) GONE else VISIBLE
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        // CheckedTextView supports both the single-choice and multiple-choice consumers.
        info.className = if (representsChoice) android.widget.CheckedTextView::class.java.name
            else android.widget.Button::class.java.name
        info.isCheckable = representsChoice
        info.isChecked = representsChoice && isSelected
        info.isEnabled = isEnabled
        info.isClickable = isEnabled
        info.contentDescription = contentDescription
    }

    override fun dispatchDraw(canvas: Canvas) {
        val iconOffset = if (iconView.visibility == VISIBLE) {
            iconView.width + (iconView.layoutParams as LayoutParams).marginEnd
        } else 0
        IosDivider.draw(this, canvas, dividerPaint, iconOffset.toFloat(), paddingRight.toFloat())
        super.dispatchDraw(canvas)
    }
}
