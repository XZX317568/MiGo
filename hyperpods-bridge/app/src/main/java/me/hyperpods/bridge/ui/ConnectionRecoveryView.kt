package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/** A recovery surface, not another permanent block on the connected AirPods page. */
class ConnectionRecoveryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    var onConnect: (() -> Unit)? = null
    var onBluetoothSettings: (() -> Unit)? = null

    private val title = TextView(context, null, 0, R.style.HpText_Title3)
    private val detail = TextView(context, null, 0, R.style.HpText_Footnote)
    private val primary = button(primary = true)
    private val settings = button(primary = false)
    private val actions = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
    }
    private var displayedState: ConnectionRecovery.State? = null
    private var permissionNeedsSettings = false
    private var feature: OfflineFeaturePage? = null

    /** Feature pages share the home page's permission, retry and pending-request states. */
    internal fun forFeature(page: OfflineFeaturePage) {
        feature = page
        background = null
        gravity = Gravity.CENTER_HORIZONTAL
        title.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        detail.setTextAppearance(R.style.HpText_Subheadline)
        detail.setLineSpacing(0f, 1.2f)
        val gap = dimen(R.dimen.hp_page_margin)
        val inset = dimen(R.dimen.hp_card_gap)
        setPadding(inset, gap, inset, gap)
        (detail.layoutParams as LayoutParams).topMargin = dimen(R.dimen.hp_page_top_padding)
        (actions.layoutParams as LayoutParams).apply {
            topMargin = inset
            width = LayoutParams.WRAP_CONTENT
        }
        actions.gravity = Gravity.CENTER
        primary.setPadding(inset, primary.paddingTop, inset, primary.paddingBottom)
        actions.orientation = VERTICAL
        primary.minimumWidth = dimen(R.dimen.hp_offline_action_width)
        primary.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        settings.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dimen(R.dimen.hp_page_top_padding)
        }
        settings.visibility = GONE
        detail.layoutParams.width = LayoutParams.WRAP_CONTENT
        detail.maxWidth = dimen(R.dimen.hp_offline_text_width)
    }

    init {
        orientation = VERTICAL
        visibility = GONE
        val inset = dimen(R.dimen.hp_connection_action_gap)
        setPadding(inset, 0, inset, 0)
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dimen(R.dimen.hp_footer_top_gap)
        })
        actions.addView(primary, actionParams(first = true, stack = false))
        actions.addView(settings, actionParams(first = false, stack = false))
        addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        primary.setOnClickListener {
            if (primary.isEnabled) {
                primary.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onConnect?.invoke()
            }
        }
        settings.setText(R.string.connection_bluetooth_settings)
        settings.setOnClickListener {
            settings.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            onBluetoothSettings?.invoke()
        }
        title.gravity = Gravity.CENTER
        title.isAccessibilityHeading = true
        title.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        detail.gravity = Gravity.CENTER
        detail.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        detail.setLineSpacing(0f, 1.12f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (feature != null) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        if (settings.visibility == GONE) {
            if (actions.orientation != VERTICAL) actions.orientation = VERTICAL
            actions.gravity = Gravity.CENTER_HORIZONTAL
            val lp = primary.layoutParams as? LayoutParams
            if (lp == null || lp.width != LayoutParams.WRAP_CONTENT || lp.weight != 0f) {
                primary.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        actions.gravity = Gravity.CENTER_VERTICAL
        // Fit the translated labels, including font scaling, before switching to two rows.
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
            dimen(R.dimen.hp_connection_action_gap)
        fun requiredWidth(button: TextView) = button.paint.measureText(button.text.toString()) +
            button.compoundPaddingLeft + button.compoundPaddingRight
        val stack = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            (resources.configuration.fontScale >= 1.5f || width / 2 < maxOf(requiredWidth(primary), requiredWidth(settings)))
        val direction = if (stack) VERTICAL else HORIZONTAL
        if (actions.orientation != direction || (primary.layoutParams as? LayoutParams)?.width == LayoutParams.WRAP_CONTENT) {
            actions.orientation = direction
            primary.layoutParams = actionParams(first = true, stack = stack)
            settings.layoutParams = actionParams(first = false, stack = stack)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun actionParams(first: Boolean, stack: Boolean): LayoutParams =
        if (stack) {
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (!first) topMargin = dimen(R.dimen.hp_row_subtitle_gap)
            }
        } else {
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (first) marginEnd = dimen(R.dimen.hp_connection_action_gap)
            }
        }

    internal fun showState(state: ConnectionRecovery.State, permissionNeedsSettings: Boolean = false) {
        visibility = if (state == ConnectionRecovery.State.HIDDEN) GONE else VISIBLE
        if (state == displayedState && this.permissionNeedsSettings == permissionNeedsSettings) return
        displayedState = state
        this.permissionNeedsSettings = permissionNeedsSettings
        val page = feature
        page?.showOffline(state != ConnectionRecovery.State.HIDDEN)
        if (state == ConnectionRecovery.State.HIDDEN) return
        val quietDisconnected = state == ConnectionRecovery.State.DISCONNECTED
        if (page != null) {
            if (getChildAt(0) !is OfflineFeatureArt) {
                addView(OfflineFeatureArt(context, page.key), 0, LayoutParams(
                    LayoutParams.MATCH_PARENT, dimen(R.dimen.hp_offline_art_height)).apply {
                    bottomMargin = dimen(R.dimen.hp_page_margin)
                })
            }
            // Feature subpages stay quiet when simply disconnected; only surface actions on errors/permissions.
            actions.visibility = if (quietDisconnected) GONE else VISIBLE
            settings.visibility = if (state == ConnectionRecovery.State.RETRY ||
                state == ConnectionRecovery.State.SERVICE) VISIBLE else GONE
        } else {
            actions.visibility = VISIBLE
            settings.visibility = if (quietDisconnected || state == ConnectionRecovery.State.CONNECTING) GONE else VISIBLE
            styleButton(primary, emphasized = !quietDisconnected)
        }
        val copy = when (state) {
            ConnectionRecovery.State.PERMISSION -> if (permissionNeedsSettings) {
                Triple(R.string.connection_permission_title, R.string.connection_permission_settings_detail,
                    R.string.connection_permission_open_settings)
            } else Triple(R.string.connection_permission_title,
                R.string.connection_permission_detail, R.string.connection_grant_permission)
            ConnectionRecovery.State.SERVICE -> Triple(R.string.connection_service_title,
                R.string.connection_service_detail, R.string.connection_retry)
            ConnectionRecovery.State.STANDBY -> Triple(R.string.connection_standby_title,
                R.string.connection_standby_detail, R.string.connection_activate)
            ConnectionRecovery.State.CONNECTING -> Triple(R.string.connection_connecting_title,
                R.string.connection_connecting_detail, R.string.connection_connecting_action)
            ConnectionRecovery.State.RETRY -> Triple(R.string.connection_retry_title,
                R.string.connection_retry_detail, R.string.connection_retry)
            ConnectionRecovery.State.UNSUPPORTED -> Triple(R.string.connection_disconnected_title,
                R.string.paired_airpods_unsupported, R.string.paired_airpods_title)
            else -> Triple(page?.title ?: R.string.connection_disconnected_title,
                page?.detail ?: R.string.connection_disconnected_detail, R.string.connection_connect)
        }
        // On home the action already describes the next step. Keep permission rationale,
        // actionable errors and the separate illustrated feature pages.
        val unsupported = state == ConnectionRecovery.State.UNSUPPORTED
        val needsGuidance = state == ConnectionRecovery.State.RETRY || state == ConnectionRecovery.State.SERVICE ||
            state == ConnectionRecovery.State.STANDBY
        title.visibility = if (page != null || unsupported || needsGuidance) VISIBLE else GONE
        detail.visibility = if (page != null || needsGuidance || state == ConnectionRecovery.State.PERMISSION) VISIBLE else GONE
        if (title.visibility == VISIBLE) title.setText(if (page == null && unsupported) copy.second else copy.first)
        if (detail.visibility == VISIBLE) detail.setText(copy.second)
        if (page == null) {
            (actions.layoutParams as LayoutParams).topMargin = if (title.visibility == VISIBLE || detail.visibility == VISIBLE)
                dimen(R.dimen.hp_connection_action_gap) else 0
            primary.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        primary.setText(copy.third)
        primary.isEnabled = state != ConnectionRecovery.State.CONNECTING
        primary.alpha = if (primary.isEnabled) 1f else .5f
    }

    private fun button(primary: Boolean) = AppCompatButton(context).apply {
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        translationZ = 0f
        gravity = Gravity.CENTER
        minWidth = 0
        minimumWidth = 0
        minHeight = dimen(R.dimen.hp_connection_action_height)
        minimumHeight = minHeight
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        val horizontal = dimen(R.dimen.hp_connection_action_gap)
        val vertical = dimen(R.dimen.hp_row_v_padding)
        setPadding(horizontal, vertical, horizontal, vertical)
        backgroundTintList = null
        styleButton(this, emphasized = primary)
    }

    private fun styleButton(button: AppCompatButton, emphasized: Boolean) {
        button.setTextColor(ContextCompat.getColorStateList(context,
            if (emphasized) android.R.color.white else R.color.hp_action_text))
        fun shape(color: Int) = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_pill_radius)
            setColor(ContextCompat.getColor(context, color))
        }
        val color = if (emphasized) R.color.hp_enhancement_primary else R.color.hp_segment_bg
        button.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(shape(color), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(shape(color), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(), shape(color))
        }
    }

    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
}
