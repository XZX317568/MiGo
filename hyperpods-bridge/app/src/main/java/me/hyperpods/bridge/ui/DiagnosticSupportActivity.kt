package me.hyperpods.bridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.ViewModelProvider
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.AirPodsModels

/** Explicit, local preview precedes every export. The displayed snapshot is also the exported one. */
class DiagnosticSupportActivity : AppCompatActivity() {
    private val model by lazy { ViewModelProvider(this)[DiagnosticSupportModel::class.java] }
    private lateinit var scaffold: IosSubpageScaffold
    private lateinit var content: LinearLayout
    /** Whether this Activity opened directly into the report; recreation must keep the distinction. */
    private var startedInReportMode = false
    private var reportMode = false
    private var displayedText: String? = null
    private val saveDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = model.pendingSaveText
        model.pendingSaveText = null
        if (uri != null) {
            if (text == null) toast(R.string.support_export_expired) else model.save(uri, text)
        }
        if (model.current.snapshot == null && !model.current.busy) model.load()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startedInReportMode = savedInstanceState?.getBoolean("startedInReportMode")
            ?: intent.getBooleanExtra(EXTRA_REPORT, false)
        reportMode = savedInstanceState?.getBoolean("reportMode") ?: startedInReportMode
        if (model.pendingSaveText == null) model.pendingSaveText = savedInstanceState?.getString("pendingSaveText")
        scaffold = IosSubpageScaffold(this).apply {
            setTitle(if (reportMode) R.string.support_export_title else R.string.support_compatibility_title)
            onBack = { handleBack() }
        }
        content = scaffold.content
        setContentView(scaffold)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })
        model.state.observe(this) { state ->
            render(state)
            state.saveResult?.let { result ->
                toast(if (result) R.string.support_saved else R.string.support_save_failed)
                model.acknowledgeSave()
                if (model.current.snapshot == null) model.load()
            }
        }
        if (model.current.snapshot == null && !model.current.busy && model.pendingSaveText == null) model.load()
    }

    /** From compatibility the report is a pushed page; back returns to compatibility first. */
    private fun handleBack() {
        if (reportMode && !startedInReportMode) {
            reportMode = false
            scaffold.setTitle(R.string.support_compatibility_title)
            render(model.current)
            scaffold.scrollView.doOnNextLayout { it.scrollTo(0, 0) }
        } else {
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("reportMode", reportMode)
        outState.putBoolean("startedInReportMode", startedInReportMode)
        // Only the already-sanitized, previewed text enters saved instance state.
        outState.putString("pendingSaveText", model.pendingSaveText)
        super.onSaveInstanceState(outState)
    }

    private fun render(state: DiagnosticSupportState) {
        content.removeAllViews()
        displayedText = null
        if (state.snapshot == null) {
            content.addView(label(getString(if (state.failed) R.string.diag_scan_failed else R.string.diag_checking)), params())
            if (!state.busy) content.addView(button(R.string.diag_rescan) { model.load() }, params(R.dimen.hp_card_gap))
            return
        }
        if (reportMode) renderReport(state) else renderCompatibility(state)
    }

    // ── 本机兼容性 ────────────────────────────────────────────────────────────

    private fun renderCompatibility(state: DiagnosticSupportState) {
        val snapshot = state.snapshot ?: return
        val modelName = if (snapshot.modelAdapted) AirPodsModels.of(snapshot.headphoneModel).name
            else getString(R.string.support_model_unknown)
        val readyCount = snapshot.capabilities.count { it.availability == SupportAvailability.AVAILABLE }
        val unverifiedCount = snapshot.capabilities.count { it.availability == SupportAvailability.UNVERIFIED }
        val unavailableCount = snapshot.capabilities.count { it.availability == SupportAvailability.UNAVAILABLE }
        val summaryText = if (readyCount == snapshot.capabilities.size) {
            getString(R.string.support_compat_summary_all_ready, readyCount)
        } else {
            getString(R.string.support_compat_summary_fmt, readyCount, unverifiedCount, unavailableCount)
        }
        card(padded = true, gap = null) {
            tag = "support-compat-summary"
            addView(label(summaryText, R.style.HpText_EnhancementFeature), params())
        }
        content.addView(label(getString(R.string.support_device_section), R.style.HpText_SectionHeader).apply {
            isAccessibilityHeading = true
        }, params(R.dimen.hp_header_top_gap))
        card(padded = false, gap = R.dimen.hp_header_bottom_gap) {
            infoRow(R.string.support_phone_label, getString(R.string.support_phone_value_fmt,
                DiagnosticExport.safeMetadata(snapshot.phoneManufacturer), DiagnosticExport.safeMetadata(snapshot.phoneModel)))
            infoRow(R.string.support_android_label, getString(R.string.support_android_value_fmt,
                DiagnosticExport.safeMetadata(snapshot.androidRelease), snapshot.androidApi))
            infoRow(R.string.support_system_build_label, DiagnosticExport.safeMetadata(snapshot.systemBuild))
            infoRow(R.string.support_headphone_label, getString(R.string.support_headphone_value_fmt,
                modelName, DiagnosticExport.safeModel(snapshot.headphoneModel)))
            infoRow(R.string.support_model_support_label, getString(
                if (snapshot.modelAdapted) R.string.support_model_adapted else R.string.support_model_unconfirmed))
        }
        content.addView(label(getString(R.string.support_runtime_section), R.style.HpText_SectionHeader).apply {
            isAccessibilityHeading = true
        }, params(R.dimen.hp_header_top_gap))
        card(padded = false, gap = R.dimen.hp_header_bottom_gap) {
            for (capability in snapshot.capabilities) capabilityRow(capability)
        }
        content.addView(button(R.string.diag_rescan, !state.busy) { model.load() }, params(R.dimen.hp_card_gap))
        content.addView(button(R.string.support_export_preview, !state.busy, primary = true) {
            reportMode = true
            scaffold.setTitle(R.string.support_export_title)
            render(model.current)
            // This is a new page; ordinary state/save updates keep their reading position.
            scaffold.scrollView.doOnNextLayout { it.scrollTo(0, 0) }
        }, params(R.dimen.hp_connection_action_gap))
    }

    private fun isNarrowOrLargeText(): Boolean =
        resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.2f

    /** Left title / right value row; stacks vertically on narrow screens or large text scales. */
    private fun LinearLayout.infoRow(titleRes: Int, value: String) {
        val stacked = isNarrowOrLargeText()
        addView(dividedRow().apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
            addView(label(getString(titleRes), R.style.HpText_Body).apply {
                layoutParams = if (stacked) params()
                    else LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.38f)
            })
            addView(label(value, R.style.HpText_Body_Secondary).apply {
                gravity = if (stacked) Gravity.START else Gravity.END
                layoutParams = if (stacked) params(R.dimen.hp_row_subtitle_gap)
                    else LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.62f)
                        .apply { marginStart = dimen(R.dimen.hp_row_trailing_gap) }
            })
        }, params())
    }

    /** Capability name + short reason on the left, compact status pill on the right (or stacked below). */
    private fun LinearLayout.capabilityRow(capability: SupportCapabilityState) {
        val stacked = isNarrowOrLargeText()
        val showReason = capability.reason != SupportReason.HOST_UNCONFIRMED &&
            capability.reason != SupportReason.NOT_OBSERVED
        addView(dividedRow().apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(getString(capabilityTitle(capability.capability)), R.style.HpText_Body), params())
                if (showReason) {
                    addView(label(getString(reasonText(capability.reason)), R.style.HpText_Footnote),
                        params(R.dimen.hp_row_subtitle_gap))
                }
            }, if (stacked) params() else LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(statusPill(capability.availability, stacked))
        }, params())
    }

    /** Row container that paints the iOS top separator when it is not the card's first child. */
    private fun dividedRow(): LinearLayout {
        val padH = dimen(R.dimen.hp_row_h_padding)
        val padV = dimen(R.dimen.hp_row_v_padding)
        return object : LinearLayout(this) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                IosDivider.draw(this, canvas, dividerPaint)
                super.dispatchDraw(canvas)
            }
        }.apply {
            minimumHeight = dimen(R.dimen.hp_row_min_height)
            setPaddingRelative(padH, padV, padH, padV)
            setWillNotDraw(false)
        }
    }

    private fun statusPill(availability: SupportAvailability, stacked: Boolean = false): View = TextView(this).apply {
        val (bg, fg, text) = when (availability) {
            SupportAvailability.AVAILABLE ->
                Triple(R.color.hp_pill_green_bg, R.color.hp_pill_green_text, R.string.support_pill_ready)
            SupportAvailability.UNAVAILABLE ->
                Triple(R.color.hp_pill_orange_bg, R.color.hp_pill_orange_text, R.string.support_pill_unavailable)
            SupportAvailability.UNVERIFIED ->
                Triple(R.color.hp_pill_gray_bg, R.color.hp_pill_gray_text, R.string.diag_unknown)
        }
        setText(text)
        setTextAppearance(R.style.HpText_Footnote)
        setTextColor(getColor(fg))
        background = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_pill_radius)
            setColor(getColor(bg))
        }
        val h = dimen(R.dimen.hp_footer_h_padding)
        val v = dimen(R.dimen.hp_row_subtitle_gap)
        setPadding(h, v, h, v)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            if (stacked) topMargin = dimen(R.dimen.hp_row_subtitle_gap)
            else marginStart = dimen(R.dimen.hp_row_trailing_gap)
        }
    }

    // ── 脱敏诊断报告 ──────────────────────────────────────────────────────────

    private fun renderReport(state: DiagnosticSupportState) {
        val snapshot = state.snapshot ?: return
        val text = DiagnosticExport.render(snapshot)
        displayedText = text
        content.addView(label(getString(R.string.support_export_scope), R.style.HpText_SectionFooter), params())
        val copyBtn = button(R.string.support_copy, !state.busy, primary = true) {
            val preview = displayedText ?: return@button
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText(getString(R.string.support_export_title), preview))
            toast(R.string.support_copied)
        }.apply { tag = "support-copy" }
        val shareBtn = button(R.string.support_share, !state.busy) {
            val preview = displayedText ?: return@button
            runCatching {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, getString(R.string.support_export_title))
                    putExtra(Intent.EXTRA_TEXT, preview)
                }, getString(R.string.support_share)))
            }.onFailure { toast(R.string.support_share_failed) }
        }
        val saveBtn = button(R.string.support_save, !state.busy) {
            model.pendingSaveText = displayedText ?: return@button
            runCatching { saveDocument.launch("HyperPods-diagnostics.txt") }.onFailure {
                model.pendingSaveText = null
                toast(R.string.support_save_failed)
            }
        }
        val gap = dimen(R.dimen.hp_connection_action_gap)
        val buttons = listOf(copyBtn, shareBtn, saveBtn)
        val actionBar = object : LinearLayout(this) {
            private var stacked = isNarrowOrLargeText()

            init {
                tag = "support-report-actions"
                isBaselineAligned = false
                applyLayout(stacked)
            }

            private fun applyLayout(vertical: Boolean) {
                orientation = if (vertical) VERTICAL else HORIZONTAL
                buttons.forEachIndexed { idx, btn ->
                    val lp = if (vertical) {
                        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                            if (idx > 0) topMargin = gap
                        }
                    } else {
                        LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                            if (idx > 0) marginStart = gap
                        }
                    }
                    if (btn.parent == null) addView(btn, lp) else btn.layoutParams = lp
                }
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val mode = MeasureSpec.getMode(widthMeasureSpec)
                val width = MeasureSpec.getSize(widthMeasureSpec)
                val shouldStack = if (isNarrowOrLargeText()) {
                    true
                } else if (mode != MeasureSpec.UNSPECIFIED && width > 0) {
                    val slotWidth = (width - gap * (buttons.size - 1)) / buttons.size.toFloat()
                    buttons.any { btn ->
                        val needed = btn.paint.measureText(btn.text.toString()) +
                            btn.compoundPaddingLeft + btn.compoundPaddingRight
                        needed > slotWidth
                    }
                } else {
                    false
                }
                if (stacked != shouldStack) {
                    stacked = shouldStack
                    applyLayout(stacked)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        content.addView(actionBar, params(R.dimen.hp_card_gap))
        card(padded = true) {
            addView(label(text, R.style.HpText_Footnote).apply {
                tag = "diagnostic-export-preview"
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(0f, 1.35f)
                setTextColor(getColor(R.color.hp_label))
                setTextIsSelectable(true)
            }, params())
        }
    }

    private fun capabilityTitle(capability: SupportCapability): Int = when (capability) {
        SupportCapability.CONTROL -> R.string.support_cap_control
        SupportCapability.READBACK -> R.string.support_cap_readback
        SupportCapability.LOCAL_ADDRESS -> R.string.support_cap_address
        SupportCapability.VENDOR_ID -> R.string.support_cap_vendor
        SupportCapability.PRECISE_ROUTE -> R.string.support_cap_route
        SupportCapability.MULTI_DEVICE -> R.string.support_cap_multi
        SupportCapability.NATIVE_SETTINGS -> R.string.enhancement_cap_settings
        SupportCapability.NATIVE_HUB -> R.string.enhancement_cap_hub
        SupportCapability.OFFICIAL_WIDGET -> R.string.enhancement_cap_widget
    }

    private fun reasonText(reason: SupportReason): Int = when (reason) {
        SupportReason.HARDWARE_UNSUPPORTED -> R.string.support_reason_hardware
        SupportReason.MODEL_UNCONFIRMED -> R.string.support_reason_model
        SupportReason.SESSION_UNCONFIRMED, SupportReason.CONTROL_DISCONNECTED -> R.string.support_reason_connection
        SupportReason.HOST_UNCONFIRMED, SupportReason.NOT_OBSERVED -> R.string.support_reason_unknown
        SupportReason.HANDSHAKE_AND_MODEL_CONFIRMED -> R.string.support_reason_control
        SupportReason.LOCAL_ADDRESS_OBSERVED -> R.string.support_reason_address_ok
        SupportReason.LOCAL_ADDRESS_UNAVAILABLE -> R.string.support_reason_address
        SupportReason.VENDOR_HOOK_CONFIRMED, SupportReason.ROUTE_HOST_CONFIRMED,
        SupportReason.MULTIPOINT_ENVIRONMENT_CONFIRMED -> R.string.support_reason_host_ok
        SupportReason.VENDOR_HOOK_UNAVAILABLE, SupportReason.ROUTE_HOST_UNAVAILABLE -> R.string.support_reason_host
        SupportReason.SESSION_READBACK_OBSERVED -> R.string.support_reason_readback
        SupportReason.AWAITING_READBACK -> R.string.support_reason_readback_pending
        SupportReason.SNAPSHOT_EXPIRED -> R.string.support_reason_expired
        SupportReason.ENHANCEMENT_NOT_ENABLED -> R.string.support_reason_enhancement_not_enabled
        SupportReason.SYSTEM_ENHANCEMENTS_PAUSED -> R.string.enhancement_reason_paused
        SupportReason.HOST_WIRING_OBSERVED, SupportReason.NATIVE_CARD_WIRING_OBSERVED -> R.string.enhancement_reason_wired
        SupportReason.HOST_WIRING_UNAVAILABLE, SupportReason.NATIVE_CARD_WIRING_UNAVAILABLE -> R.string.enhancement_reason_unwired
    }

    private fun card(
        padded: Boolean = false,
        gap: Int? = R.dimen.hp_card_gap,
        block: LinearLayout.() -> Unit
    ) {
        content.addView(IosCard(this).apply {
            if (padded) {
                val pad = dimen(R.dimen.hp_row_h_padding)
                setPadding(pad, pad, pad, pad)
            } else {
                setPadding(0, 0, 0, 0)
            }
            block()
        }, params(gap))
    }
    private fun label(text: CharSequence, style: Int = R.style.HpText_Subheadline) = TextView(this).apply {
        setTextAppearance(style); this.text = text
    }
    private fun button(text: Int, enabled: Boolean = true, primary: Boolean = false, action: () -> Unit) = AppCompatButton(this).apply {
        setText(text); isAllCaps = false; gravity = Gravity.CENTER
        stateListAnimator = null; elevation = 0f; translationZ = 0f
        setTextAppearance(R.style.HpText_Body_Tint)
        if (primary) setTextColor(getColor(android.R.color.white))
        isEnabled = enabled; alpha = if (enabled) 1f else .5f
        minWidth = 0; minimumWidth = 0; minimumHeight = dimen(R.dimen.hp_connection_action_height)
        backgroundTintList = null
        val surface = if (primary) R.color.hp_enhancement_primary else R.color.hp_segment_bg
        fun shape(color: Int) = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_enhancement_button_radius)
            setColor(getColor(color))
        }
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), LayerDrawable(arrayOf(
                shape(surface), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_pressed), LayerDrawable(arrayOf(
                shape(surface), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(), shape(surface))
        }
        val pad = dimen(R.dimen.hp_connection_action_gap)
        setPadding(pad, pad, pad, pad)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            action()
        }
    }
    private fun params(gap: Int? = null) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { if (gap != null) topMargin = dimen(gap) }
    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()

    companion object {
        private const val EXTRA_REPORT = "report"
        fun open(context: Context, previewReport: Boolean = false) {
            context.startActivity(Intent(context, DiagnosticSupportActivity::class.java).putExtra(EXTRA_REPORT, previewReport))
        }
    }
}
