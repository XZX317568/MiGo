package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/** Static system-surface illustrations. The only action returns to the support section. */
open class SystemSurfacePreviewView @JvmOverloads protected constructor(
    context: Context, attrs: AttributeSet?, defStyleAttr: Int,
    headline: Int, introduction: Int, picture: Int, description: Int,
    caption: Int, detail: Int, compatibility: Int, bluetoothPreview: Boolean = false
) : LinearLayout(context, attrs, defStyleAttr) {
    var onSupport: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.hp_bt_preview_bg)
        val margin = resources.getDimensionPixelSize(R.dimen.hp_page_margin)
        setPaddingRelative(margin, dp(20), margin,
            resources.getDimensionPixelSize(R.dimen.hp_page_bottom_padding))
        addView(label(headline, R.style.HpText_BluetoothPreviewHeadline).apply {
            isAccessibilityHeading = true
        }, params())
        val smallGap = if (bluetoothPreview) 8 else 10
        addView(label(introduction, R.style.HpText_BluetoothPreviewSecondary), params(smallGap))
        if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) {
            val surface = if (bluetoothPreview) PublicPreviewIllustration.Surface.BLUETOOTH
                else PublicPreviewIllustration.Surface.OFFICIAL_BATTERY
            addView(PublicPreviewIllustration(context, surface), params(24))
        } else addView(ImageView(context).apply {
            tag = if (bluetoothPreview) "preview-picture" else "surface-preview-picture"
            setImageResource(picture)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = context.getString(description)
            background = rounded(R.color.hp_bt_preview_bg)
            clipToOutline = true
            isClickable = false
            isFocusable = false
        }, params(24))
        addView(label(caption, R.style.HpText_BluetoothPreviewFootnote).apply {
            gravity = Gravity.CENTER
        }, params(smallGap))
        if (detail != 0) addView(label(detail, R.style.HpText_BluetoothPreviewSecondary), params(22))
        addView(AppCompatButton(context).apply {
            tag = "preview-support"
            setText(R.string.bt_preview_support_action)
            setTextAppearance(R.style.HpText_EnhancementFeature)
            setTextColor(color(android.R.color.white))
            isAllCaps = false
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            minHeight = resources.getDimensionPixelSize(R.dimen.hp_connection_action_height)
            minimumHeight = minHeight
            setPaddingRelative(dp(14), dp(14), dp(14), dp(14))
            stateListAnimator = null
            backgroundTintList = null
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), LayerDrawable(arrayOf(
                    rounded(R.color.hp_enhancement_primary), rounded(R.color.hp_press_highlight))))
                addState(intArrayOf(), rounded(R.color.hp_enhancement_primary))
            }
            setOnClickListener { onSupport?.invoke() }
        }, params(24))
        addView(label(compatibility, R.style.HpText_BluetoothPreviewFootnote), params(12))
    }

    private fun label(res: Int, style: Int) = TextView(context, null, 0, style).apply { setText(res) }
    private fun params(top: Int = 0) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(top)
    }
    private fun rounded(res: Int) = GradientDrawable().apply {
        cornerRadius = resources.getDimension(R.dimen.hp_card_radius)
        setColor(color(res))
    }
    private fun color(res: Int) = ContextCompat.getColor(context, res)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}

class NativeBatteryPreviewView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : SystemSurfacePreviewView(context, attrs, defStyleAttr,
    R.string.native_battery_preview_headline, R.string.native_battery_preview_intro,
    R.drawable.hp_native_battery_preview, R.string.native_battery_preview_description,
    R.string.native_battery_preview_caption, R.string.native_battery_preview_detail,
    R.string.native_battery_preview_compatibility)
