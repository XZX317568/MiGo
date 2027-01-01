package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.R

/** Short values take only their measured width; long pairs stack without shrinking or ellipses. */
internal open class MeasuredValueRow(context: Context, private val title: TextView, private val value: TextView) : LinearLayout(context) {
    private val divider = IosDivider.newPaint(context)
    private val gap = resources.getDimensionPixelSize(R.dimen.hp_row_trailing_gap)
    private var stacked: Boolean? = null
    init {
        minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        val pad = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
        setPadding(0, pad, 0, pad)
        title.ellipsize = null; value.ellipsize = null
        title.maxLines = Int.MAX_VALUE; value.maxLines = Int.MAX_VALUE
        title.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        addView(title); addView(value)
        setWillNotDraw(false)
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        title.measure(free, free); value.measure(free, free)
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        configureOrientation(width, title.measuredWidth + value.measuredWidth + gap,
            MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED)
        val wantStack = orientation == VERTICAL
        if (stacked != wantStack) {
            stacked = wantStack
            gravity = if (wantStack) Gravity.START else Gravity.CENTER_VERTICAL
            title.layoutParams = if (wantStack) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f)
            value.layoutParams = if (wantStack) LayoutParams(-1, -2).apply {
                topMargin = resources.getDimensionPixelSize(R.dimen.hp_row_subtitle_gap)
            } else LayoutParams(-2, -2).apply { marginStart = gap }
            value.gravity = if (wantStack) Gravity.START else Gravity.END
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
    protected open fun configureOrientation(available: Int, required: Int, bounded: Boolean) {
        orientation = if (bounded && required > available) VERTICAL else HORIZONTAL
    }
    override fun dispatchDraw(canvas: Canvas) {
        IosDivider.draw(this, canvas, divider)
        super.dispatchDraw(canvas)
    }
}
