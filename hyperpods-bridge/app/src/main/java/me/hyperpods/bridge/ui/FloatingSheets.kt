package me.hyperpods.bridge.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.text.LineBreaker
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.bottomsheet.BottomSheetDialog
import me.hyperpods.bridge.R

private class FloatingBottomSheetDialog(context: Context, theme: Int) : BottomSheetDialog(context, theme) {
    private var externalDismissListener: DialogInterface.OnDismissListener? = null
    private var internalDismiss: (() -> Unit)? = null

    init {
        super.setOnDismissListener { d ->
            runInternalDismiss()
            externalDismissListener?.onDismiss(d)
        }
    }

    fun doOnInternalDismiss(action: () -> Unit) {
        internalDismiss = action
    }

    private fun runInternalDismiss() {
        val action = internalDismiss ?: return
        internalDismiss = null
        action()
    }

    override fun onStop() {
        runInternalDismiss()
        super.onStop()
    }

    override fun setOnDismissListener(listener: DialogInterface.OnDismissListener?) {
        externalDismissListener = listener
    }
}

private fun Context.findLifecycleOwner(): LifecycleOwner? {
    var current: Context? = this
    while (current != null) {
        if (current is LifecycleOwner) return current
        val next = (current as? ContextWrapper)?.baseContext
        if (next === current) return null
        current = next
    }
    return null
}

private fun showFloatingSheet(context: Context, dialog: FloatingBottomSheetDialog, root: View) {
    val owner = context.findLifecycleOwner()
    if (owner != null && owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
    dialog.setContentView(root)
    dialog.show()
    configureFloatingSheet(dialog, root)
    if (owner != null && dialog.isShowing) {
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                owner.lifecycle.removeObserver(this)
                if (dialog.isShowing) dialog.dismiss()
            }
        }
        owner.lifecycle.addObserver(observer)
        dialog.doOnInternalDismiss {
            owner.lifecycle.removeObserver(observer)
        }
    }
}

/**
 * 悬浮弹窗面板容器：内容短时自适应高度，列表过长或系统超大字体时自动压缩 [scroller] 区域，
 * 确保底部操作按钮始终可见可点，不被顶出屏幕外。
 */
internal class FloatingSheetPanel(context: Context) : LinearLayout(context) {
    var scroller: View? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val scrollView = scroller
        if (hMode == MeasureSpec.UNSPECIFIED || scrollView == null || scrollView.visibility == View.GONE) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val freeHeightSpec = MeasureSpec.makeMeasureSpec(hSize, MeasureSpec.AT_MOST)
        var fixedHeight = paddingTop + paddingBottom
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child === scrollView || child.visibility == View.GONE) continue
            measureChildWithMargins(child, widthMeasureSpec, 0, freeHeightSpec, 0)
            val lp = child.layoutParams as MarginLayoutParams
            fixedHeight += child.measuredHeight + lp.topMargin + lp.bottomMargin
        }
        val scrollerLp = scrollView.layoutParams as MarginLayoutParams
        val scrollerWidth = (contentWidth - scrollerLp.leftMargin - scrollerLp.rightMargin).coerceAtLeast(0)
        val avail = (hSize - fixedHeight - scrollerLp.topMargin - scrollerLp.bottomMargin).coerceAtLeast(0)
        scrollView.measure(
            MeasureSpec.makeMeasureSpec(scrollerWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
        )
        val totalHeight = (fixedHeight + scrollView.measuredHeight + scrollerLp.topMargin + scrollerLp.bottomMargin)
            .coerceAtMost(hSize)
        setMeasuredDimension(width, if (hMode == MeasureSpec.EXACTLY) hSize else totalHeight)
    }
}

