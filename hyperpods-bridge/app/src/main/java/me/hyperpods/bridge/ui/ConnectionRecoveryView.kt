package me.hyperpods.bridge.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.R

/**
 * Dual-mode connection recovery surface:
 * - On home (default): floating bottom iOS-style pill bar so the hero artwork stays uncluttered.
 * - On feature subpages ([forFeature]): centered offline empty state with illustration.
 */
class ConnectionRecoveryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    var onConnect: (() -> Unit)? = null
    var onBluetoothSettings: (() -> Unit)? = null

    private val statusDot = View(context)
    private val spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.hp_tint))
        visibility = GONE
    }
    private val textColumn = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val title = TextView(context, null, 0, R.style.HpText_Title3)
    private val detail = TextView(context, null, 0, R.style.HpText_Footnote)
    private val primary = button(primary = true)
    private val settings = button(primary = false)
    private val actions = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
    }
    private val homeRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var displayedState: ConnectionRecovery.State? = null
    private var displayedDeviceName: String = ""
    private var displayedStandbyTransitional = false
    private var permissionNeedsSettings = false
    private var feature: OfflineFeaturePage? = null

    /** Feature pages share the home page's permission, retry and pending-request states. */
    internal fun forFeature(page: OfflineFeaturePage) {
        feature = page
        elevation = 0f
        translationZ = 0f
        background = null
        homeRow.removeAllViews()
        textColumn.removeAllViews()
        actions.removeAllViews()
        removeAllViews()
        listOf(title, detail, primary, settings, actions).forEach { view ->
            (view.parent as? android.view.ViewGroup)?.removeView(view)
        }
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        minimumHeight = 0
        val gap = dimen(R.dimen.hp_page_margin)
        val inset = dimen(R.dimen.hp_card_gap)
        setPadding(inset, gap, inset, gap)

        title.gravity = Gravity.CENTER
        title.setTextAppearance(R.style.HpText_Title3)
        title.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        detail.gravity = Gravity.CENTER
        detail.setTextAppearance(R.style.HpText_Subheadline)
        detail.setLineSpacing(0f, 1.2f)
        detail.maxWidth = dimen(R.dimen.hp_offline_text_width)

        primary.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        primary.minHeight = dimen(R.dimen.hp_connection_action_height)
        primary.minimumHeight = primary.minHeight
        primary.minimumWidth = dimen(R.dimen.hp_offline_action_width)
        primary.setPadding(inset, dimen(R.dimen.hp_row_v_padding), inset, dimen(R.dimen.hp_row_v_padding))
        styleButton(primary, emphasized = true, compact = false)

        settings.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        settings.minHeight = dimen(R.dimen.hp_connection_action_height)
        settings.minimumHeight = settings.minHeight
        settings.setPadding(inset, dimen(R.dimen.hp_row_v_padding), inset, dimen(R.dimen.hp_row_v_padding))
        styleButton(settings, emphasized = false, compact = false)

        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(detail, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dimen(R.dimen.hp_page_top_padding)
        })
        actions.removeAllViews()
        actions.orientation = VERTICAL
        actions.gravity = Gravity.CENTER
        actions.addView(primary, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        actions.addView(settings, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dimen(R.dimen.hp_page_top_padding)
        })
        addView(actions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = inset
        })
        settings.visibility = GONE
        displayedState = null
    }

    init {
        orientation = VERTICAL
        visibility = GONE
        setupHomeFloatingChrome()

        primary.setOnClickListener {
            if (primary.isEnabled) {
                primary.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                if (feature == null && displayedState == ConnectionRecovery.State.DISCONNECTED) {
                    onBluetoothSettings?.invoke()
                } else {
                    onConnect?.invoke()
                }
            }
        }
        settings.setText(R.string.connection_bluetooth_settings)
        settings.setOnClickListener {
            settings.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            onBluetoothSettings?.invoke()
        }
        title.isAccessibilityHeading = true
        title.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        detail.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        detail.setLineSpacing(0f, 1.12f)
    }

    private fun setupHomeFloatingChrome() {
        val density = resources.displayMetrics.density
        val startPad = (18 * density).toInt()
        val endPad = (12 * density).toInt()
        val vertPad = (9 * density).toInt()
        setPadding(startPad, vertPad, endPad, vertPad)
        minimumHeight = dimen(R.dimen.hp_floating_bar_height)
        elevation = 10 * density
        translationZ = 2 * density
        val radius = resources.getDimension(R.dimen.hp_floating_bar_radius)
        val surface = ContextCompat.getColor(context, R.color.hp_card_bg)
        background = GradientDrawable().apply {
            cornerRadius = radius
            setColor(surface)
            setStroke((density * 0.6f).toInt().coerceAtLeast(1), ContextCompat.getColor(context, R.color.hp_lid_popup_stroke))
        }

        val dotSize = (8 * density).toInt()
        val indicatorGap = (14 * density).toInt()
        val spinSize = (18 * density).toInt()
        statusDot.layoutParams = LayoutParams(dotSize, dotSize).apply { marginEnd = indicatorGap }
        spinner.layoutParams = LayoutParams(spinSize, spinSize).apply { marginEnd = indicatorGap }

        title.gravity = Gravity.START
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        title.setTextColor(ContextCompat.getColor(context, R.color.hp_text_primary))
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END

        detail.gravity = Gravity.START
        detail.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_footnote))
        detail.setTextColor(ContextCompat.getColor(context, R.color.hp_text_secondary))
        detail.maxLines = 2
        detail.ellipsize = TextUtils.TruncateAt.END

        textColumn.addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        textColumn.addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = (1 * density).toInt()
        })

        styleButton(primary, emphasized = true, compact = true)
        styleButton(settings, emphasized = false, compact = true)

        actions.orientation = HORIZONTAL
        actions.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        actions.addView(settings, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (6 * density).toInt()
        })
        actions.addView(primary, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        homeRow.addView(statusDot)
        homeRow.addView(spinner)
        homeRow.addView(textColumn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = (10 * density).toInt()
        })
        homeRow.addView(actions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        addView(homeRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (feature != null) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val showSecondary = settings.visibility == VISIBLE
        val largeFont = resources.configuration.fontScale >= 1.35f
        val availWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val stack = showSecondary && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            (largeFont || availWidth < (330 * resources.displayMetrics.density).toInt())
        val density = resources.displayMetrics.density
        if (stack) {
            if (actions.parent === homeRow) {
                homeRow.removeView(actions)
                addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (10 * density).toInt()
                })
                actions.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                (textColumn.layoutParams as? LayoutParams)?.marginEnd = 0
            }
        } else {
            if (actions.parent === this) {
                removeView(actions)
                homeRow.addView(actions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                (textColumn.layoutParams as? LayoutParams)?.marginEnd = (10 * density).toInt()
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    internal fun showState(state: ConnectionRecovery.State, permissionNeedsSettings: Boolean = false) {
        showHomeState(state, displayedDeviceName, permissionNeedsSettings, standbyTransitional = false)
    }

    internal fun showHomeState(
        state: ConnectionRecovery.State,
        deviceName: String,
        permissionNeedsSettings: Boolean = false,
        standbyTransitional: Boolean = false
    ) {
        val wasVisible = visibility == VISIBLE
        visibility = if (state == ConnectionRecovery.State.HIDDEN) GONE else VISIBLE
        val cleanName = deviceName.trim()
        if (state == displayedState &&
            this.permissionNeedsSettings == permissionNeedsSettings &&
            displayedDeviceName == cleanName &&
            displayedStandbyTransitional == standbyTransitional
        ) return
        displayedState = state
        displayedDeviceName = cleanName
        this.permissionNeedsSettings = permissionNeedsSettings
        displayedStandbyTransitional = standbyTransitional

        val page = feature
        page?.showOffline(state != ConnectionRecovery.State.HIDDEN)
        if (state == ConnectionRecovery.State.HIDDEN) return

        if (page != null) {
            renderFeaturePage(page, state, permissionNeedsSettings)
            return
        }

        val animating = state == ConnectionRecovery.State.CONNECTING ||
            (state == ConnectionRecovery.State.STANDBY && standbyTransitional)
        val quietDisconnected = state == ConnectionRecovery.State.DISCONNECTED
        statusDot.visibility = if (animating) GONE else VISIBLE
        spinner.visibility = if (animating) VISIBLE else GONE
        val dotColor = when (state) {
            ConnectionRecovery.State.RETRY,
            ConnectionRecovery.State.SERVICE,
            ConnectionRecovery.State.UNKNOWN -> R.color.hp_orange
            ConnectionRecovery.State.PERMISSION,
            ConnectionRecovery.State.STANDBY -> R.color.hp_tint
            else -> R.color.hp_gray
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(context, dotColor))
        }

        val labelName = cleanName.ifEmpty { context.getString(R.string.app_device_fallback) }
        val (headText, subText, actionLabel, a11yAction, showBtSettings) = when (state) {
            ConnectionRecovery.State.PERMISSION -> if (permissionNeedsSettings) {
                PillSpec(
                    context.getString(R.string.connection_permission_title),
                    context.getString(R.string.connection_permission_settings_detail),
                    context.getString(R.string.connection_pill_settings),
                    context.getString(R.string.connection_permission_open_settings),
                    showSettings = false
                )
            } else {
                PillSpec(
                    context.getString(R.string.connection_permission_title),
                    context.getString(R.string.connection_permission_detail),
                    context.getString(R.string.connection_pill_grant),
                    context.getString(R.string.connection_grant_permission),
                    showSettings = false
                )
            }
            ConnectionRecovery.State.SERVICE -> PillSpec(
                context.getString(R.string.connection_service_title),
                context.getString(R.string.connection_service_detail),
                context.getString(R.string.connection_pill_retry),
                context.getString(R.string.connection_retry),
                showSettings = true
            )
            ConnectionRecovery.State.UNKNOWN -> PillSpec(
                context.getString(R.string.connection_status_unknown_title),
                context.getString(R.string.connection_status_unknown_detail),
                context.getString(R.string.connection_pill_retry),
                context.getString(R.string.connection_retry),
                showSettings = true
            )
            ConnectionRecovery.State.STANDBY -> if (standbyTransitional) {
                PillSpec(
                    labelName,
                    context.getString(R.string.connection_pill_connecting_sub),
                    context.getString(R.string.connection_connecting_action),
                    context.getString(R.string.connection_connecting_action),
                    showSettings = false
                )
            } else {
                PillSpec(
                    labelName,
                    context.getString(R.string.connection_pill_standby_sub),
                    context.getString(R.string.connection_pill_retry),
                    context.getString(R.string.connection_retry),
                    showSettings = true
                )
            }
            ConnectionRecovery.State.CONNECTING -> PillSpec(
                labelName,
                context.getString(R.string.connection_pill_connecting_device_sub),
                context.getString(R.string.connection_connecting_action),
                context.getString(R.string.connection_connecting_action),
                showSettings = false
            )
            ConnectionRecovery.State.RETRY -> PillSpec(
                context.getString(R.string.connection_retry_title),
                context.getString(R.string.connection_retry_detail),
                context.getString(R.string.connection_pill_retry),
                context.getString(R.string.connection_retry),
                showSettings = true
            )
            ConnectionRecovery.State.UNSUPPORTED -> PillSpec(
                labelName,
                context.getString(R.string.paired_airpods_unsupported),
                context.getString(R.string.connection_pill_choose),
                context.getString(R.string.paired_airpods_title),
                showSettings = true
            )
            else -> PillSpec(
                labelName,
                context.getString(R.string.connection_pill_offline_sub),
                context.getString(R.string.connection_bluetooth_settings),
                context.getString(R.string.connection_bluetooth_settings),
                showSettings = false
            )
        }

        title.visibility = VISIBLE
        title.text = headText
        detail.visibility = VISIBLE
        detail.text = subText
        primary.text = actionLabel
        primary.contentDescription = a11yAction
        primary.isEnabled = !animating
        primary.visibility = if (animating) GONE else VISIBLE
        primary.alpha = 1f
        settings.visibility = if (showBtSettings && !animating) VISIBLE else GONE
        actions.visibility = if (animating) GONE else VISIBLE
        val density = resources.displayMetrics.density
        setPadding((18 * density).toInt(), (9 * density).toInt(),
            (if (animating) 18 * density else 12 * density).toInt(), (9 * density).toInt())
        isClickable = quietDisconnected
        setOnClickListener(if (quietDisconnected) View.OnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            onBluetoothSettings?.invoke()
        } else null)

        if (!wasVisible && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            alpha = 0f
            translationY = 18 * resources.displayMetrics.density
            animate().alpha(1f).translationY(0f).setDuration(220L).start()
        } else {
            alpha = 1f
            translationY = 0f
        }
    }

    private fun renderFeaturePage(
        page: OfflineFeaturePage,
        state: ConnectionRecovery.State,
        permissionNeedsSettings: Boolean
    ) {
        val quietDisconnected = state == ConnectionRecovery.State.DISCONNECTED
        if (getChildAt(0) !is OfflineFeatureArt) {
            addView(OfflineFeatureArt(context, page.key), 0, LayoutParams(
                LayoutParams.MATCH_PARENT, dimen(R.dimen.hp_offline_art_height)).apply {
                bottomMargin = dimen(R.dimen.hp_page_margin)
            })
        }
        actions.visibility = if (quietDisconnected) GONE else VISIBLE
        settings.visibility = if (state == ConnectionRecovery.State.RETRY ||
            state == ConnectionRecovery.State.SERVICE || state == ConnectionRecovery.State.UNKNOWN) VISIBLE else GONE
        val copy = when (state) {
            ConnectionRecovery.State.PERMISSION -> if (permissionNeedsSettings) {
                Triple(R.string.connection_permission_title, R.string.connection_permission_settings_detail,
                    R.string.connection_permission_open_settings)
            } else Triple(R.string.connection_permission_title,
                R.string.connection_permission_detail, R.string.connection_grant_permission)
            ConnectionRecovery.State.SERVICE -> Triple(R.string.connection_service_title,
                R.string.connection_service_detail, R.string.connection_retry)
            ConnectionRecovery.State.UNKNOWN -> Triple(R.string.connection_status_unknown_title,
                R.string.connection_status_unknown_detail, R.string.connection_retry)
            ConnectionRecovery.State.STANDBY -> Triple(R.string.connection_standby_title,
                R.string.connection_standby_detail, R.string.connection_activate)
            ConnectionRecovery.State.CONNECTING -> Triple(R.string.connection_connecting_title,
                R.string.connection_connecting_detail, R.string.connection_connecting_action)
            ConnectionRecovery.State.RETRY -> Triple(R.string.connection_retry_title,
                R.string.connection_retry_detail, R.string.connection_retry)
            ConnectionRecovery.State.UNSUPPORTED -> Triple(R.string.connection_disconnected_title,
                R.string.paired_airpods_unsupported, R.string.paired_airpods_title)
            else -> Triple(page.title, page.detail, R.string.connection_connect)
        }
        title.visibility = VISIBLE
        detail.visibility = VISIBLE
        title.setText(copy.first)
        detail.setText(copy.second)
        primary.setText(copy.third)
        primary.contentDescription = context.getString(copy.third)
        primary.isEnabled = state != ConnectionRecovery.State.CONNECTING
        primary.alpha = if (primary.isEnabled) 1f else .5f
        actions.visibility = if (quietDisconnected) GONE else VISIBLE
    }

    private data class PillSpec(
        val title: String,
        val detail: String,
        val action: String,
        val actionA11y: String,
        val showSettings: Boolean
    )

    private fun button(primary: Boolean) = AppCompatButton(context).apply {
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        translationZ = 0f
        gravity = Gravity.CENTER
        minWidth = dimen(R.dimen.hp_floating_bar_action_min_width)
        minimumWidth = minWidth
        minHeight = dimen(R.dimen.hp_floating_bar_action_height)
        minimumHeight = minHeight
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        val horizontal = dimen(R.dimen.hp_floating_bar_margin)
        val vertical = (6 * resources.displayMetrics.density).toInt()
        setPadding(horizontal, vertical, horizontal, vertical)
        backgroundTintList = null
        styleButton(this, emphasized = primary, compact = true)
    }

    private fun styleButton(button: AppCompatButton, emphasized: Boolean, compact: Boolean) {
        button.setTextColor(ContextCompat.getColorStateList(context,
            if (emphasized) android.R.color.white else R.color.hp_action_text))
        val radius = if (compact) resources.getDimension(R.dimen.hp_floating_bar_action_height) / 2f
        else resources.getDimension(R.dimen.hp_pill_radius)
        fun shape(color: Int) = GradientDrawable().apply {
            cornerRadius = radius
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
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        if (compact) {
            val h = if (emphasized) (18 * resources.displayMetrics.density).toInt()
            else (12 * resources.displayMetrics.density).toInt()
            button.setPadding(h, (6 * resources.displayMetrics.density).toInt(), h, (6 * resources.displayMetrics.density).toInt())
        }
    }

    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
}
