package me.hyperpods.bridge.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * A one-line row whose children are measured and positioned from an explicit width list.
 *
 * 为什么需要它：模式行每帧都在改各格的 `layoutParams.width`，而 `requestLayout()` 会一路
 * 传到宿主（设置页那张很重的 MIUIX 卡片），每帧整卡重新测量/布局 —— 自适应展开时最明显。
 * 这里的行高与总宽在动画期间不变，所以可以**只在本行内部**重新测量/摆放子视图，
 * 不向宿主发 requestLayout；外观与之前逐格改宽度完全一致。
 */
internal class AnimatedCellRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private var cellWidths: IntArray? = null

    /** 静态路径：宽度变了就让整棵树上下一帧重排（每次状态变化最多一次）。 */
    fun setCellWidths(widths: IntArray) {
        val prev = cellWidths
        if (isLaidOut && !isLayoutRequested && prev != null && prev.contentEquals(widths)) return
        cellWidths = widths
        requestLayout()
    }

    /** 测量阶段：只记录宽度，行自己在本次 onMeasure 里使用。 */
    fun applyCellWidthsForMeasure(widths: IntArray) {
        cellWidths = widths
    }

    /** 动画帧：直接重新测量/摆放子视图并重绘，不触发宿主重排。 */
    fun setCellWidthsNow(widths: IntArray) {
        cellWidths = widths
        if (!isLaidOut || width <= 0 || widths.size != childCount) {
            requestLayout()
            return
        }
        measureAndPlace()
        invalidate()
    }

    /** 离开动画布局（如纵向堆叠）时交回默认 FrameLayout 行为。 */
    fun clearCellWidths() {
        if (cellWidths == null) return
        cellWidths = null
        requestLayout()
    }

    private fun measureAndPlace() {
        val widths = cellWidths ?: return
        if (widths.size != childCount) return
        val available = height - paddingTop - paddingBottom
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val w = widths[index].coerceAtLeast(0)
            val lp = child.layoutParams
            val heightSpec = if (lp.height == ViewGroup.LayoutParams.MATCH_PARENT)
                MeasureSpec.makeMeasureSpec(available.coerceAtLeast(0), MeasureSpec.EXACTLY)
            else MeasureSpec.makeMeasureSpec(available.coerceAtLeast(0), MeasureSpec.AT_MOST)
            child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), heightSpec)
            child.layout(paddingLeft, paddingTop, paddingLeft + w, paddingTop + child.measuredHeight)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widths = cellWidths
        if (widths == null || widths.size != childCount) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val available = if (heightMode == MeasureSpec.UNSPECIFIED) 0
            else (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        var maxChildHeight = 0
        var totalWidth = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val w = widths[index].coerceAtLeast(0)
            val lp = child.layoutParams
            // MATCH_PARENT 的格子拿到确定的槽高；需要换行的标签按内容量高度。
            val heightSpec = when {
                heightMode == MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                lp.height == ViewGroup.LayoutParams.MATCH_PARENT ->
                    MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY)
                else -> MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
            }
            child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), heightSpec)
            maxChildHeight = maxOf(maxChildHeight, child.measuredHeight)
            totalWidth += w
        }
        val measuredHeight = resolveSize(
            maxOf(maxChildHeight + paddingTop + paddingBottom, suggestedMinimumHeight), heightMeasureSpec)
        val measuredWidth = resolveSize(totalWidth + paddingLeft + paddingRight, widthMeasureSpec)
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val widths = cellWidths
        if (widths == null || widths.size != childCount) {
            super.onLayout(changed, left, top, right, bottom)
            return
        }
        // 水平位置由调用方的 translationX 表达（Apple 的移动选中胶囊也是这么做的）。
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val w = widths[index].coerceAtLeast(0)
            child.layout(paddingLeft, paddingTop, paddingLeft + w, paddingTop + child.measuredHeight)
        }
    }
}