/** Shared iOS-style 32dp floating bottom sheet helpers for pickers and confirmations. */
internal fun showFloatingChoiceSheet(
    context: Context,
    titleRes: Int,
    items: List<String>,
    onSelect: (Int) -> Unit,
): BottomSheetDialog {
    val dialog = FloatingBottomSheetDialog(context, R.style.HpFloatingBottomSheetDialog)
    val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density + .5f).toInt()
    fun dpf(v: Float) = v * density
    fun shape(fill: Int, radius: Float) = GradientDrawable().apply {
        setColor(context.getColor(fill))
        cornerRadius = radius
    }
    fun ripple(fill: Int, radius: Float) = RippleDrawable(
        ColorStateList.valueOf(context.getColor(R.color.hp_press_highlight)),
        shape(fill, radius),
        shape(fill, radius),
    )

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        background = null
    }
    val panel = FloatingSheetPanel(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = true
        clipToOutline = true
        elevation = 0f
        background = shape(R.color.hp_card_bg, context.resources.getDimension(R.dimen.hp_update_sheet_radius))
    }
    root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        setMargins(dp(10), 0, dp(10), dp(10))
    })

    // Grabber.
    panel.addView(View(context).apply {
        background = shape(R.color.hp_label3, dpf(2f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        topMargin = dp(8)
    })

    // Header.
    val closeSlot = FrameLayout(context).apply {
        addView(ImageView(context).apply {
            setImageResource(R.drawable.hp_update_close)
            background = shape(R.color.hp_segment_bg, dpf(16f))
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
        addView(ImageButton(context).apply {
            background = RippleDrawable(
                ColorStateList.valueOf(context.getColor(R.color.hp_press_highlight)),
                null,
                shape(R.color.hp_card_bg, dpf(24f)),
            )
            contentDescription = context.getString(R.string.update_close)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                dialog.dismiss()
            }
        }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
    }
    panel.addView(LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(4), dp(10), dp(4))
        addView(TextView(context, null, 0, R.style.HpText_Title3).apply {
            setText(titleRes)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(closeSlot, LinearLayout.LayoutParams(dp(48), dp(48)))
    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

    val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(6), dp(20), dp(10))
    }
    val group = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = true
        clipToOutline = true
        background = shape(R.color.hp_segment_bg, dpf(18f))
    }
    items.forEachIndexed { idx, label ->
        val row = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                if (idx > 0) IosDivider.draw(this, canvas, dividerPaint, endInset = dpf(16f))
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(50)
            isClickable = true
            isFocusable = true
            setWillNotDraw(idx == 0)
            setBackgroundResource(R.drawable.hp_ios_row_bg)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(TextView(context, null, 0, R.style.HpText_Body).apply {
                text = label
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                dialog.dismiss()
                onSelect(idx)
            }
        }
        group.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    list.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    val scroller = NestedScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(list, MATCH_PARENT, WRAP_CONTENT)
    }
    panel.scroller = scroller
    panel.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

    val cancel = android.widget.Button(context, null, 0, R.style.HpText_Body).apply {
        tag = "floating-choice-cancel"
        setText(android.R.string.cancel)
        isAllCaps = false
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = ripple(R.color.hp_segment_bg, context.resources.getDimension(R.dimen.hp_pill_radius))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dialog.dismiss()
        }
    }
    panel.addView(cancel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        setMargins(dp(20), dp(4), dp(20), dp(14))
    })

    showFloatingSheet(context, dialog, root)
    return dialog
}

internal fun showFloatingConfirmSheet(
    context: Context,
    titleRes: Int,
    messageRes: Int,
    confirmRes: Int,
    onConfirm: () -> Unit,
): BottomSheetDialog = showFloatingConfirmSheet(
    context = context,
    titleRes = titleRes,
    messageRes = messageRes,
    confirmRes = confirmRes,
    dismissOnConfirm = true,
) { _ -> onConfirm() }

internal fun showFloatingConfirmSheet(
    context: Context,
    titleRes: Int,
    messageRes: Int,
    confirmRes: Int,
    dismissOnConfirm: Boolean,
    onConfirm: (BottomSheetDialog) -> Unit,
): BottomSheetDialog {
    val dialog = FloatingBottomSheetDialog(context, R.style.HpFloatingBottomSheetDialog)
    val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density + .5f).toInt()
    fun dpf(v: Float) = v * density
    fun shape(fill: Int, radius: Float) = GradientDrawable().apply {
        setColor(context.getColor(fill))
        cornerRadius = radius
    }
    fun ripple(fill: Int, radius: Float) = RippleDrawable(
        ColorStateList.valueOf(context.getColor(R.color.hp_press_highlight)),
        shape(fill, radius),
        shape(fill, radius),
    )

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        background = null
    }
    val panel = FloatingSheetPanel(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = true
        clipToOutline = true
        elevation = 0f
        setPadding(dp(20), dp(8), dp(20), dp(14))
        background = shape(R.color.hp_card_bg, context.resources.getDimension(R.dimen.hp_update_sheet_radius))
    }
    root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        setMargins(dp(10), 0, dp(10), dp(10))
    })

    panel.addView(View(context).apply {
        background = shape(R.color.hp_label3, dpf(2f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
    })
    val messageBody = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context, null, 0, R.style.HpText_Title3).apply {
            setText(titleRes)
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        addView(TextView(context, null, 0, R.style.HpText_Subheadline).apply {
            setText(messageRes)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.28f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }
    val scroller = NestedScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(messageBody, MATCH_PARENT, WRAP_CONTENT)
    }
    panel.scroller = scroller
    panel.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

    val confirmBtn = android.widget.Button(context, null, 0, R.style.HpText_Body).apply {
        tag = "floating-confirm-positive"
        setText(confirmRes)
        isAllCaps = false
        gravity = Gravity.CENTER
        minHeight = dp(50)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(context.getColor(android.R.color.white))
        background = ripple(R.color.hp_enhancement_primary, context.resources.getDimension(R.dimen.hp_pill_radius))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (dismissOnConfirm) dialog.dismiss()
            onConfirm(dialog)
        }
    }
    val cancelBtn = android.widget.Button(context, null, 0, R.style.HpText_Body).apply {
        tag = "floating-confirm-negative"
        setText(android.R.string.cancel)
        isAllCaps = false
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = ripple(R.color.hp_segment_bg, context.resources.getDimension(R.dimen.hp_pill_radius))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dialog.dismiss()
        }
    }
    panel.addView(confirmBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(18) })
    panel.addView(cancelBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

    showFloatingSheet(context, dialog, root)
    return dialog
}

