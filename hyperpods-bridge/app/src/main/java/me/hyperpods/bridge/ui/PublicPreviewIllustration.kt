package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/** Original, inert diagrams for the public build. No device sources or action listeners. */
internal class PublicPreviewIllustration(context: Context, surface: Surface) : LinearLayout(context) {
    enum class Surface { BLUETOOTH, OFFICIAL_BATTERY }

    init {
        orientation = VERTICAL
        tag = "public-preview-illustration"
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(if (surface == Surface.BLUETOOTH)
            R.string.public_preview_bluetooth_description else R.string.native_battery_preview_description)
        background = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_card_radius)
            setColor(color(R.color.hp_bt_preview_card))
        }
        setPadding(dp(16), dp(20), dp(16), dp(20))
        if (surface == Surface.BLUETOOTH) bluetooth() else officialBattery()
        // One description includes selected modes, sample readings and the static nature.
        for (index in 0 until childCount) getChildAt(index).importantForAccessibility =
            IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun bluetooth() {
        addView(label(R.string.bt_preview_device, R.style.HpText_EnhancementFeature), row())
        for ((name, value) in listOf(R.string.app_battery_left to "86%",
            R.string.app_battery_right to "84%", R.string.app_battery_case to "72%")) {
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label(name), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(context, null, 0, R.style.HpText_BluetoothPreviewSecondary).apply {
                    text = value
                    gravity = Gravity.END
                }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
            }, row(6))
        }
        addView(label(R.string.bt_preview_before, R.style.HpText_EnhancementFeature), row(24))
        addView(ModeDiagram(context, expanded = false), LayoutParams(LayoutParams.MATCH_PARENT, dp(70)))
        addView(if (resources.configuration.fontScale >= 1.5f) label(R.string.mode_transparency).apply {
            gravity = Gravity.CENTER
        } else modeLabels(listOf(R.string.mode_off, R.string.mode_transparency,
            R.string.mode_adaptive, R.string.mode_anc), listOf(1f, 1f, 1f, 1f)), row())
        addView(label(R.string.bt_preview_after, R.style.HpText_EnhancementFeature), row(24))
        addView(ModeDiagram(context, expanded = true), LayoutParams(LayoutParams.MATCH_PARENT, dp(70)))
        addView(if (resources.configuration.fontScale >= 1.5f) label(R.string.public_preview_adaptive_strength).apply {
            gravity = Gravity.CENTER
        } else modeLabels(listOf(R.string.mode_transparency, R.string.public_preview_adaptive_strength,
            R.string.mode_anc), listOf(1f, 1.8f, 1f)), row())
        addView(label(R.string.slider_label_ambient).apply {
            text = "0 · ${context.getString(R.string.slider_label_ambient)}"
        }, row(16))
        addView(label(R.string.slider_label_noise_control).apply {
            text = "100 · ${context.getString(R.string.slider_label_noise_control)}"
        }, row(4))
    }

    private fun modeLabels(names: List<Int>, weights: List<Float>) = LinearLayout(context).apply {
        gravity = Gravity.TOP
        isBaselineAligned = false
        names.forEachIndexed { index, name ->
            addView(label(name, R.style.HpText_BluetoothPreviewFootnote).apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), 0, dp(2), 0)
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, weights[index]))
        }
    }

    private fun officialBattery() {
        val entries = listOf(R.string.app_battery_left to 86, R.string.app_battery_right to 84,
            R.string.app_battery_case to 72, R.string.public_preview_phone to 68)
        entries.chunked(2).forEachIndexed { index, entriesInRow ->
            addView(LinearLayout(context).apply {
                isBaselineAligned = false
                entriesInRow.forEach { (name, value) ->
                    addView(LinearLayout(context).apply {
                        orientation = VERTICAL
                        setPadding(dp(4), 0, dp(4), 0)
                        addView(FrameLayout(context).apply {
                            addView(BatteryRing(context, value), FrameLayout.LayoutParams(-1, -1))
                            addView(TextView(context, null, 0, R.style.HpText_EnhancementFeature).apply {
                                text = "$value%"
                                gravity = Gravity.CENTER
                            }, FrameLayout.LayoutParams(-1, -1))
                        }, LayoutParams(LayoutParams.MATCH_PARENT, dp(112)))
                        addView(label(name).apply { gravity = Gravity.CENTER }, row(8))
                    }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                }
            }, row(if (index == 0) 0 else 24))
        }
        addView(label(R.string.public_preview_battery_samples, R.style.HpText_BluetoothPreviewFootnote).apply {
            gravity = Gravity.CENTER
        }, row(24))
    }

    private fun label(res: Int, style: Int = R.style.HpText_BluetoothPreviewSecondary) =
        TextView(context, null, 0, style).apply { setText(res) }
    private fun row(top: Int = 0) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(top)
    }
    private fun color(res: Int) = ContextCompat.getColor(context, res)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}

