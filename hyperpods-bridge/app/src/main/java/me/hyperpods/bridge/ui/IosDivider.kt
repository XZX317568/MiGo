package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/**
 * iOS 的行间分隔线：0.33pt、从行内边距处起算（左缩进 16dp）、画在行顶部，**每一组的第一行不画**。
 *
 * 抽出来是因为现在有第二种行了（[IosOptionRow]，Apple 选项页里的带勾行）。
 * 以前这条线是"卡片负责加 View"或"每行各写一遍"，两种做法都出过问题：
 * 前者会在中间插行时多一条、后者会两边不一致。
 */
internal object IosDivider {

    fun newPaint(context: Context): Paint =
        Paint().apply { color = ContextCompat.getColor(context, R.color.hp_separator) }

    /**
     * 在行的 [Canvas] 上画自己顶部那条线；是父容器第一个子 View 时什么都不画。
     *
     * [startOffset] 给"行首有图标"的行用：官方（ipad-01 实测）分隔线从**标题左缘**起，
     * 不是卡片左缘 —— 带彩色图标的行如果把线画到图标下面，一眼就不像 iOS。
     */
    fun draw(view: View, canvas: Canvas, paint: Paint, startOffset: Float = 0f, endInset: Float = 0f) {
        val parent = view.parent as? ViewGroup ?: return
        if ((0 until parent.indexOfChild(view)).none { parent.getChildAt(it).visibility == View.VISIBLE }) return
        if (view.width <= 0) return
        val hairline = view.resources.getDimension(R.dimen.hp_separator_height)
        val start = view.paddingLeft + startOffset
        canvas.drawRect(start, 0f, view.width - endInset, hairline, paint)
    }
}