internal fun showFloatingInfoSheet(
    context: Context,
    titleRes: Int,
    message: CharSequence,
    buttonRes: Int = android.R.string.ok,
    centerMessage: Boolean = true,
): BottomSheetDialog {
    val dialog = FloatingBottomSheetDialog(context, R.style.HpFloatingBottomSheetDialog)
    val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density + .5f).toInt()
    fun dpf(v: Float) = v * density
    fun shape(fill: Int, radius: Float) = GradientDrawable().apply {
        setColor(context.getColor(fill))
        cornerRadius = radius
    }
    fun ripple(fill: Int, radius: Float) = RippleDrawable(
        ColorStateList.valueOf(context.getColor(R.color.hp_press_highlight)),
        shape(fill, radius),
        shape(fill, radius),
    )

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        background = null
    }
    val panel = FloatingSheetPanel(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = true
        clipToOutline = true
        elevation = 0f
        setPadding(dp(20), dp(8), dp(20), dp(14))
        background = shape(R.color.hp_card_bg, context.resources.getDimension(R.dimen.hp_update_sheet_radius))
    }
    root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        setMargins(dp(10), 0, dp(10), dp(10))
    })

    panel.addView(View(context).apply {
        background = shape(R.color.hp_label3, dpf(2f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
    })
    val messageBody = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context, null, 0, R.style.HpText_Title3).apply {
            setText(titleRes)
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        addView(TextView(context, null, 0, R.style.HpText_Subheadline).apply {
            tag = "floating-info-message"
            text = message
            gravity = if (centerMessage) Gravity.CENTER else Gravity.START
            setLineSpacing(0f, 1.3f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
    }
    val scroller = NestedScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(messageBody, MATCH_PARENT, WRAP_CONTENT)
    }
    panel.scroller = scroller
    panel.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

    val closeBtn = android.widget.Button(context, null, 0, R.style.HpText_Body).apply {
        tag = "floating-info-close"
        setText(buttonRes)
        isAllCaps = false
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = ripple(R.color.hp_segment_bg, context.resources.getDimension(R.dimen.hp_pill_radius))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dialog.dismiss()
        }
    }
    panel.addView(closeBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(18) })

    showFloatingSheet(context, dialog, root)
    return dialog
}

internal class DiagnosticIssuesSheet(
    val dialog: BottomSheetDialog,
    val update: (DiagnosticReport) -> Unit,
)

/**
 * Floating bottom sheet shown after a health-score scan finds missing/actionable items.
 * Lists ONLY the items that need user action, with one-tap fix buttons and live refresh on return.
 */
