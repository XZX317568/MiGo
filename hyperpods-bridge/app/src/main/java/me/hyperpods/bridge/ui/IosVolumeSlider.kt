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
    private val speakerTrackIcons = arrayOf(
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_mute)?.mutate(),
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_low)?.mutate(),
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_mid)?.mutate(),
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_high)?.mutate()
    )
    private val speakerFillIcons = arrayOf(
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_mute)?.mutate(),
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_low)?.mutate(),
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_mid)?.mutate(),
        ContextCompat.getDrawable(context, R.drawable.hp_ios_ic_volume_high)?.mutate()
    )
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
        val onTrack = ContextCompat.getColor(context, R.color.hp_volume_glyph_on_track)
        val onFill = ContextCompat.getColor(context, R.color.hp_volume_glyph_on_fill)
        speakerTrackIcons.forEach { it?.setTint(onTrack) }
        speakerFillIcons.forEach { it?.setTint(onFill) }
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        bounds.set(0f, 0f, width.toFloat(), height.toFloat())
        val radius = height / 2f
        val size = resources.getDimensionPixelSize(R.dimen.hp_volume_row_icon)
        val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - inset - size else inset
        val top = (height - size) / 2
        val level = volumeIconLevel(progress, max)
        val trackIcon = speakerTrackIcons[level]
        val fillIcon = speakerFillIcons[level]
        val filled = width * progress.toFloat() / max.coerceAtLeast(1)

        // 轨道 + 未填充区图标（静音时在深色轨道上依然清晰可辨）
        paint.color = trackColor
        canvas.drawRoundRect(bounds, radius, radius, paint)
        trackIcon?.setBounds(left, top, left + size, top + size)
        trackIcon?.draw(canvas)

        // 填充区 + 同位裁剪高对比度图标（滑动经过图标时无缝变色）
        clip.reset()
        clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        if (layoutDirection == LAYOUT_DIRECTION_RTL) {
            canvas.clipRect(width - filled, 0f, width.toFloat(), height.toFloat())
        } else {
            canvas.clipRect(0f, 0f, filled, height.toFloat())
        }
        paint.color = fillColor
        canvas.drawRect(bounds, paint)
        fillIcon?.setBounds(left, top, left + size, top + size)
        fillIcon?.draw(canvas)
        canvas.restore()
    }

    companion object {
        /** 0 = 静音（×），1 = 低音量（1 道波），2 = 中音量（2 道波），3 = 高音量（3 道波）。 */
        internal fun volumeIconLevel(progress: Int, max: Int): Int {
            if (max <= 0 || progress <= 0) return 0
            val fraction = progress.toFloat() / max.toFloat()
            return when {
                fraction <= 1f / 3f -> 1
                fraction <= 2f / 3f -> 2
                else -> 3
            }
        }
    }
}