/** Draws sample shapes; localized descriptions and labels live in native TextViews. */
private class ModeDiagram(context: Context, private val expanded: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val capsuleBounds = RectF()
    private val adaptive = ContextCompat.getDrawable(context, R.drawable.hp_public_adaptive)!!.mutate()
    private fun color(res: Int) = ContextCompat.getColor(context, res)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cy = height / 2f
        val unit = width / if (expanded) 3.8f else 4f
        val radius = minOf(unit * .36f, height * .34f)
        fun disk(x: Float, selected: Boolean) {
            paint.style = Paint.Style.FILL
            paint.color = color(if (selected) R.color.hp_bt_preview_blue else R.color.hp_bt_preview_circle)
            canvas.drawCircle(x, cy, radius, paint)
        }
        fun glyph(x: Float, type: Int, selected: Boolean, onWhite: Boolean = false) {
            val ink = if (onWhite) R.color.hp_adaptive_glyph else if (selected) android.R.color.white else R.color.hp_label
            paint.color = color(ink)
            paint.strokeWidth = radius * .09f
            paint.strokeCap = Paint.Cap.ROUND
            paint.style = Paint.Style.STROKE
            when (type) {
                0 -> { canvas.drawCircle(x, cy, radius * .36f, paint)
                    canvas.drawLine(x - radius * .28f, cy - radius * .28f, x + radius * .28f, cy + radius * .28f, paint) }
                1 -> for (i in -1..1) canvas.drawLine(x + radius * .25f * i, cy - radius * (.4f - .15f * kotlin.math.abs(i)),
                    x + radius * .25f * i, cy + radius * (.4f - .15f * kotlin.math.abs(i)), paint)
                2 -> { adaptive.setTint(color(ink)); val r = (radius * .62f).toInt()
                    adaptive.setBounds(x.toInt() - r, cy.toInt() - r, x.toInt() + r, cy.toInt() + r)
                    adaptive.draw(canvas) }
                3 -> { canvas.drawCircle(x, cy, radius * .4f, paint)
                    canvas.drawLine(x - radius * .22f, cy, x + radius * .22f, cy, paint) }
            }
        }
        if (!expanded) {
            repeat(4) { index ->
                val x = unit * (index + .5f)
                disk(x, index == 1)
                glyph(x, index, index == 1)
            }
        } else {
            disk(unit * .5f, false)
            glyph(unit * .5f, 1, false)
            disk(unit * 3.3f, false)
            glyph(unit * 3.3f, 3, false)
            val left = unit * 1.03f
            val right = unit * 2.77f
            paint.style = Paint.Style.FILL
            paint.color = color(R.color.hp_bt_preview_blue)
            capsuleBounds.set(left, cy - radius, right, cy + radius)
            canvas.drawRoundRect(capsuleBounds, radius, radius, paint)
            val x = left + radius + (right - left - radius * 2) * .65f
            paint.color = color(android.R.color.white)
            canvas.drawCircle(x, cy, radius * .82f, paint)
            glyph(x, 2, false, onWhite = true)
        }
    }
}

private class BatteryRing(context: Context, private val percent: Int) : View(context) {
    private val bounds = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = minOf(width, height) * .42f
        paint.strokeWidth = radius * .12f
        bounds.set(width / 2f - radius, height / 2f - radius,
            width / 2f + radius, height / 2f + radius)
        paint.color = ContextCompat.getColor(context, R.color.hp_bt_preview_circle)
        canvas.drawOval(bounds, paint)
        paint.color = ContextCompat.getColor(context, R.color.hp_green)
        canvas.drawArc(bounds, -90f, percent * 3.6f, false, paint)
    }
}
