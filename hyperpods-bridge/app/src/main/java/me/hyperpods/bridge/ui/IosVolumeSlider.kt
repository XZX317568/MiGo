package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/**
 * A filled capsule, with AppCompatSeekBar's keyboard, touch and accessibility semantics.
 *
 * 基类用 androidx 的 AppCompatSeekBar（lint AppCompatCustomView：自定义控件不得直接继承
 * android.widget.* 控件；app/build.gradle.kts:118-121 是 abortOnError=true，这条 Error 会拦住构建）。
 * AppCompatSeekBar 本身继承 android.widget.SeekBar，键盘/触摸/无障碍语义不变；整条滑杆的画法
 * 由下面的 onDraw 全权接管（改动前后都不调 super.onDraw），所以观感与行为都不变。
 *
 * 三个构造都暴露（@JvmOverloads）：代码 new（IosRow.kt:349，当前唯一用法）与布局 XML inflate
 * 都能用。此前只有 (Context) 一个构造 —— 一旦有人在 layout 里引用这个类，inflate 会
 * NoSuchMethodException（OI-H22「App 启动崩」的典型成因），现在不会了。
 * 全仓 grep：IosVolumeSlider 只有本文件与 IosRow.kt:349 两处，没有任何 layout 引用。
 */
class IosVolumeSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatSeekBar(context, attrs, defStyleAttr) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = RectF()
    private val clip = Path()
    private val speaker = ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume)?.mutate()
    private val trackColor = ContextCompat.getColor(context, R.color.hp_volume_track)
    private val fillColor = ContextCompat.getColor(context, R.color.hp_volume_fill)

    init {
        thumb = null
        progressDrawable = null
        background = null
        setPadding(0, 0, 0, 0)
        thumbOffset = 0
        minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_volume_row_min_height)
        contentDescription = context.getString(R.string.row_volume)
        speaker?.setTint(ContextCompat.getColor(context, R.color.hp_volume_glyph))
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        bounds.set(0f, 0f, width.toFloat(), height.toFloat())
        val radius = height / 2f
        paint.color = trackColor
        canvas.drawRoundRect(bounds, radius, radius, paint)
        clip.reset()
        clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        paint.color = fillColor
        val filled = width * progress.toFloat() / max.coerceAtLeast(1)
        if (layoutDirection == LAYOUT_DIRECTION_RTL) {
            canvas.drawRect(width - filled, 0f, width.toFloat(), height.toFloat(), paint)
        } else canvas.drawRect(0f, 0f, filled, height.toFloat(), paint)
        canvas.restore()
        val size = resources.getDimensionPixelSize(R.dimen.hp_volume_row_icon)
        val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - inset - size else inset
        speaker?.setBounds(left, (height - size) / 2, left + size, (height + size) / 2)
        speaker?.draw(canvas)
    }
}
