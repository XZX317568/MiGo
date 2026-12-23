package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import androidx.core.content.ContextCompat

/** Colored rounded-square icon tiles (Apple grouped-list style): tinted tile + white glyph. */
internal object IconTile {

    fun create(context: Context, iconRes: Int, colorRes: Int, sizePx: Int): ImageView =
        createWithColor(context, iconRes, ContextCompat.getColor(context, colorRes), sizePx)

    fun createWithColor(context: Context, iconRes: Int, color: Int, sizePx: Int): ImageView =
        ImageView(context).apply {
            setImageResource(iconRes)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sizePx * .25f
                setColor(color)
            }
            setColorFilter(Color.WHITE)
            val inset = (sizePx * .2f).toInt()
            setPadding(inset, inset, inset, inset)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    fun gradient(context: Context, startRes: Int, endRes: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ContextCompat.getColor(context, startRes), ContextCompat.getColor(context, endRes))).apply {
            cornerRadius = radiusPx.toFloat()
        }
}
