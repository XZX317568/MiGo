package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/** Reference battery rings for the hero; capsule batteries remain available for compact rows.
 * Negative levels render an empty track. Charging is not inferred from a percentage.
 */
class IosBatteryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    var approximate = false
        set(value) {
            if (field != value) {
                field = value
                updateA11yDescription()
            }
        }

    var charging = false
        set(value) {
            if (field != value) {
                field = value
                updateA11yDescription()
                invalidate()
            }
        }

    /** 0..100；负数 = 未知。 */
    var level: Int = -1
        set(value) {
            if (field != value) {
                field = value
                updateA11yDescription()
                invalidate()
            }
        }

    /**
     * 充电态在视觉上只是环里一个闪电，读屏完全没有出口（旁边的文本只写「N%」）。
     * 这里把它拼进 contentDescription；具体是哪一侧由调用方通过 [a11yLabel] 指定。
     */
    var a11yLabel: String? = null
        set(value) {
            if (field != value) {
                field = value
                updateA11yDescription()
            }
        }

    private fun updateA11yDescription() {
        val name = a11yLabel ?: return
        contentDescription = when {
            level !in 0..100 -> context.getString(R.string.a11y_battery_unknown, name)
            approximate -> "$name ${context.getString(R.string.ble_battery_percent, level)}".let {
                if (charging) context.getString(R.string.notification_card_charging, it) else it
            }
            charging -> context.getString(R.string.a11y_battery_charging, name, level)
            else -> context.getString(R.string.a11y_battery_level, name, level)
        }
    }

    private val outlineColor = ContextCompat.getColor(context, R.color.hp_battery_outline)
    private val fillColor = ContextCompat.getColor(context, R.color.hp_battery_fill)
    private val lowColor = ContextCompat.getColor(context, R.color.hp_low_battery_red)
    private val chargingGreenColor = ContextCompat.getColor(context, R.color.hp_charging_green)
    private val ringStroke = resources.displayMetrics.density * 2.5f

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1f
        color = outlineColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }

    private val desiredWidth: Int
    private val desiredHeight: Int
    private val bodyWidth: Float
    private val nubWidth: Float
    private val nubHeight: Float
    private val radius: Float
    private val border: Float
    private val bounds = RectF()
    private val boltPath = Path()
    private val ring: Boolean

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.IosBatteryView)
        ring = a.getBoolean(R.styleable.IosBatteryView_hpBatteryRing, false)
        val w = a.getDimensionPixelSize(
            R.styleable.IosBatteryView_hpBatteryWidth,
            resources.getDimensionPixelSize(R.dimen.hp_battery_track_width)
        )
        val h = a.getDimensionPixelSize(
            R.styleable.IosBatteryView_hpBatteryHeight,
            resources.getDimensionPixelSize(R.dimen.hp_battery_track_height)
        )
        a.recycle()
        desiredWidth = w
        desiredHeight = h
        val density = resources.displayMetrics.density
        // 凸头/圆角/描边都按高度等比缩放，这样放大到 36×15 时比例仍与官方一致
        nubWidth = desiredHeight * 0.125f
        nubHeight = desiredHeight * 0.42f
        radius = desiredHeight * 0.3f
        border = density * 1f
        bodyWidth = desiredWidth - nubWidth
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (ring) {
            val stroke = ringStroke
            strokePaint.strokeWidth = stroke
            strokePaint.strokeCap = Paint.Cap.ROUND
            val diameter = minOf(width, height).toFloat()
            val x = (width - diameter) / 2
            val y = (height - diameter) / 2
            bounds.set(x + stroke, y + stroke, x + diameter - stroke, y + diameter - stroke)
            strokePaint.color = outlineColor
            canvas.drawArc(bounds, -90f, 360f, false, strokePaint)
            if (level >= 0) {
                strokePaint.color = if (level <= LOW_LEVEL) lowColor else chargingGreenColor
                canvas.drawArc(bounds, -90f, 360f * level.coerceIn(0, 100) / 100f, false, strokePaint)
                if (charging) {
                    val cx = width / 2f
                    val cy = height / 2f
                    val d = diameter * .19f
                    fillPaint.color = chargingGreenColor
                    boltPath.reset()
                    boltPath.moveTo(cx + d * .3f, cy - d)
                    boltPath.lineTo(cx - d * .7f, cy + d * .15f)
                    boltPath.lineTo(cx - d * .05f, cy + d * .15f)
                    boltPath.lineTo(cx - d * .3f, cy + d)
                    boltPath.lineTo(cx + d * .7f, cy - d * .15f)
                    boltPath.lineTo(cx + d * .05f, cy - d * .15f)
                    boltPath.close()
                    canvas.drawPath(boltPath, fillPaint)
                }
            }
            return
        }
        val h = height.toFloat()
        // 外框（描边画在框内，所以 inset 半个线宽）
        val inset = border / 2f
        bounds.set(inset, inset, bodyWidth - inset, h - inset)
        val r = radius
        canvas.drawRoundRect(bounds, r, r, strokePaint)

        if (level >= 0) {
            val innerPad = border * 1.6f
            val usable = bodyWidth - inset * 2f - innerPad * 2f
            val fillWidth = usable * (level.coerceIn(0, 100) / 100f)
            if (fillWidth > 0.8f) {
                fillPaint.color = if (level <= LOW_LEVEL) lowColor else fillColor
                bounds.set(inset + innerPad, inset + innerPad, inset + innerPad + fillWidth, h - inset - innerPad)
                val fr = (r - innerPad).coerceAtLeast(0.5f)
                canvas.drawRoundRect(bounds, fr, fr, fillPaint)
            }
        }

        // 右侧凸头
        val nubTop = (h - nubHeight) / 2f
        fillPaint.color = outlineColor
        bounds.set(bodyWidth, nubTop, bodyWidth + nubWidth, nubTop + nubHeight)
        canvas.drawRoundRect(bounds, nubWidth / 2f, nubWidth / 2f, fillPaint)
    }

    private companion object {
        const val LOW_LEVEL = 19
    }
}
