package me.hyperpods.bridge.xposed

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import kotlin.math.ceil

/** The native 130-unit night icon, inset into the same 162-unit halo as transparency. */
internal class SelectedModeRingDrawable(
    private val icon: Drawable,
    color: Int
) : Drawable() {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
    }

    override fun draw(canvas: Canvas) {
        val scale = minOf(bounds.width(), bounds.height()) / 162f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val radius = 65f * scale
        icon.setBounds(
            (cx - radius).toInt(), (cy - radius).toInt(),
            (cx + radius).toInt(), (cy + radius).toInt()
        )
        icon.draw(canvas)
        ring.strokeWidth = 8f * scale
        canvas.drawCircle(cx, cy, 77f * scale, ring)
    }

    override fun getIntrinsicWidth(): Int = ceil(icon.intrinsicWidth * 162f / 130f).toInt()
    override fun getIntrinsicHeight(): Int = ceil(icon.intrinsicHeight * 162f / 130f).toInt()

    override fun setAlpha(alpha: Int) {
        icon.alpha = alpha
        ring.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        icon.colorFilter = colorFilter
        ring.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
