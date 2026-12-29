package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.doOnDetach
import me.hyperpods.bridge.R
import kotlin.math.cos
import kotlin.math.sin

/** Shared copy and visual helpers for diagnostic items across the hero view and the missing-items popup. */
internal object DiagnosticCopy {
    fun titleRes(item: DiagnosticItem): Int =
        if (item.kind == DiagnosticKind.BACKGROUND) R.string.diag_background_title else item.title

    fun detailText(context: Context, item: DiagnosticItem): String = when {
        // The report keeps its shared detail ID; Android 12+ already resolves to Nearby devices.
        item.detail == R.string.diag_bluetooth_permission && Build.VERSION.SDK_INT < Build.VERSION_CODES.S ->
            context.getString(R.string.diag_bluetooth_discovery_permission)
        item.kind == DiagnosticKind.HOST && item.level == DiagnosticLevel.UNKNOWN &&
            item.action == DiagnosticAction.SYSTEM_SETTINGS &&
            item.extra == context.applicationContext.getString(R.string.host_wiring_never) ->
            context.getString(R.string.diag_host_unverified)
        else -> item.extra ?: context.getString(item.detail)
    }

    fun shortActionLabel(item: DiagnosticItem): Int? = when (item.action) {
        DiagnosticAction.NONE -> null
        DiagnosticAction.CHECK_WIDGET -> R.string.diag_fix_widget
        DiagnosticAction.RECONNECT -> if (item.detail == R.string.paired_airpods_unsupported)
            R.string.diag_fix_choose else R.string.diag_fix_reconnect
        DiagnosticAction.BLUETOOTH -> if (item.detail == R.string.diag_bluetooth_permission ||
            item.detail == R.string.diag_bluetooth_scan_limited)
            R.string.diag_fix_grant else R.string.diag_fix_settings
        DiagnosticAction.SYSTEM_SETTINGS,
        DiagnosticAction.BACKGROUND,
        DiagnosticAction.AUTOSTART,
        DiagnosticAction.NOTIFICATIONS -> R.string.diag_fix_settings
        DiagnosticAction.ENHANCEMENTS -> R.string.diag_fix_enhancements
    }

    fun iconRes(kind: DiagnosticKind): Int = when (kind) {
        DiagnosticKind.BLUETOOTH -> R.drawable.hp_ios_ic_connection
        DiagnosticKind.CONNECTION -> R.drawable.hp_ios_ic_audio_routing
        DiagnosticKind.BACKGROUND -> R.drawable.hp_ios_ic_battery
        DiagnosticKind.AUTOSTART -> R.drawable.hp_ios_ic_controls
        DiagnosticKind.NOTIFICATIONS -> R.drawable.hp_ios_ic_notify
        DiagnosticKind.SERVICE -> R.drawable.hp_ios_ic_pulse
        DiagnosticKind.HOST -> R.drawable.hp_ios_ic_lab
        DiagnosticKind.WIDGET -> R.drawable.hp_ios_ic_display
    }

    fun scoreToneColors(score: Int): Triple<Int, Int, Int> = when {
        score >= 100 -> Triple(R.color.hp_green, R.color.hp_diag_ring_green_end, R.color.hp_pill_green_text)
        score >= 60 -> Triple(R.color.hp_orange, R.color.hp_diag_ring_orange_end, R.color.hp_pill_orange_text)
        else -> Triple(R.color.hp_red, R.color.hp_diag_ring_red_end, R.color.hp_pill_red_text)
    }

    fun scorePillColors(score: Int): Pair<Int, Int> = when {
        score >= 100 -> R.color.hp_pill_green_bg to R.color.hp_pill_green_text
        score >= 60 -> R.color.hp_pill_orange_bg to R.color.hp_pill_orange_text
        else -> R.color.hp_pill_red_bg to R.color.hp_pill_red_text
    }
}

/**
 * Minimalist health-score diagnostic page:
 * 1) Hero card with layered circular 0-100 score ring, status badge, missing-item preview, and one-tap check / fix CTA.
 * 2) Grouped "More tools" card below with Apple-style leading icon tiles (compatibility, export, Xiaomi+Root widget check).
 * Missing items are shown on demand in a floating bottom sheet rather than cluttering the page.
 */