internal fun showDiagnosticIssuesSheet(
    context: Context,
    initial: DiagnosticReport,
    onAction: (DiagnosticAction) -> Unit,
    onRepairAll: () -> Unit,
): DiagnosticIssuesSheet {
    val dialog = FloatingBottomSheetDialog(context, R.style.HpFloatingBottomSheetDialog)
    val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density + .5f).toInt()
    fun dpf(v: Float) = v * density
    fun shape(fill: Int, radius: Float, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(context.getColor(fill))
        cornerRadius = radius
        if (strokeColor != null) setStroke(maxOf(1, dp(1)), context.getColor(strokeColor))
    }
    fun ripple(fill: Int, radius: Float, strokeColor: Int? = null) = RippleDrawable(
        ColorStateList.valueOf(context.getColor(R.color.hp_press_highlight)),
        shape(fill, radius, strokeColor),
        shape(fill, radius),
    )

    val stackedRow = context.resources.configuration.screenWidthDp < 360 ||
        context.resources.configuration.fontScale > 1.3f

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        background = null
    }
    val panel = FloatingSheetPanel(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = true
        clipToOutline = true
        elevation = 0f
        setPadding(dp(20), dp(8), dp(20), dp(14))
        background = shape(R.color.hp_card_bg, context.resources.getDimension(R.dimen.hp_update_sheet_radius))
    }
    root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        setMargins(dp(10), 0, dp(10), dp(10))
    })

    panel.addView(View(context).apply {
        background = shape(R.color.hp_label3, dpf(2f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
    })

    val scorePill = TextView(context, null, 0, R.style.HpText_Footnote).apply {
        tag = "diag-sheet-score"
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setSingleLine(false)
        ellipsize = null
        setPadding(dp(11), dp(4), dp(11), dp(4))
    }
    val titleView = TextView(context, null, 0, R.style.HpText_Title3).apply {
        tag = "diag-sheet-title"
        isAccessibilityHeading = true
        setSingleLine(false)
        ellipsize = null
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }
    val headerRow = LinearLayout(context).apply {
        orientation = if (stackedRow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = if (stackedRow) Gravity.START else Gravity.CENTER_VERTICAL
        addView(titleView, LinearLayout.LayoutParams(
            if (stackedRow) MATCH_PARENT else 0,
            WRAP_CONTENT,
            if (stackedRow) 0f else 1f,
        ))
        addView(scorePill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            if (stackedRow) topMargin = dp(6) else marginStart = dp(8)
        })
    }
    panel.addView(headerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(14)
    })

    val subtitleView = TextView(context, null, 0, R.style.HpText_Footnote).apply {
        setText(R.string.diag_sheet_subtitle)
        setTextColor(context.getColor(R.color.hp_label2))
        setSingleLine(false)
        ellipsize = null
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }
    panel.addView(subtitleView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(5)
    })

    val listBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        tag = "diag-sheet-list"
        background = shape(R.color.hp_diag_surface_inset, dpf(18f))
        clipToOutline = true
    }
    val scroller = NestedScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(listBox, MATCH_PARENT, WRAP_CONTENT)
    }
    panel.scroller = scroller
    panel.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(14)
    })

    val repairBtn = android.widget.Button(context, null, 0, R.style.HpText_Body).apply {
        tag = "diag-sheet-repair"
        setText(R.string.diag_repair)
        isAllCaps = false
        setSingleLine(false)
        ellipsize = null
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(context.getColor(android.R.color.white))
        background = ripple(R.color.hp_enhancement_primary, context.resources.getDimension(R.dimen.hp_pill_radius))
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dialog.dismiss()
            onRepairAll()
        }
    }
    val closeBtn = android.widget.Button(context, null, 0, R.style.HpText_Body).apply {
        tag = "diag-sheet-close"
        setText(R.string.diag_sheet_done)
        isAllCaps = false
        setSingleLine(false)
        ellipsize = null
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(context.getColor(R.color.hp_label))
        background = ripple(R.color.hp_segment_bg, dpf(24f))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dialog.dismiss()
        }
    }
    panel.addView(repairBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(16)
    })
    panel.addView(closeBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(8)
    })

    fun bind(report: DiagnosticReport) {
        val missing = report.missingItems
        val score = report.score ?: 0
        titleView.text = context.getString(R.string.diag_sheet_title, missing.size)
        scorePill.text = context.getString(R.string.diag_sheet_score_pill, score)
        val (pillBgRes, pillTextRes) = DiagnosticCopy.scorePillColors(score)
        scorePill.setTextColor(context.getColor(pillTextRes))
        scorePill.background = shape(pillBgRes, dpf(12f))
        repairBtn.visibility = if (report.canRepair) View.VISIBLE else View.GONE
        repairBtn.isEnabled = !report.busy && report.canRepair
        repairBtn.alpha = if (repairBtn.isEnabled) 1f else 0.5f

        listBox.removeAllViews()
        val iconSize = dp(28)
        val iconGap = dp(12)
        val rowPadH = dp(14)
        val dividerInset = (iconSize + iconGap).toFloat()
        for ((index, item) in missing.withIndex()) {
            val row = object : LinearLayout(context) {
                private val dividerPaint = IosDivider.newPaint(context)
                override fun dispatchDraw(canvas: android.graphics.Canvas) {
                    IosDivider.draw(this, canvas, dividerPaint, startOffset = dividerInset, endInset = rowPadH.toFloat())
                    super.dispatchDraw(canvas)
                }
            }.apply {
                tag = "diag-sheet-row-${item.kind.name.lowercase()}"
                orientation = if (stackedRow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (stackedRow) Gravity.START else Gravity.CENTER_VERTICAL
                setPadding(rowPadH, dp(13), rowPadH, dp(13))
                setWillNotDraw(false)
            }
            val iconView = android.widget.ImageView(context).apply {
                setImageResource(DiagnosticCopy.iconRes(item.kind))
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val penalty = DiagnosticReport.penaltyFor(item)
            val titleRow = LinearLayout(context).apply {
                orientation = if (stackedRow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (stackedRow) Gravity.START else Gravity.CENTER_VERTICAL
                val nameView = TextView(context, null, 0, R.style.HpText_Body).apply {
                    setText(DiagnosticCopy.titleRes(item))
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setSingleLine(false)
                    ellipsize = null
                    breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
                }
                addView(nameView, LinearLayout.LayoutParams(
                    if (stackedRow) MATCH_PARENT else 0,
                    WRAP_CONTENT,
                    if (stackedRow) 0f else 1f,
                ))
                if (penalty > 0) {
                    val isSevere = item.level == DiagnosticLevel.ISSUE && penalty >= 25
                    val penaltyBg = if (isSevere) R.color.hp_pill_red_bg else R.color.hp_pill_orange_bg
                    val penaltyText = if (isSevere) R.color.hp_pill_red_text else R.color.hp_pill_orange_text
                    val penaltyBadge = TextView(context, null, 0, R.style.HpText_Caption).apply {
                        tag = "diag-sheet-penalty-${item.kind.name.lowercase()}"
                        text = context.getString(R.string.diag_sheet_penalty_fmt, penalty)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setSingleLine(false)
                        ellipsize = null
                        setTextColor(context.getColor(penaltyText))
                        setPadding(dp(7), dp(2), dp(7), dp(2))
                        background = shape(penaltyBg, dpf(9f))
                    }
                    addView(penaltyBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        if (stackedRow) topMargin = dp(4) else marginStart = dp(6)
                    })
                }
            }
            val descView = TextView(context, null, 0, R.style.HpText_Footnote).apply {
                text = DiagnosticCopy.detailText(context, item)
                setTextColor(context.getColor(R.color.hp_label2))
                setSingleLine(false)
                ellipsize = null
                breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(descView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(3)
                })
            }
            val infoRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(iconView, LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    marginEnd = iconGap
                })
                addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            row.addView(infoRow, LinearLayout.LayoutParams(
                if (stackedRow) MATCH_PARENT else 0,
                WRAP_CONTENT,
                if (stackedRow) 0f else 1f,
            ))
            DiagnosticCopy.shortActionLabel(item)?.let { caption ->
                val isTop = index == 0
                val btn = android.widget.Button(context, null, 0, R.style.HpText_Footnote).apply {
                    tag = "diag-sheet-action-${item.kind.name.lowercase()}"
                    setText(caption)
                    isAllCaps = false
                    setSingleLine(false)
                    ellipsize = null
                    breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
                    gravity = Gravity.CENTER
                    minWidth = dp(74)
                    minHeight = dp(40)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    stateListAnimator = null
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(context.getColorStateList(if (isTop) android.R.color.white else R.color.hp_action_text))
                    background = if (isTop) {
                        ripple(R.color.hp_enhancement_primary, dpf(20f))
                    } else {
                        ripple(R.color.hp_diag_row_action_bg, dpf(20f), R.color.hp_diag_row_action_stroke)
                    }
                    isEnabled = !report.busy
                    alpha = if (report.busy) 0.5f else 1f
                    contentDescription = context.getString(
                        R.string.diag_action_target,
                        context.getString(caption),
                        context.getString(DiagnosticCopy.titleRes(item)),
                    )
                    setOnClickListener {
                        if (!isEnabled) return@setOnClickListener
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        if (item.action == DiagnosticAction.RECONNECT ||
                            item.action == DiagnosticAction.CHECK_WIDGET ||
                            item.action == DiagnosticAction.ENHANCEMENTS) {
                            dialog.dismiss()
                        }
                        onAction(item.action)
                    }
                }
                row.addView(btn, LinearLayout.LayoutParams(
                    if (stackedRow) MATCH_PARENT else WRAP_CONTENT,
                    WRAP_CONTENT,
                ).apply {
                    if (stackedRow) topMargin = dp(10) else marginStart = dp(10)
                })
            }
            listBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    bind(initial)
    showFloatingSheet(context, dialog, root)
    return DiagnosticIssuesSheet(dialog, ::bind)
}
