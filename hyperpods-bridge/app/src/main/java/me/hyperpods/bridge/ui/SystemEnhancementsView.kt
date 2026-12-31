package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RotateDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Observer
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.head.comms.HeadCallPermission
import me.hyperpods.bridge.service.SystemEnhancementPreferences
import java.lang.ref.WeakReference

/**
 * 本机系统增强配置清单与运行控制（暂停/恢复、兼容检查、技术详情）。
 */
class SystemEnhancementsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val catalog = SystemEnhancementCatalog
    private lateinit var runtimeBadge: FrameLayout
    private lateinit var runtimeBadgeIcon: ImageView
    private lateinit var runtimeTitle: TextView
    private lateinit var runtimeDetail: TextView
    private lateinit var runtimeAction: Button
    private var runtimePauseTarget: Boolean = true
    private lateinit var recoveryBanner: LinearLayout
    private lateinit var recoveryAction: Button
    private lateinit var recoveryDetail: TextView
    private lateinit var technicalDetails: LinearLayout
    private lateinit var technicalButton: Button
    private var technicalExpanded = false
    private val setupRows = linkedMapOf<EnhancementSetupChecklist.Surface, FrameLayout>()
    private val setupStates = linkedMapOf<EnhancementSetupChecklist.Surface, TextView>()
    private val setupActions = linkedMapOf<EnhancementSetupChecklist.Surface, Button>()
    private val setupChevrons = linkedMapOf<EnhancementSetupChecklist.Surface, ImageView>()
    private lateinit var setupCompatibilityFooter: LinearLayout
    private var setupItems = emptyList<EnhancementSetupChecklist.Item>()
    private val technicalStates = linkedMapOf<EnhancementSetupChecklist.Surface, TextView>()
    private var hostFacts: Map<String, EnhancementSetupReader.Host> = emptyMap()
    private var hubSetupDialog: android.app.Dialog? = null
    private var confirmDialog: android.app.Dialog? = null
    private val restoreObserver = Observer<HeadCallPermission.RestoreState> {
        if (isAttachedToWindow && isShown) refreshRuntime()
    }
    var onRuntimeChanged: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        setBackgroundResource(R.color.hp_support_page_bg)
        setPaddingRelative(
            dimen(R.dimen.hp_page_margin),
            dimen(R.dimen.hp_page_top_padding),
            dimen(R.dimen.hp_page_margin),
            dimen(R.dimen.hp_page_bottom_padding)
        )

        addRuntimeControls()
        addSetupChecklist()
        addTechnicalCard()
        addCoreFeatures()
        refreshRuntime()
    }

    private fun addRuntimeControls() {
        val card = IosCard(context).apply {
            tag = "enhancement-runtime"
            setPaddingRelative(0, 0, 0, 0)
        }
        val inset = dimen(R.dimen.hp_row_h_padding)
        val density = resources.displayMetrics.density
        val badgeSize = (38f * density).toInt()
        val statusHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(inset, dimen(R.dimen.hp_support_page_gap_content), inset, dimen(R.dimen.hp_support_page_gap_content))
        }
        runtimeBadge = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.hp_enhancement_success_bg))
            }
        }
        runtimeBadgeIcon = ImageView(context).apply {
            setImageResource(R.drawable.hp_ios_ic_status_ok)
            setColorFilter(color(R.color.hp_enhancement_success))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        runtimeBadge.addView(runtimeBadgeIcon, FrameLayout.LayoutParams(
            (20f * density).toInt(), (20f * density).toInt(), Gravity.CENTER))
        statusHeader.addView(runtimeBadge, LayoutParams(badgeSize, badgeSize).apply {
            marginEnd = dimen(R.dimen.hp_support_page_gap_action)
        })
        val statusTexts = LinearLayout(context).apply { orientation = VERTICAL }
        runtimeTitle = label(R.string.enhanced_setup_access_on, R.style.HpText_EnhancementFeature).apply {
            isAccessibilityHeading = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        runtimeDetail = label(R.string.enhanced_setup_paused_detail, R.style.HpText_SupportDetail)
        statusTexts.addView(runtimeTitle)
        statusTexts.addView(runtimeDetail, contentParams(R.dimen.hp_row_subtitle_gap))
        statusHeader.addView(statusTexts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        card.addView(statusHeader)

        val compatRow = flatListButton(R.string.enhanced_setup_check, showChevron = true, showTopDivider = true).apply {
            tag = "enhancement-compatibility-check"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                DiagnosticSupportActivity.open(context)
            }
        }
        card.addView(compatRow, contentParams())

        runtimeAction = flatListButton(R.string.enhancement_pause_action, showChevron = false, showTopDivider = true).apply {
            tag = "enhancement-pause-action"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                if (!SystemEnhancementPreferences.setPaused(context, runtimePauseTarget)) {
                    Toast.makeText(context, R.string.enhancement_save_failed, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                DailyReadiness.invalidate()
                refreshRuntime()
                onRuntimeChanged?.invoke()
            }
        }
        card.addView(runtimeAction, contentParams())

        recoveryBanner = LinearLayout(context).apply {
            orientation = VERTICAL
            tag = "enhancement-call-recovery-banner"
            val pad = dimen(R.dimen.hp_support_page_gap_content)
            setPaddingRelative(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                cornerRadius = resources.getDimension(R.dimen.hp_support_page_cta_radius)
                setColor(color(R.color.hp_recovery_banner_bg))
                setStroke(dimen(R.dimen.hp_support_outline_width), color(R.color.hp_recovery_banner_stroke))
            }
        }
        val bannerHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val alertSize = dimen(R.dimen.hp_support_page_chevron_box)
        val badge = TextView(context).apply {
            text = "!"
            gravity = Gravity.CENTER
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(color(android.R.color.white))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.hp_recovery_banner_accent))
            }
        }
        bannerHeader.addView(badge, LayoutParams(alertSize, alertSize).apply {
            marginEnd = dimen(R.dimen.hp_support_page_gap_label)
        })
        bannerHeader.addView(label(R.string.enhancement_call_recovery_title, R.style.HpText_SupportBody).apply {
            setTextColor(color(R.color.hp_recovery_banner_accent))
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        recoveryDetail = label(R.string.enhancement_call_restore_pending, R.style.HpText_SupportDetail).apply {
            tag = "enhancement-call-recovery-detail"
            setTextColor(color(R.color.hp_text_primary))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        recoveryAction = action(R.string.enhancement_call_restore_action, false).apply {
            tag = "enhancement-call-recovery"
            setTextColor(color(R.color.hp_recovery_banner_accent))
            background = borderedActionBackground(R.color.hp_card_bg, R.color.hp_recovery_banner_stroke)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                if (HeadCallPermission.isRestoring) return@setOnClickListener
                val settings = me.hyperpods.bridge.head.HeadSettings(context)
                if (settings.enabled && settings.calls) { refreshRuntime(); return@setOnClickListener }
                confirmDialog?.dismiss()
                confirmDialog = showFloatingConfirmSheet(
                    context = context,
                    titleRes = R.string.enhancement_call_restore_action,
                    messageRes = R.string.enhancement_call_restore_confirm,
                    confirmRes = R.string.enhancement_call_restore_action,
                ) {
                    if (HeadCallPermission.isRestoring) return@showFloatingConfirmSheet
                    val page = WeakReference(this@SystemEnhancementsView)
                    HeadCallPermission.restore(context) { restored ->
                        val current = page.get()?.takeIf { it.isAttachedToWindow && it.isShown }
                            ?: return@restore
                        current.refreshRuntime()
                        Toast.makeText(current.context, if (restored) R.string.enhancement_call_restore_done
                            else R.string.enhancement_call_restore_failed, Toast.LENGTH_LONG).show()
                        current.onRuntimeChanged?.invoke()
                    }
                }.also { dialog ->
                    dialog.setOnDismissListener { if (confirmDialog === dialog) confirmDialog = null }
                }
            }
        }
        recoveryBanner.addView(bannerHeader, contentParams())
        recoveryBanner.addView(recoveryDetail, contentParams(R.dimen.hp_support_page_gap_label))
        recoveryBanner.addView(recoveryAction, contentParams(R.dimen.hp_support_page_gap_action))
        card.addView(recoveryBanner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = inset
            marginEnd = inset
            topMargin = dimen(R.dimen.hp_support_page_gap_label)
            bottomMargin = inset
        })
        addView(card, contentParams())
    }

    fun refreshRuntime() {
        val paused = SystemEnhancementPreferences.paused(context)
        runtimePauseTarget = !paused
        val snapshot = HpControlBus.readForDisplay<ControlUiSnapshot?>(null, { it }) {
            it.uiSnapshot?.let(ControlUiSnapshotCodec::decode)
        }
        if (hostFacts.isEmpty()) hostFacts = EnhancementSetupReader.hosts(context)
        val items = EnhancementSetupChecklist.evaluate(snapshot, SystemClock.elapsedRealtime(),
            hostFacts.mapValues { it.value.installed }, paused = paused)
        setupItems = items
        val readyCount = items.count { it.environmentReady }
        runtimeTitle.setText(if (paused) R.string.enhanced_setup_access_paused else R.string.enhanced_setup_access_on)
        runtimeDetail.text = if (paused) context.getString(R.string.enhanced_setup_paused_detail)
            else context.getString(R.string.enhanced_setup_ready_count, readyCount)
        runtimeBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color(if (paused || readyCount == 0) R.color.hp_pill_gray_bg else R.color.hp_enhancement_success_bg))
        }
        runtimeBadgeIcon.setImageResource(when { paused -> R.drawable.hp_ios_ic_status_pause
            readyCount == 0 -> R.drawable.hp_ios_ic_info; else -> R.drawable.hp_ios_ic_status_ok })
        if (!paused && readyCount == 0) runtimeBadgeIcon.clearColorFilter()
        else runtimeBadgeIcon.setColorFilter(color(if (paused) R.color.hp_pill_gray_text else R.color.hp_enhancement_success))
        runtimeAction.setText(if (paused) R.string.enhancement_resume_action else R.string.enhancement_pause_action)
        runtimeAction.setTextColor(color(if (paused) R.color.hp_text_tint else R.color.hp_red))
        val collapseUnsupported = items.count { it.state == EnhancementSetupChecklist.State.UNSUPPORTED } >= 2
        setupCompatibilityFooter.visibility = if (collapseUnsupported) View.VISIBLE else View.GONE
        items.forEach { item ->
            val isUnsupported = item.state == EnhancementSetupChecklist.State.UNSUPPORTED
            val actionButton = setupActions.getValue(item.surface)
            val rowText = context.getString(
                if (isUnsupported) R.string.enhanced_setup_check
                else setupCopy(item.surface).third)
            actionButton.text = rowText
            actionButton.contentDescription = context.getString(setupCopy(item.surface).first) + "，" + rowText
            actionButton.visibility = if (isUnsupported && collapseUnsupported) View.GONE else View.VISIBLE
            setupChevrons.getValue(item.surface).visibility =
                if (isUnsupported && collapseUnsupported) View.GONE else View.VISIBLE
            val row = setupRows.getValue(item.surface)
            if (isUnsupported && collapseUnsupported) {
                row.setBackgroundResource(R.drawable.hp_ios_row_bg)
                row.isClickable = true
                row.isFocusable = true
                row.setOnClickListener { DiagnosticSupportActivity.open(context) }
            } else {
                row.background = null
                row.isClickable = false
                row.isFocusable = false
                row.setOnClickListener(null)
            }
            val (stateRes, pillBg, pillFg) = when (item.state) {
                EnhancementSetupChecklist.State.AVAILABLE -> Triple(
                    R.string.enhanced_setup_available, R.color.hp_pill_green_bg, R.color.hp_pill_green_text)
                EnhancementSetupChecklist.State.UNCONFIRMED -> Triple(
                    R.string.enhanced_setup_unconfirmed, R.color.hp_pill_gray_bg, R.color.hp_pill_gray_text)
                EnhancementSetupChecklist.State.PAUSED -> Triple(
                    R.string.enhanced_setup_paused, R.color.hp_pill_gray_bg, R.color.hp_pill_gray_text)
                EnhancementSetupChecklist.State.NEEDS_SETUP -> Triple(
                    R.string.enhanced_setup_pending, R.color.hp_pill_orange_bg, R.color.hp_pill_orange_text)
                EnhancementSetupChecklist.State.UNSUPPORTED -> Triple(
                    R.string.enhanced_setup_unsupported, R.color.hp_pill_gray_bg, R.color.hp_pill_gray_text)
                EnhancementSetupChecklist.State.ON_DEMAND -> Triple(
                    R.string.enhanced_setup_verify, R.color.hp_pill_gray_bg, R.color.hp_pill_gray_text)
            }
            val stateText = context.getString(stateRes)
            setupStates.getValue(item.surface).apply {
                val description = context.getString(setupCopy(item.surface).first) + " · " + stateText
                if (contentDescription?.toString() != description) contentDescription = description
                if (text.toString() != stateText) text = stateText
                setTextColor(color(pillFg))
                background = shape(pillBg, R.dimen.hp_pill_radius)
            }
            val host = item.surface.hostPackage
            technicalStates.getValue(item.surface).text = context.getString(
                R.string.enhanced_setup_technical_item,
                host ?: context.getString(R.string.enhanced_setup_no_host),
                host?.let { hostFacts[it]?.version } ?: context.getString(R.string.enhanced_setup_host_unknown),
                item.reason
            )
        }
        val settings = me.hyperpods.bridge.head.HeadSettings(context)
        val pending = HeadCallPermission.hasPendingRestore(context)
        val restoringPermission = HeadCallPermission.isRestoring
        val canRestore = pending && (!settings.enabled || !settings.calls)
        val recoveryVisibility = if (canRestore) View.VISIBLE else View.GONE
        recoveryBanner.visibility = recoveryVisibility
        recoveryDetail.visibility = recoveryVisibility
        recoveryAction.visibility = recoveryVisibility
        recoveryAction.isEnabled = !restoringPermission
        ViewCompat.setStateDescription(recoveryAction, if (restoringPermission)
            context.getString(R.string.enhancement_call_restoring) else null)
        recoveryDetail.setText(when {
            restoringPermission -> R.string.enhancement_call_restoring
            HeadCallPermission.restoreState.value?.result == false -> R.string.enhancement_call_restore_failed
            else -> R.string.enhancement_call_restore_pending
        })
    }

    private fun addSetupChecklist() {
        addView(label(R.string.enhanced_setup_title, R.style.HpText_SectionHeader).apply {
            tag = "enhancement-setup-heading"
            isAccessibilityHeading = true
        }, contentParams(R.dimen.hp_support_page_gap_section))
        val card = IosCard(context).apply {
            tag = "enhancement-setup"
            setPaddingRelative(0, 0, 0, 0)
        }
        EnhancementSetupChecklist.Surface.entries.forEachIndexed { index, surface ->
            card.addView(setupRow(surface, showTopDivider = index > 0))
        }
        setupCompatibilityFooter = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            addView(flatListButton(R.string.onboarding_compatibility_entry, showChevron = true, showTopDivider = true).apply {
                tag = "setup-compatibility-summary"
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    DiagnosticSupportActivity.open(context)
                }
            }, contentParams())
        }
        card.addView(setupCompatibilityFooter, contentParams())
        addView(card, contentParams(R.dimen.hp_support_page_gap_label))
        addView(label(R.string.enhanced_setup_detail, R.style.HpText_SectionFooter), contentParams())
    }

    private fun setupRow(surface: EnhancementSetupChecklist.Surface, showTopDivider: Boolean): View {
        val (title, detail, actionTitle) = setupCopy(surface)
        val iconSize = dimen(R.dimen.hp_nav_icon_size)
        val iconGap = dimen(R.dimen.hp_nav_icon_gap)
        val horizontalPadding = dimen(R.dimen.hp_row_h_padding)
        val verticalPadding = dimen(R.dimen.hp_support_page_gap_action)
        val row = object : FrameLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (showTopDivider) {
                    IosDivider.draw(this, canvas, dividerPaint,
                        startOffset = (iconSize + iconGap).toFloat())
                }
            }
        }.apply {
            setWillNotDraw(!showTopDivider)
            minimumHeight = (62f * resources.displayMetrics.density).toInt()
        }
        setupRows[surface] = row
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
        }
        val item = catalog.groups.flatMap { it.items }.singleOrNull { it.key == surface.key }
        val iconRes = item?.let(catalog::iconRes) ?: R.drawable.hp_enhancement_bluetooth
        val tileColor = item?.let(catalog::tileColor) ?: R.color.hp_tile_blue
        head.addView(IconTile.create(context, iconRes, tileColor, iconSize),
            LayoutParams(iconSize, iconSize).apply { marginEnd = iconGap })
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(label(title, R.style.HpText_EnhancementFeature))
        texts.addView(label(detail, R.style.HpText_SupportDetail).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, contentParams(R.dimen.hp_row_subtitle_gap))
        val pill = label(R.string.enhanced_setup_pending, R.style.HpText_Footnote).apply {
            tag = "setup-${surface.runtimeId}-state"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            val h = (8f * resources.displayMetrics.density).toInt()
            val v = (3f * resources.displayMetrics.density).toInt()
            setPaddingRelative(h, v, h, v)
        }
        setupStates[surface] = pill
        val chevron = ImageView(context).apply {
            setImageDrawable(ContextCompat.getDrawable(context, R.drawable.hp_ios_chevron)?.mutate())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        setupChevrons[surface] = chevron
        val narrow = resources.configuration.screenWidthDp < 360 ||
            resources.configuration.fontScale > 1.2f
        if (narrow) {
            head.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            texts.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT).apply {
                topMargin = dimen(R.dimen.hp_row_subtitle_gap)
            })
        } else {
            head.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            head.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT).apply {
                marginStart = dimen(R.dimen.hp_row_trailing_gap)
            })
        }
        head.addView(chevron, LayoutParams(dimen(R.dimen.hp_chevron_width),
            dimen(R.dimen.hp_chevron_height)).apply {
            marginStart = (8f * resources.displayMetrics.density).toInt()
        })
        row.addView(head, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))

        // 整行透明按钮：保留测试 tag 与文字语义，去掉行底突兀的大灰胶囊按钮
        val overlayButton = AppCompatButton(context).apply {
            tag = "setup-${surface.runtimeId}-action"
            setupActions[surface] = this
            setText(actionTitle)
            setTextColor(android.graphics.Color.TRANSPARENT)
            setBackgroundResource(R.drawable.hp_ios_row_bg)
            isAllCaps = false
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                if (setupItems.firstOrNull { it.surface == surface }?.state ==
                    EnhancementSetupChecklist.State.UNSUPPORTED) {
                    DiagnosticSupportActivity.open(context)
                    return@setOnClickListener
                }
                when (surface) {
                    EnhancementSetupChecklist.Surface.BLUETOOTH -> runCatching {
                        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure { Toast.makeText(context, R.string.enhanced_setup_open_failed, Toast.LENGTH_LONG).show() }
                    EnhancementSetupChecklist.Surface.HUB -> showHubSetup()
                    EnhancementSetupChecklist.Surface.ISLAND -> openHostPage("presentation")
                    EnhancementSetupChecklist.Surface.WIDGET -> openHostPage("lab")
                    EnhancementSetupChecklist.Surface.MULTI_DEVICE -> openHostPage("connect")
                }
            }
        }
        row.addView(overlayButton, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        return row
    }

    private fun flatListButton(textRes: Int, showChevron: Boolean, showTopDivider: Boolean): Button {
        val horizontal = dimen(R.dimen.hp_row_h_padding)
        val vertical = (13f * resources.displayMetrics.density).toInt()
        return object : AppCompatButton(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (showTopDivider) {
                    IosDivider.draw(this, canvas, dividerPaint, startOffset = 0f)
                }
            }
        }.apply {
            setWillNotDraw(!showTopDivider)
            setText(textRes)
            setTextAppearance(R.style.HpText_Body)
            setTextColor(color(R.color.hp_text_primary))
            setBackgroundResource(R.drawable.hp_ios_row_bg)
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minWidth = 0
            minimumWidth = 0
            minHeight = dimen(R.dimen.hp_support_page_disclosure_height)
            minimumHeight = minHeight
            setPaddingRelative(horizontal, vertical, horizontal, vertical)
            stateListAnimator = null
            if (showChevron) {
                val chevron = ContextCompat.getDrawable(context, R.drawable.hp_ios_chevron)?.mutate()
                chevron?.setBounds(0, 0, dimen(R.dimen.hp_chevron_width), dimen(R.dimen.hp_chevron_height))
                setCompoundDrawablesRelative(null, null, chevron, null)
                compoundDrawablePadding = dimen(R.dimen.hp_support_page_gap_label)
            }
        }
    }

    private fun addTechnicalCard() {
        val inset = dimen(R.dimen.hp_row_h_padding)
        val details = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                IosDivider.draw(this, canvas, dividerPaint, startOffset = 0f)
            }
        }.apply {
            orientation = VERTICAL
            setWillNotDraw(false)
            setPaddingRelative(inset, dimen(R.dimen.hp_support_page_gap_action), inset, inset)
            tag = "enhancement-technical-details"
            addView(label(R.string.enhanced_setup_technical_intro, R.style.HpText_SupportDetail))
            EnhancementSetupChecklist.Surface.entries.forEach { surface ->
                val text = label(R.string.enhanced_setup_host_unknown, R.style.HpText_SupportDetail)
                technicalStates[surface] = text
                addView(text, contentParams(R.dimen.hp_support_page_gap_content))
            }
            addView(label(R.string.enhancement_reload_note, R.style.HpText_SupportDetail),
                contentParams(R.dimen.hp_support_page_gap_content))
            addView(flatListButton(R.string.enhanced_setup_copy_adaptation, showChevron = false, showTopDivider = true).apply {
                tag = "enhancement-copy-adaptation"
                setTextColor(color(R.color.hp_text_tint))
                setPaddingRelative(0, dimen(R.dimen.hp_support_page_gap_action), 0, 0)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    copyAdaptationInfo()
                }
            }, contentParams(R.dimen.hp_support_page_gap_content))
        }
        technicalDetails = details
        val card = disclosureCard("enhancement-technical",
            R.string.enhanced_setup_technical, details) { button ->
            technicalButton = button
            button.tag = "enhancement-technical-toggle"
            button.setOnClickListener {
                button.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                setTechnicalExpanded(!technicalExpanded)
            }
        }
        addView(card, contentParams(R.dimen.hp_card_gap))
        setTechnicalExpanded(false)
    }

    private fun copyAdaptationInfo() {
        val paused = SystemEnhancementPreferences.paused(context)
        val model = HpControlBus.visibleModelNumber()
        val text = AdaptationReportFormatter.format(
            headphoneModel = model,
            paused = paused,
            items = setupItems,
            packageVersions = AdaptationReportFormatter.readPackageVersions(context),
        )
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (clipboard == null) {
            Toast.makeText(context, R.string.enhanced_setup_open_failed, Toast.LENGTH_SHORT).show()
            return
        }
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("MiGo adaptation info", text))
        Toast.makeText(context, R.string.enhanced_setup_copy_adaptation_done, Toast.LENGTH_LONG).show()
    }

    private fun disclosureCard(tagValue: String, titleRes: Int,
        details: View, bind: (Button) -> Unit): IosCard {
        val card = IosCard(context).apply {
            tag = tagValue
            setPaddingRelative(0, 0, 0, 0)
        }
        card.addView(flatListButton(titleRes, showChevron = false, showTopDivider = false).also(bind), contentParams())
        card.addView(details, contentParams())
        return card
    }

    private fun setupCopy(surface: EnhancementSetupChecklist.Surface): Triple<Int, Int, Int> = when (surface) {
        EnhancementSetupChecklist.Surface.BLUETOOTH -> Triple(R.string.enhanced_setup_bluetooth,
            R.string.enhanced_setup_bluetooth_detail, R.string.enhanced_setup_open_bluetooth)
        EnhancementSetupChecklist.Surface.HUB -> Triple(R.string.enhanced_setup_hub,
            R.string.enhanced_setup_hub_detail, R.string.enhanced_setup_open_guide)
        EnhancementSetupChecklist.Surface.ISLAND -> Triple(R.string.enhanced_setup_island,
            R.string.enhanced_setup_island_detail, R.string.enhanced_setup_open_island)
        EnhancementSetupChecklist.Surface.WIDGET -> Triple(R.string.enhanced_setup_widget,
            R.string.enhanced_setup_widget_detail, R.string.enhanced_setup_open_widget)
        EnhancementSetupChecklist.Surface.MULTI_DEVICE -> Triple(R.string.enhanced_setup_multi,
            R.string.enhanced_setup_multi_detail, R.string.enhanced_setup_open_connect)
    }

    private fun animateLayoutChange() {
        if (isAttachedToWindow && isShown && ValueAnimator.areAnimatorsEnabled()) {
            TransitionManager.beginDelayedTransition(this, AutoTransition().apply {
                duration = 180L
                interpolator = DecelerateInterpolator()
            })
        }
    }

    private fun setTechnicalExpanded(expanded: Boolean) {
        if (technicalExpanded != expanded) animateLayoutChange()
        technicalExpanded = expanded
        technicalDetails.visibility = if (expanded) View.VISIBLE else View.GONE
        technicalButton.setText(if (expanded) R.string.enhanced_setup_technical_close else R.string.enhanced_setup_technical)
        styleDisclosure(technicalButton, expanded)
        describeExpansion(technicalButton, expanded)
    }

    private fun showHubSetup() {
        hubSetupDialog?.dismiss()
        val density = resources.displayMetrics.density
        val inset = dimen(R.dimen.hp_row_h_padding)
        val sheet = FloatingSheetPanel(context).apply {
            orientation = VERTICAL
            tag = "hub-setup-sheet"
            clipChildren = true
            clipToOutline = true
            elevation = 0f
            setPaddingRelative(inset, dimen(R.dimen.hp_support_page_gap_action), inset, inset)
            background = GradientDrawable().apply {
                cornerRadius = resources.getDimension(R.dimen.hp_update_sheet_radius)
                setColor(color(R.color.hp_card_bg))
            }
        }
        val grabber = View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                cornerRadius = 2f * density
                setColor(color(R.color.hp_label3))
            }
        }
        sheet.addView(grabber, LayoutParams((36f * density).toInt(), (4f * density).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dimen(R.dimen.hp_support_page_gap_content)
        })
        val stepBadge = label(R.string.enhanced_setup_hub_step_badge, R.style.HpText_EnhancementBadge).apply {
            val h = dimen(R.dimen.hp_footer_h_padding)
            val v = dimen(R.dimen.hp_row_subtitle_gap)
            setPaddingRelative(h, v, h, v)
            background = shape(R.color.hp_enhancement_soft, R.dimen.hp_pill_radius)
        }
        sheet.addView(stepBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        sheet.addView(label(R.string.enhanced_setup_hub, R.style.HpText_SupportCardTitle).apply {
            isAccessibilityHeading = true
        }, contentParams(R.dimen.hp_support_page_gap_label))
        val body = label(R.string.enhanced_setup_hub_steps, R.style.HpText_Body).apply {
            tag = "hub-setup-steps"
            setLineSpacing(dimen(R.dimen.hp_support_page_gap_small).toFloat(), 1f)
        }
        val scroll = NestedScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        sheet.scroller = scroll
        sheet.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dimen(R.dimen.hp_support_page_gap_action)
        })
        val repairButton = action(R.string.enhanced_setup_open_repair, primary = true).apply {
            tag = "hub-setup-repair"
        }
        val closeButton = action(R.string.enhanced_setup_close, primary = false).apply {
            tag = "hub-setup-close"
        }
        sheet.addView(repairButton, contentParams(R.dimen.hp_support_page_gap_section))
        sheet.addView(closeButton, contentParams(R.dimen.hp_support_page_gap_label))

        val safeMargin = (16f * density).toInt()
        val bottomFloat = (10f * density + .5f).toInt()
        val container = FrameLayout(context).apply {
            tag = "hub-setup-container"
            clipChildren = false
            setPadding(safeMargin, 0, safeMargin, bottomFloat)
            addView(sheet, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(context, R.style.HpFloatingBottomSheetDialog)
        dialog.setContentView(container)
        dialog.setCancelable(true)
        repairButton.setOnClickListener {
            dialog.dismiss()
            openHostPage("lab")
        }
        closeButton.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (hubSetupDialog === dialog) hubSetupDialog = null
        }
        hubSetupDialog = dialog
        dialog.show()
        configureFloatingSheet(dialog, container)
    }

    private fun openHostPage(route: String) {
        var host: Context? = context
        while (host is android.content.ContextWrapper) {
            if (host is IosHost) {
                host.openPage(route)
                return
            }
            host = host.baseContext
        }
        Toast.makeText(context, R.string.enhanced_setup_open_failed, Toast.LENGTH_LONG).show()
    }

    private fun addCoreFeatures() {
        val group = catalog.groups.single { it.category == SystemEnhancementCatalog.Category.APP_CORE }
        val inset = dimen(R.dimen.hp_row_h_padding)
        val intro = label(catalog.introductionRes, R.style.HpText_EnhancementDetail).apply {
            setPaddingRelative(inset, dimen(R.dimen.hp_support_page_gap_action), inset, dimen(R.dimen.hp_support_page_gap_label))
        }
        val details = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                IosDivider.draw(this, canvas, dividerPaint, startOffset = 0f)
            }
        }.apply {
            orientation = VERTICAL
            setWillNotDraw(false)
            visibility = View.GONE
            tag = "enhancements-free-details"
            addView(intro)
            group.items.forEach { addView(featureRow(it),
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
        }
        val card = disclosureCard("enhancements-free",
            R.string.system_enhancements_show_free, details) { button ->
            button.tag = "enhancements-free-toggle"
            styleDisclosure(button, expanded = false)
            describeExpansion(button, false)
            button.setOnClickListener {
                setCoreExpanded(details.visibility != View.VISIBLE)
            }
        }
        addView(card, contentParams(R.dimen.hp_card_gap))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        hostFacts = emptyMap()
        HeadCallPermission.restoreState.observeForever(restoreObserver)
        refreshRuntime()
    }

    override fun onDetachedFromWindow() {
        hubSetupDialog?.dismiss()
        hubSetupDialog = null
        confirmDialog?.dismiss()
        confirmDialog = null
        HeadCallPermission.restoreState.removeObserver(restoreObserver)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE && ::recoveryAction.isInitialized) {
            hostFacts = emptyMap()
            refreshRuntime()
        }
    }

    internal fun saveEditorState(): Bundle = Bundle().apply {
        putBoolean("technical", technicalExpanded)
        putBoolean("free", findViewWithTag<View>("enhancements-free-details").visibility == View.VISIBLE)
    }

    internal fun restoreEditorState(state: Bundle) {
        refreshRuntime()
        setCoreExpanded(state.getBoolean("free"))
        setTechnicalExpanded(state.getBoolean("technical"))
    }

    private fun setCoreExpanded(expanded: Boolean) {
        val details = findViewWithTag<View>("enhancements-free-details")
        if ((details.visibility == View.VISIBLE) != expanded) animateLayoutChange()
        details.visibility = if (expanded) View.VISIBLE else View.GONE
        findViewWithTag<Button>("enhancements-free-toggle").apply {
            setText(if (expanded) R.string.system_enhancements_hide_free else R.string.system_enhancements_show_free)
            styleDisclosure(this, expanded)
            describeExpansion(this, expanded)
        }
    }

    private fun describeExpansion(button: View, expanded: Boolean) {
        ViewCompat.setStateDescription(button, context.getString(
            if (expanded) R.string.system_enhancements_expanded else R.string.system_enhancements_collapsed))
    }

    private fun label(textRes: Int, style: Int): TextView =
        TextView(context, null, 0, style).apply {
            setText(textRes)
            layoutParams = contentParams()
        }

    private fun dimen(id: Int): Int = resources.getDimensionPixelSize(id)

    private fun color(id: Int) = ContextCompat.getColor(context, id)

    private fun contentParams(topGap: Int? = null) =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            if (topGap != null) topMargin = dimen(topGap)
        }

    private fun shape(colorRes: Int, radiusRes: Int = R.dimen.hp_enhancement_control_radius) = GradientDrawable().apply {
        cornerRadius = resources.getDimension(radiusRes)
        setColor(color(colorRes))
    }

    private fun action(textRes: Int, primary: Boolean): Button = AppCompatButton(context).apply {
        setText(textRes)
        setTextAppearance(R.style.HpText_SupportBody)
        isAllCaps = false
        gravity = Gravity.CENTER
        minWidth = 0
        minimumWidth = 0
        minHeight = dimen(R.dimen.hp_support_page_action_height)
        minimumHeight = minHeight
        val gap = dimen(R.dimen.hp_connection_action_gap)
        setPaddingRelative(gap, gap, gap, gap)
        stateListAnimator = null
        styleAction(this, primary)
    }

    private fun styleAction(button: Button, primary: Boolean, filled: Boolean = true) {
        button.backgroundTintList = null
        button.setTextColor(context.getColorStateList(if (primary) android.R.color.white else R.color.hp_action_text))
        val surface = when {
            primary -> R.color.hp_enhancement_primary
            filled -> R.color.hp_segment_bg
            else -> android.R.color.transparent
        }
        button.background = actionBackground(surface, R.dimen.hp_enhancement_button_radius)
    }

    private fun actionBackground(surface: Int, radiusRes: Int = R.dimen.hp_enhancement_button_radius) =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(shape(surface, radiusRes), shape(R.color.hp_press_highlight, radiusRes))))
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(shape(surface, radiusRes), shape(R.color.hp_press_highlight, radiusRes))))
            addState(intArrayOf(), shape(surface, radiusRes))
        }

    private fun borderedActionBackground(surface: Int, stroke: Int): StateListDrawable {
        val radiusRes = R.dimen.hp_enhancement_button_radius
        val base = {
            GradientDrawable().apply {
                cornerRadius = resources.getDimension(radiusRes)
                setColor(color(surface))
                setStroke(dimen(R.dimen.hp_support_outline_width), color(stroke))
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(base(), shape(R.color.hp_press_highlight, radiusRes))))
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(base(), shape(R.color.hp_press_highlight, radiusRes))))
            addState(intArrayOf(), base())
        }
    }

    private fun styleDisclosure(button: Button, expanded: Boolean) {
        button.backgroundTintList = null
        button.setBackgroundResource(R.drawable.hp_ios_row_bg)
        button.setTextColor(color(R.color.hp_text_primary))
        button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        button.minHeight = dimen(R.dimen.hp_support_page_disclosure_height)
        button.minimumHeight = button.minHeight
        val inset = dimen(R.dimen.hp_row_h_padding)
        val vertical = (13f * resources.displayMetrics.density).toInt()
        button.setPaddingRelative(inset, vertical, inset, vertical)
        val chevron = ContextCompat.getDrawable(context, R.drawable.hp_ios_chevron)!!.mutate()
        val square = LayerDrawable(arrayOf(chevron)).mutate() as LayerDrawable
        square.setLayerSize(0, dimen(R.dimen.hp_chevron_width), dimen(R.dimen.hp_chevron_height))
        square.setLayerGravity(0, Gravity.CENTER)
        val arrow = RotateDrawable().apply {
            drawable = square
            fromDegrees = 0f
            toDegrees = 90f
            level = if (expanded) 10000 else 0
            val size = dimen(R.dimen.hp_support_page_chevron_box)
            setBounds(0, 0, size, size)
        }.mutate()
        button.compoundDrawablePadding = dimen(R.dimen.hp_support_page_gap_label)
        button.setCompoundDrawablesRelative(null, null, arrow, null)
    }

    private fun featureRow(item: SystemEnhancementCatalog.Item, iconRes: Int? = null): View {
        val iconSize = dimen(R.dimen.hp_support_feature_tile)
        val iconGap = dimen(R.dimen.hp_row_icon_gap)
        val row = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val offset = if (iconRes == null) 0f else (iconSize + iconGap).toFloat()
                IosDivider.draw(this, canvas, dividerPaint, startOffset = offset,
                    endInset = dimen(R.dimen.hp_row_h_padding).toFloat())
            }
        }.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            tag = item.key
            val horizontal = dimen(R.dimen.hp_row_h_padding)
            val vertical = dimen(if (iconRes != null) R.dimen.hp_support_feature_gap else R.dimen.hp_connection_action_gap)
            setPaddingRelative(horizontal, vertical, horizontal, vertical)
            minimumHeight = dimen(R.dimen.hp_support_page_action_height)
            setWillNotDraw(false)
            layoutParams = contentParams()
        }
        if (iconRes != null) {
            row.addView(IconTile.create(context, iconRes, catalog.tileColor(item), iconSize),
                LayoutParams(iconSize, iconSize).apply { marginEnd = iconGap })
        }
        val texts = LinearLayout(context).apply { orientation = VERTICAL }
        texts.addView(label(item.titleRes, R.style.HpText_EnhancementFeature))
        if (iconRes == null) texts.addView(label(item.detailRes, R.style.HpText_EnhancementDetail),
            contentParams(R.dimen.hp_row_subtitle_gap))
        else texts.contentDescription = context.getString(item.titleRes) + ". " + context.getString(item.detailRes)
        row.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val preview = when (item.key) {
            "system_bluetooth" -> "bluetooth_preview" to R.string.bt_preview_entry_description
            "system_securitycenter" -> "native_battery_preview" to R.string.native_battery_preview_entry
            else -> null
        }
        if (preview != null) {
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = dimen(R.dimen.hp_support_page_action_height)
            row.setBackgroundResource(R.drawable.hp_ios_row_bg)
            row.isFocusable = true
            row.contentDescription = context.getString(preview.second)
            val previewEntry = ImageView(context).apply {
                setImageDrawable(ContextCompat.getDrawable(context, R.drawable.hp_ios_chevron)!!.mutate())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(previewEntry, LayoutParams(dimen(R.dimen.hp_chevron_width),
                dimen(R.dimen.hp_chevron_height)).apply { marginStart = iconGap })
            row.setOnClickListener {
                row.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                openHostPage(preview.first)
            }
        }
        return row
    }
}