class DiagnosticsView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    internal var onCheck: (() -> Unit)? = null
    internal var onRepair: (() -> Unit)? = null
    internal var onOpenIssues: (() -> Unit)? = null
    internal var onAction: ((DiagnosticAction) -> Unit)? = null
    internal var onCompatibility: (() -> Unit)? = null
    internal var onExport: (() -> Unit)? = null

    private val ringSizePx = dp(156)
    private val scoreRing = ScoreRingView(context).apply { tag = "diag-score-ring" }
    private val scoreValue = TextView(context).apply {
        tag = "diag-score-value"
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 44f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        gravity = Gravity.CENTER
        setTextColor(context.getColor(R.color.hp_label))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val scoreCaption = TextView(context).apply {
        tag = "diag-score-caption"
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER
        setTextColor(context.getColor(R.color.hp_label2))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val scoreContainer = FrameLayout(context).apply {
        tag = "diag-score-container"
        isClickable = true
        isFocusable = true
        isScreenReaderFocusable = true
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val pressBg = StateListDrawable().apply {
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(context.getColor(R.color.hp_press_highlight))
            }
            addState(intArrayOf(android.R.attr.state_pressed), circle)
            addState(intArrayOf(android.R.attr.state_focused), circle)
            addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        foreground = pressBg
        addView(scoreRing, FrameLayout.LayoutParams(ringSizePx, ringSizePx, Gravity.CENTER))
        val center = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            addView(scoreValue, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(scoreCaption, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            })
        }
        addView(center, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setOnClickListener {
            if (lastBusy) return@setOnClickListener
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (lastMissingCount > 0) onOpenIssues?.invoke() else onCheck?.invoke()
        }
    }

    private val statusBadgeBg = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
    }
    private val statusBadge = TextView(context).apply {
        tag = "diag-status-badge"
        setTextAppearance(R.style.HpText_Footnote)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        setSingleLine(false)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        setPadding(dp(12), dp(4), dp(12), dp(4))
        background = statusBadgeBg
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = label(R.style.HpText_Title3).apply {
        gravity = Gravity.CENTER
        isAccessibilityHeading = true
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val notice = label(R.style.HpText_Subheadline).apply {
        gravity = Gravity.CENTER
        setTextColor(context.getColor(R.color.hp_pill_orange_text))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detail = label(R.style.HpText_Footnote).apply {
        gravity = Gravity.CENTER
        setTextColor(context.getColor(R.color.hp_label2))
    }

    private val emphasized = HashMap<AppCompatButton, Boolean>()
    private val openIssues = button(R.string.diag_open_issues) { onOpenIssues?.invoke() }.apply {
        tag = "diag-open-issues"
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val scan = button(R.string.diag_start) { onCheck?.invoke() }.apply {
        tag = "diag-scan"
    }
    private val repair = button(R.string.diag_repair) { onRepair?.invoke() }.apply {
        tag = "diag-repair"
    }
    private val secondaryActions = adaptivePair(scan, repair, buttons = true)

    private val toolsHeader = label(R.style.HpText_SectionHeader).apply {
        setText(R.string.diag_more_tools)
        isAccessibilityHeading = true
        val padH = dimen(R.dimen.hp_row_h_padding)
        setPaddingRelative(padH, 0, padH, dp(6))
    }
    private val compatibility = navigationRow(
        text = R.string.support_compatibility_title,
        iconRes = R.drawable.hp_ios_ic_check,
    ) { onCompatibility?.invoke() }
    private val export = navigationRow(
        text = R.string.support_export_preview,
        iconRes = R.drawable.hp_ios_ic_backup,
    ) { onExport?.invoke() }
    private val widgetCheck = navigationRow(
        text = R.string.diag_inspect_widget,
        iconRes = R.drawable.hp_ios_ic_display,
    ) {
        onAction?.invoke(DiagnosticAction.CHECK_WIDGET)
    }.apply {
        tag = "diag-widget-row"
        visibility = GONE
    }

    private var lastBusy = false
    private var lastMissingCount = 0

    init {
        orientation = VERTICAL

        val hero = IosCard(context).apply {
            val padH = dimen(R.dimen.hp_row_h_padding)
            setPadding(padH, dp(24), padH, dp(20))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        hero.addView(scoreContainer, LayoutParams(ringSizePx, ringSizePx).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        hero.addView(statusBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(12)
        })
        hero.addView(title, params().apply { topMargin = dp(8) })
        hero.addView(notice, params(R.dimen.hp_footer_top_gap))
        hero.addView(detail, params().apply { topMargin = dp(6) })

        for (action in listOf(openIssues, scan, repair)) {
            action.setTextAppearance(R.style.HpText_Subheadline)
            action.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            val inset = dimen(R.dimen.hp_row_subtitle_gap)
            action.setPaddingRelative(inset, action.paddingTop, inset, action.paddingBottom)
        }
        openIssues.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        hero.addView(openIssues, params().apply { topMargin = dp(18) })
        hero.addView(secondaryActions, params(R.dimen.hp_connection_action_gap))
        addView(hero, params())

        addView(toolsHeader, params().apply { topMargin = dp(20) })
        val supportCard = IosCard(context).apply {
            setPadding(0, 0, 0, 0)
            addView(compatibility, params())
            addView(export, params())
            addView(widgetCheck, params())
        }
        addView(supportCard, params())

        refreshCapabilityRows()
        render(DiagnosticReport())
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val nav = rootView.findViewById<TextView>(R.id.tvNavTitle) ?: return
        val full = context.getString(R.string.sec_advanced)
        var compact: CharSequence? = null

        // During a push or edge-back both pages can be attached. Only undo our own title.
        fun restoreTitle() {
            val applied = compact ?: return
            compact = null
            if (nav.text === applied) nav.text = full
            if (nav.contentDescription == full) nav.contentDescription = null
        }

        val fit = ViewTreeObserver.OnGlobalLayoutListener {
            val available = nav.maxWidth - nav.compoundPaddingLeft - nav.compoundPaddingRight
            val ours = nav.text == full || nav.text === compact
            if (!ours || available <= 0 || nav.paint.measureText(full) <= available) {
                restoreTitle()
            } else if (nav.text == full) {
                nav.contentDescription = full
                nav.setText(R.string.diag_nav_title_compact)
                compact = nav.text
            }
        }
        val tree = viewTreeObserver
        tree.addOnGlobalLayoutListener(fit)
        doOnDetach {
            scoreRing.stopAnimations()
            if (tree.isAlive) tree.removeOnGlobalLayoutListener(fit)
            restoreTitle()
        }
    }

    internal fun refreshCapabilityRows(
        profile: DeviceCapabilityProfile = DeviceCapabilityDetector.detect(context, HpControlBus.currentSnapshot())
    ) {
        widgetCheck.visibility = if (profile.tier == DeviceCapabilityTier.XIAOMI_ENHANCED) VISIBLE else GONE
    }

    internal fun render(report: DiagnosticReport) {
        lastBusy = report.busy
        val missing = report.missingItems
        lastMissingCount = if (report.busy) 0 else missing.size
        refreshCapabilityRows()

        val reconnecting = report.busy && report.repairing && report.notice ==
            context.applicationContext.getString(R.string.connection_connecting_detail)
        val score = report.score
        val scope = repairScope(report)

        renderScoreRing(report, score)
        renderStatusBadge(report, score, reconnecting)

        title.showText(when {
            reconnecting -> context.getString(R.string.connection_connecting_action)
            report.repairing -> context.getString(R.string.diag_repairing)
            report.busy -> context.getString(R.string.diag_checking)
            !report.scanned && !report.notice.isNullOrBlank() -> context.getString(R.string.diag_results)
            !report.scanned -> context.getString(R.string.diag_title)
            missing.isNotEmpty() -> context.getString(R.string.diag_issues, missing.size)
            else -> context.getString(R.string.diag_no_issues)
        })

        notice.showText(report.notice.takeUnless { reconnecting })

        detail.showText(when {
            report.busy -> null
            !report.notice.isNullOrBlank() -> null
            !report.scanned -> context.getString(R.string.diag_intro)
            missing.isEmpty() -> context.getString(R.string.diag_score_perfect_sub)
            else -> buildMissingPreview(missing)
        })

        val showIssuesBtn = !report.busy && missing.isNotEmpty()
        openIssues.visibility = if (showIssuesBtn) VISIBLE else GONE
        openIssues.setBusy(!showIssuesBtn)
        if (showIssuesBtn) {
            openIssues.text = context.getString(R.string.diag_open_issues, missing.size)
            emphasize(openIssues, true)
        }

        secondaryActions.visibility = if (report.busy) GONE else VISIBLE
        scan.setText(if (report.scanned || !report.notice.isNullOrBlank()) R.string.diag_rescan else R.string.diag_start)
        scan.setBusy(report.busy)
        emphasize(scan, !showIssuesBtn)

        repair.visibility = if (!report.busy && report.canRepair) VISIBLE else GONE
        repair.contentDescription = scope?.let { context.getString(R.string.diag_action_target, repair.text, it) }
        repair.setBusy(!report.canRepair)
        emphasize(repair, false)

        scoreContainer.isEnabled = !report.busy
        compatibility.setBusy(report.busy)
        export.setBusy(report.busy)
        widgetCheck.setBusy(report.busy)
    }

    private fun buildMissingPreview(missing: List<DiagnosticItem>): String {
        val isZh = resources.configuration.locales[0].language == "zh"
        val sep = if (isZh) "、" else ", "
        val names = missing.take(2).map { context.getString(DiagnosticCopy.titleRes(it)) }.joinToString(sep)
        return if (missing.size <= 2) {
            context.getString(R.string.diag_score_missing_preview, names)
        } else {
            val extra = if (isZh) missing.size else missing.size - 2
            context.getString(R.string.diag_score_missing_preview_more, names, extra)
        }
    }

    private fun renderStatusBadge(report: DiagnosticReport, score: Int?, reconnecting: Boolean) {
        if (reconnecting) {
            statusBadge.visibility = GONE
            return
        }
        statusBadge.visibility = VISIBLE
        val (textRes, bgRes, textColorRes) = when {
            report.busy -> Triple(R.string.diag_grade_checking, R.color.hp_pill_blue_bg, R.color.hp_pill_blue_text)
            score == null -> Triple(R.string.diag_grade_idle, R.color.hp_pill_gray_bg, R.color.hp_pill_gray_text)
            score >= 100 -> Triple(R.string.diag_grade_good, R.color.hp_pill_green_bg, R.color.hp_pill_green_text)
            score >= 60 -> Triple(R.string.diag_grade_warn, R.color.hp_pill_orange_bg, R.color.hp_pill_orange_text)
            else -> Triple(R.string.diag_grade_low, R.color.hp_pill_red_bg, R.color.hp_pill_red_text)
        }
        statusBadge.setText(textRes)
        statusBadge.setTextColor(context.getColor(textColorRes))
        statusBadgeBg.setColor(context.getColor(bgRes))
    }

    private fun renderScoreRing(report: DiagnosticReport, score: Int?) {
        when {
            report.busy -> {
                scoreRing.setScanning(
                    startColor = context.getColor(R.color.hp_tint),
                    endColor = context.getColor(R.color.hp_diag_ring_blue_end),
                    innerTint = context.getColor(R.color.hp_pill_blue_bg),
                )
                scoreValue.text = "…"
                scoreValue.setTextColor(context.getColor(R.color.hp_pill_blue_text))
                scoreCaption.setText(R.string.diag_score_checking)
                scoreContainer.contentDescription = context.getString(R.string.diag_checking)
            }
            score == null -> {
                scoreRing.setIdle(
                    accent = context.getColor(R.color.hp_tint),
                    innerTint = context.getColor(R.color.hp_diag_surface_inset),
                )
                scoreValue.text = "—"
                scoreValue.setTextColor(context.getColor(R.color.hp_label2))
                scoreCaption.setText(R.string.diag_score_idle)
                scoreContainer.contentDescription = context.getString(R.string.diag_score_idle_cd)
            }
            else -> {
                val (startRes, endRes, textRes) = DiagnosticCopy.scoreToneColors(score)
                val (pillBgRes, _) = DiagnosticCopy.scorePillColors(score)
                scoreRing.setScore(
                    score = score,
                    startColor = context.getColor(startRes),
                    endColor = context.getColor(endRes),
                    innerTint = context.getColor(pillBgRes),
                )
                // Keep score text synchronous so immediate UI/test checks always match the rendered report.
                scoreValue.text = score.toString()
                scoreValue.setTextColor(context.getColor(textRes))
                scoreCaption.setText(R.string.diag_score_unit)
                scoreContainer.contentDescription = context.getString(R.string.diag_score_cd, score)
            }
        }
    }

    private fun repairScope(report: DiagnosticReport): String? {
        if (!report.canRepair) return null
        if (!report.reconnectNeeded) return context.getString(R.string.diag_scope_widget)
        val choose = report.items.any { it.level == DiagnosticLevel.ISSUE && it.detail == R.string.paired_airpods_unsupported }
        return context.getString(when {
            choose && report.widgetRepairNeeded -> R.string.diag_scope_choose_widget
            choose -> R.string.diag_scope_choose
            report.widgetRepairNeeded -> R.string.diag_scope_both
            else -> R.string.diag_scope_connection
        })
    }

    /** Keep two buttons side-by-side when they fit, or stack cleanly on narrow/large-font screens. */
    private fun adaptivePair(first: TextView, second: TextView, buttons: Boolean) = object : LinearLayout(context) {
        private val gap = dimen(R.dimen.hp_row_icon_gap)

        init {
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            addView(first, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1f))
            addView(second, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                if (buttons) 1f else 0f).apply { marginStart = gap })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            fun widthOf(view: TextView) = view.paint.measureText(view.text.toString()) +
                view.compoundPaddingLeft + view.compoundPaddingRight
            val stack = second.visibility != GONE && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                widthOf(first) + gap + widthOf(second) > MeasureSpec.getSize(widthMeasureSpec)
            val direction = if (stack) VERTICAL else HORIZONTAL
            if (orientation != direction) {
                orientation = direction
                val width = if (stack) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
                first.layoutParams = LayoutParams(width, LayoutParams.WRAP_CONTENT, if (stack) 0f else 1f)
                second.layoutParams = LayoutParams(width, LayoutParams.WRAP_CONTENT, if (!stack && buttons) 1f else 0f).apply {
                    if (stack) topMargin = dimen(if (buttons) R.dimen.hp_footer_top_gap else R.dimen.hp_row_subtitle_gap)
                    else marginStart = gap
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun navigationRow(text: Int, iconRes: Int, click: () -> Unit): AppCompatButton {
        val iconSize = dimen(R.dimen.hp_nav_icon_size)
        val iconGap = dimen(R.dimen.hp_row_icon_gap)
        val dividerInset = (iconSize + iconGap).toFloat()
        return object : AppCompatButton(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                IosDivider.draw(this, canvas, dividerPaint, startOffset = dividerInset)
                super.dispatchDraw(canvas)
            }
        }.apply {
            setText(text)
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            translationZ = 0f
            setSingleLine(false)
            ellipsize = null
            breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextAppearance(R.style.HpText_Body)
            backgroundTintList = null
            fun rowBg(color: Int) = GradientDrawable().apply { setColor(context.getColor(color)) }
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rowBg(R.color.hp_press_highlight))
                addState(intArrayOf(android.R.attr.state_pressed), rowBg(R.color.hp_press_highlight))
                addState(intArrayOf(), rowBg(android.R.color.transparent))
            }
            setOnClickListener {
                if (isEnabled) {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    click()
                }
            }
            minWidth = 0
            minimumWidth = 0
            minimumHeight = dimen(R.dimen.hp_row_min_height)
            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = dimen(R.dimen.hp_row_v_padding)
            setPaddingRelative(padH, padV, padH, padV)
            compoundDrawablePadding = iconGap
            val leading = context.getDrawable(iconRes)?.mutate()?.apply {
                setBounds(0, 0, iconSize, iconSize)
            }
            val arrow = context.getDrawable(R.drawable.hp_ios_chevron)!!.mutate().apply {
                setTint(context.getColor(R.color.hp_label3))
                setBounds(0, 0, dimen(R.dimen.hp_chevron_width), dimen(R.dimen.hp_chevron_height))
            }
            setCompoundDrawablesRelative(leading, null, arrow, null)
            setWillNotDraw(false)
        }
    }

    private fun TextView.showText(value: String?) {
        visibility = if (value.isNullOrBlank()) GONE else VISIBLE
        if (text.toString() != value.orEmpty()) text = value.orEmpty()
    }

    private fun AppCompatButton.setBusy(busy: Boolean) {
        isEnabled = !busy
        alpha = if (busy) .5f else 1f
    }

    private fun label(style: Int) = TextView(context).apply {
        setTextAppearance(style)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }

    private fun button(text: Int, click: () -> Unit) = AppCompatButton(context).apply {
        setText(text)
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        translationZ = 0f
        setSingleLine(false)
        ellipsize = null
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        gravity = Gravity.CENTER
        setTextAppearance(R.style.HpText_Body_Tint)
        backgroundTintList = null
        emphasize(this, false)
        setOnClickListener {
            if (isEnabled) {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                click()
            }
        }
        minWidth = 0
        minimumWidth = 0
        minimumHeight = dimen(R.dimen.hp_connection_action_height)
        val gap = dimen(R.dimen.hp_connection_action_gap)
        setPadding(gap, gap, gap, gap)
    }

    private fun emphasize(button: AppCompatButton, primary: Boolean) {
        if (emphasized[button] == primary) return
        emphasized[button] = primary
        button.setTextColor(context.getColorStateList(if (primary) android.R.color.white else R.color.hp_action_text))
        val radius = dp(if (primary || button === openIssues) 24 else 14).toFloat()
        fun shape(color: Int) = GradientDrawable().apply {
            cornerRadius = radius
            setColor(context.getColor(color))
        }
        val color = if (primary) R.color.hp_enhancement_primary else R.color.hp_segment_bg
        button.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(shape(color), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(shape(color), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(), shape(color))
        }
    }

    private fun params(gap: Int? = null) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        if (gap != null) topMargin = dimen(gap)
    }

    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * Layered circular ring with soft inner backdrop disc, sweep-gradient arc, and tip highlight dot.
     * Supports idle, scanning spin, and animated 0-100 score.
     */
    private class ScoreRingView(context: Context) : View(context) {
        private val strokePx = 11.5f * resources.displayMetrics.density
        private val tipDotRadius = 3.2f * resources.displayMetrics.density
        private val arcBounds = RectF()
        private val shaderMatrix = Matrix()
        private val innerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = context.getColor(R.color.hp_diag_surface_inset)
        }
        private val innerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, 0.75f * resources.displayMetrics.density)
            color = context.getColor(R.color.hp_separator)
            alpha = 40
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            color = context.getColor(R.color.hp_diag_ring_track)
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            color = context.getColor(R.color.hp_tint)
        }
        private val tipHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(175, 255, 255, 255)
        }
        private var startColor = context.getColor(R.color.hp_tint)
        private var endColor = context.getColor(R.color.hp_diag_ring_blue_end)
        private var sweepDegrees = 0f
        private var startDegrees = -90f
        private var scanning = false
        private var lastTargetScore: Int? = null
        private var animator: ValueAnimator? = null
        private var sweepShader: SweepGradient? = null
        private var shaderDirty = true
        private val gradientColors = IntArray(3)
        private val gradientPositions = floatArrayOf(0f, 0.72f, 1f)

        fun setIdle(accent: Int, innerTint: Int) {
            stopAnimations()
            scanning = false
            lastTargetScore = null
            startColor = accent
            endColor = accent
            progressPaint.color = accent
            innerFillPaint.color = innerTint
            shaderDirty = true
            startDegrees = -90f
            sweepDegrees = 0f
            invalidate()
        }

        fun setScanning(startColor: Int, endColor: Int, innerTint: Int) {
            this.startColor = startColor
            this.endColor = endColor
            progressPaint.color = startColor
            innerFillPaint.color = innerTint
            shaderDirty = true
            if (scanning) {
                invalidate()
                return
            }
            stopAnimations()
            scanning = true
            lastTargetScore = null
            sweepDegrees = 96f
            if (ValueAnimator.areAnimatorsEnabled() && isShown && windowVisibility == View.VISIBLE) {
                startScanningAnimator()
            } else {
                startDegrees = -90f
                invalidate()
            }
        }

        private fun startScanningAnimator() {
            if (animator != null || !scanning || !ValueAnimator.areAnimatorsEnabled()) return
            animator = ValueAnimator.ofFloat(startDegrees, startDegrees + 360f).apply {
                duration = 920L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    startDegrees = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun setScore(score: Int, startColor: Int, endColor: Int, innerTint: Int) {
            val clamped = score.coerceIn(0, 100)
            val target = clamped * 3.6f
            this.startColor = startColor
            this.endColor = endColor
            progressPaint.color = startColor
            innerFillPaint.color = innerTint
            shaderDirty = true
            if (!scanning && lastTargetScore == clamped) {
                invalidate()
                return
            }
            val from = if (scanning) 0f else sweepDegrees
            stopAnimations()
            scanning = false
            lastTargetScore = clamped
            startDegrees = -90f
            if (ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow && from != target) {
                animator = ValueAnimator.ofFloat(from, target).apply {
                    duration = 460L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener {
                        sweepDegrees = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                sweepDegrees = target
                invalidate()
            }
        }

        fun stopAnimations() {
            animator?.cancel()
            animator = null
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == View.VISIBLE && isShown && windowVisibility == View.VISIBLE) {
                if (scanning) startScanningAnimator()
            } else {
                stopAnimations()
            }
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == View.VISIBLE && isShown) {
                if (scanning) startScanningAnimator()
            } else {
                stopAnimations()
            }
        }

        override fun onDetachedFromWindow() {
            stopAnimations()
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            shaderDirty = true
        }

        private fun rebuildShader(cx: Float, cy: Float) {
            gradientColors[0] = startColor
            gradientColors[1] = endColor
            gradientColors[2] = startColor
            val shader = SweepGradient(cx, cy, gradientColors, gradientPositions)
            sweepShader = shader
            progressPaint.shader = shader
            shaderDirty = false
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = strokePx / 2f + 2f
            arcBounds.set(inset, inset, width - inset, height - inset)
            if (arcBounds.width() <= 0f || arcBounds.height() <= 0f) return
            val cx = arcBounds.centerX()
            val cy = arcBounds.centerY()
            val radius = arcBounds.width() / 2f

            // Soft tinted inner disc behind the score number.
            val discRadius = (radius - strokePx * 0.78f).coerceAtLeast(0f)
            if (discRadius > 0f) {
                canvas.drawCircle(cx, cy, discRadius, innerFillPaint)
                canvas.drawCircle(cx, cy, discRadius, innerBorderPaint)
            }

            canvas.drawArc(arcBounds, 0f, 360f, false, trackPaint)
            if (sweepDegrees > 0f) {
                if (shaderDirty || sweepShader == null) {
                    rebuildShader(cx, cy)
                }
                sweepShader?.let { shader ->
                    shaderMatrix.setRotate(startDegrees - 8f, cx, cy)
                    shader.setLocalMatrix(shaderMatrix)
                    progressPaint.shader = shader
                }
                canvas.drawArc(arcBounds, startDegrees, sweepDegrees, false, progressPaint)
                if (!scanning && sweepDegrees in 12f..352f) {
                    val endRad = Math.toRadians((startDegrees + sweepDegrees).toDouble())
                    val tipX = cx + (radius * cos(endRad)).toFloat()
                    val tipY = cy + (radius * sin(endRad)).toFloat()
                    canvas.drawCircle(tipX, tipY, tipDotRadius, tipHighlightPaint)
                }
            }
        }
    }
}
