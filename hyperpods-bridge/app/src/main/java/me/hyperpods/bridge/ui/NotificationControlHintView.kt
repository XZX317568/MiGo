package me.hyperpods.bridge.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import me.hyperpods.bridge.R

/** A dismiss-once hint; no notification settings are changed to expose the card. */
class NotificationControlHintView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    private val prefs = context.getSharedPreferences("hyperpods_settings", Context.MODE_PRIVATE)
    private val explanation = TextView(context, null, 0, R.style.HpText_Footnote).apply {
        setText(R.string.notification_controls_hint)
    }
    private val dismiss = AppCompatButton(context).apply {
        setText(R.string.notification_controls_hint_dismiss)
        isAllCaps = false
        val target = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        minWidth = target
        minimumWidth = target
        minimumHeight = target
        minHeight = target
        val inset = resources.getDimensionPixelSize(R.dimen.hp_footer_top_gap)
        setPadding(inset, inset, inset, inset)
        setBackgroundResource(R.drawable.hp_ios_row_bg)
        backgroundTintList = null
        setTextColor(context.getColorStateList(R.color.hp_action_text))
        setOnClickListener {
            prefs.edit().putBoolean(KEY_DISMISSED, true).apply()
            this@NotificationControlHintView.visibility = GONE
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        val inset = resources.getDimensionPixelSize(R.dimen.hp_footer_h_padding)
        setPadding(inset, 0, inset, 0)
        addView(explanation, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(dismiss, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthDp = MeasureSpec.getSize(widthMeasureSpec) / resources.displayMetrics.density
        val stacked = widthDp < 328f || resources.configuration.fontScale > 1.2f
        val nextOrientation = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != nextOrientation) {
            orientation = nextOrientation
            explanation.layoutParams = LayoutParams(
                if (stacked) LayoutParams.MATCH_PARENT else 0,
                LayoutParams.WRAP_CONTENT, if (stacked) 0f else 1f)
            dismiss.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = if (stacked) Gravity.END else Gravity.CENTER_VERTICAL
                marginStart = if (stacked) 0 else resources.getDimensionPixelSize(R.dimen.hp_footer_top_gap)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    internal fun showIfUseful(connected: Boolean, notificationsEnabled: Boolean) {
        visibility = if (connected && notificationsEnabled && !prefs.getBoolean(KEY_DISMISSED, false))
            View.VISIBLE else View.GONE
    }

    private companion object { const val KEY_DISMISSED = "notification_controls_hint_dismissed" }
}
