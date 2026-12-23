package me.hyperpods.bridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.doOnDetach
import androidx.core.view.doOnLayout
import androidx.core.widget.NestedScrollView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import me.hyperpods.bridge.ui.OnboardingFeatureControls.State
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Item
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Report
import kotlin.math.roundToInt

/** One native setup surface. Only explicit button callbacks can change settings. */
class OnboardingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    internal var onContinue: (() -> Unit)? = null
    internal var onLater: (() -> Unit)? = null
    internal var onDetect: (() -> Unit)? = null
    internal var onResolve: ((Item) -> Unit)? = null
    internal var onSkipCheck: ((Item) -> Unit)? = null
    internal var onFeatureChoice: ((Boolean) -> Unit)? = null
    internal var onFeatureDetail: (() -> Unit)? = null
    internal var onReviewFeature: ((Feature) -> Unit)? = null
    internal var onImportPreferences: (() -> Unit)? = null
    internal var onCompatibility: (() -> Unit)? = null
    internal var onProbeRoot: (() -> Unit)? = null

    private val compactLayout = resources.configuration.run { screenWidthDp < 360 || fontScale > 1.25f }
    private val body = LinearLayout(context).apply { orientation = VERTICAL }
    private val scroll = NestedScrollView(context).apply {
        id = R.id.pageScroll
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        addView(body, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL))
    }
    private val actions = LinearLayout(context).apply { orientation = VERTICAL }
    private var primaryStyleEnabled: Boolean? = null
    private val primary = action(R.string.onboarding_continue, primary = true).apply { tag = "onboarding-primary" }
    private val secondary = action(R.string.onboarding_connect_later, primary = false).apply { tag = "onboarding-secondary" }
    private var step = -1
    private var reviewing = false
    private data class CheckViews(
        val row: LinearLayout,
        val title: TextView,
        val status: TextView,
        val help: TextView,
        val permissionDetail: TextView?,
        val fix: Button,
        val actionRow: LinearLayout,
        val badge: ImageView,
        val stepDot: TextView
    )
    private val checks = linkedMapOf<Item, CheckViews>()
    private var tierTitle: TextView? = null
    private var tierSummary: TextView? = null
    private var tierProbeButton: Button? = null
    private var tierProbing = false
    private var choiceRootNo: Button? = null
    private var choiceRootYes: Button? = null
    private var choiceXiaomiYes: Button? = null
    private var choiceXiaomiNo: Button? = null
    private var xiaomiChoiceSection: LinearLayout? = null
    private var nonXiaomiNote: TextView? = null
    private var probeRow: LinearLayout? = null
    private var hostEvidenceToggle: Button? = null
    private var hostEvidenceCard: LinearLayout? = null
    private var compatibilityLink: Button? = null
    private var autostartRow: LinearLayout? = null
    private var autostartDivider: View? = null
    private var sample: OnboardingFeaturePreview? = null
    private var featureStatus: TextView? = null
    private var featureBlock: TextView? = null
    private var yes: Button? = null
    private var no: Button? = null
    private var detail: Button? = null
    private var summaryRows = linkedMapOf<Feature, TextView>()
    private var summaryChecks: TextView? = null
    private var checking: Report? = null
    private var compatRows: LinearLayout? = null
    private var compatSummary: TextView? = null
    private var compatSummaryDevice: TextView? = null
    private val compatPills = linkedMapOf<String, TextView>()
    private var sharedSnapshot: me.hyperpods.bridge.backend.ControlUiSnapshot? = null
    private var needsPermissionSettings = false

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundResource(R.color.hp_grouped_bg)
        val inset = dimen(if (compactLayout) R.dimen.hp_page_margin else R.dimen.hp_onboarding_inset)
        body.setPaddingRelative(inset, dimen(R.dimen.hp_page_top_padding), inset, dimen(R.dimen.hp_onboarding_inset))
        actions.setPaddingRelative(inset, dimen(R.dimen.hp_connection_action_gap), inset,
            dimen(R.dimen.hp_page_margin))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        actions.addView(View(context).apply { setBackgroundResource(R.color.hp_separator) },
            LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dimen(R.dimen.hp_separator_height))))
        actions.addView(primary, rowParams())
        actions.addView(secondary, rowParams(R.dimen.hp_header_bottom_gap))
        addView(actions, rowParams())
        primary.setOnClickListener {
            if (primary.isEnabled) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onContinue?.invoke()
            }
        }
        secondary.setOnClickListener { onLater?.invoke() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val full = context.getString(R.string.onboarding_title)
        val short = context.getString(R.string.onboarding_nav_title)
        if (short == full) return
        val nav = rootView.findViewById<TextView>(R.id.tvNavTitle) ?: return
        var applied: CharSequence? = null

        // The next page can already own the shared bar while this page is animating out.
        fun releaseTitle() {
            val ours = applied ?: return
            applied = null
            if (nav.text === ours) nav.text = full
            if (nav.contentDescription == full) nav.contentDescription = null
        }

        // The host rebinds the full route title after each step, including Back.
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (step >= 0 && nav.text == full) {
                nav.contentDescription = full
                nav.text = short
                applied = nav.text
            } else if (nav.text !== applied) {
                releaseTitle()
            }
        }
        val tree = viewTreeObserver
        tree.addOnGlobalLayoutListener(listener)
        doOnDetach {
            if (tree.isAlive) tree.removeOnGlobalLayoutListener(listener)
            releaseTitle()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(dimen(R.dimen.hp_onboarding_max_width))
        if (width > 0) {
            val bodyParams = body.layoutParams
            if (bodyParams != null && bodyParams.width != width) {
                bodyParams.width = width
                body.layoutParams = bodyParams
            }
            val actionParams = actions.layoutParams
            if (actionParams != null && actionParams.width != width) {
                actionParams.width = width
                actions.layoutParams = actionParams
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    internal fun showStep(step: Int, reviewing: Boolean) {
        if (this.step == step && this.reviewing == reviewing) return
        val previousIndex = OnboardingProgress.pages.indexOf(this.step)
        val moving = this.step >= 0
        this.step = step
        this.reviewing = reviewing
        body.animate().cancel()
        body.removeAllViews()
        sample?.leave(); sample = null
        checks.clear()
        tierTitle = null; tierSummary = null
        tierProbeButton = null; hostEvidenceToggle = null; hostEvidenceCard = null
        choiceRootNo = null; choiceRootYes = null
        choiceXiaomiYes = null; choiceXiaomiNo = null
        xiaomiChoiceSection = null; nonXiaomiNote = null; probeRow = null
        compatibilityLink = null
        autostartRow = null; autostartDivider = null
        summaryRows.clear(); summaryChecks = null
        featureStatus = null; featureBlock = null; yes = null; no = null; detail = null
        compatRows = null; compatSummary = null; compatSummaryDevice = null; compatPills.clear()
        enable(primary, true)
        primary.setText(R.string.onboarding_continue)
        secondary.visibility = GONE
        val feature = OnboardingProgress.feature(step)
        val index = OnboardingProgress.pages.indexOf(step)
        body.addView(progressBar(index), rowParams())
        body.addView(label(0, R.style.HpText_OnboardingProgress).apply {
            text = context.getString(R.string.onboarding_progress, index + 1, OnboardingProgress.pages.size)
            tag = "onboarding-progress"
        }, rowParams(R.dimen.hp_onboarding_progress_label_gap))
        when (step) {
            OnboardingProgress.WELCOME -> welcome()
            OnboardingProgress.CONNECT -> checkPage()
            OnboardingProgress.SUMMARY -> summaryPage()
            else -> featurePage(requireNotNull(feature))
        }
        scroll.scrollTo(0, 0)
        if (moving) {
            if (ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow) {
                val direction = if (previousIndex < 0 || index >= previousIndex) 1f else -1f
                body.alpha = 0f
                body.translationX = direction * dp(24)
                body.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(220L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                body.alpha = 1f
                body.translationX = 0f
            }
            body.findViewWithTag<View>("onboarding-heading")?.let {
                it.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
            }
        }
    }

    private fun note(res: Int, tag: String? = null) = body.addView(
        label(res, R.style.HpText_OnboardingDetail).apply { if (tag != null) this.tag = tag },
        rowParams(R.dimen.hp_connection_action_gap))
    private fun bodyAction(res: Int, id: String, click: () -> Unit): Button = rowAction(res).also { button ->
        button.tag = id; button.setOnClickListener { click() }
        body.addView(button, rowParams(R.dimen.hp_connection_action_gap))
    }
    private fun enable(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        if (button === primary) {
            button.alpha = 1f
            if (primaryStyleEnabled != enabled) {
                button.setTextColor(color(if (enabled) android.R.color.white else R.color.hp_label2))
                button.background = if (enabled) StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed),
                        LayerDrawable(arrayOf(shape(R.color.hp_enhancement_primary), shape(R.color.hp_press_highlight))))
                    addState(intArrayOf(android.R.attr.state_focused),
                        LayerDrawable(arrayOf(shape(R.color.hp_enhancement_primary), shape(R.color.hp_press_highlight))))
                    addState(intArrayOf(), shape(R.color.hp_enhancement_primary))
                } else shape(R.color.hp_segment_bg)
                primaryStyleEnabled = enabled
            }
        } else {
            button.alpha = if (enabled) 1f else .5f
        }
    }

    internal fun launchHeroTarget(): View? = body.findViewWithTag("onboarding-hero-art")

    private fun welcome() {
        if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) heroTile() else {
            body.addView(ImageView(context).apply {
                tag = "onboarding-hero-art"
                setImageResource(R.drawable.pair_pro2); scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(LayoutParams.MATCH_PARENT, dimen(if (resources.configuration.fontScale >= 1.5f || resources.configuration.screenHeightDp < 500)
                R.dimen.hp_onboarding_art_compact_height else R.dimen.hp_onboarding_art_height)).apply {
                topMargin = dp(8)
            })
        }
        heading(R.string.setup_welcome, R.dimen.hp_connection_action_gap)
        note(R.string.setup_intro)

        // Apple-style feature highlight card so users immediately see what HyperPods brings.
        val highlights = card().apply {
            val pad = dimen(R.dimen.hp_row_h_padding)
            setPaddingRelative(pad, dp(4), pad, dp(4))
            val items = listOf(
                Triple(R.drawable.hp_enhancement_bluetooth, R.color.hp_tile_blue,
                    R.string.enhanced_setup_bluetooth to R.string.enhanced_setup_bluetooth_detail),
                Triple(R.drawable.hp_enhancement_island, R.color.hp_tile_indigo,
                    R.string.enhanced_setup_island to R.string.enhanced_setup_island_detail),
                Triple(R.drawable.hp_enhancement_multidevice, R.color.hp_tile_teal,
                    R.string.enhanced_setup_multi to R.string.enhanced_setup_multi_detail)
            )
            items.forEachIndexed { idx, (icon, tileColor, copy) ->
                addView(welcomeHighlightRow(icon, tileColor, copy.first, copy.second, showDivider = idx > 0))
            }
        }
        body.addView(highlights, rowParams(R.dimen.hp_card_gap))
        body.addView(action(R.string.transfer_import_entry, primary = false).apply {
            tag = "onboarding-import-preferences"
            setOnClickListener { onImportPreferences?.invoke() }
        }, rowParams(R.dimen.hp_connection_action_gap))
        primary.setText(R.string.setup_detect)
    }

    private fun welcomeHighlightRow(
        iconRes: Int,
        tileColorRes: Int,
        titleRes: Int,
        detailRes: Int,
        showDivider: Boolean
    ): View {
        val iconSize = dimen(R.dimen.hp_onboarding_feature_tile)
        val iconGap = dimen(R.dimen.hp_row_icon_gap)
        return object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                if (showDivider) IosDivider.draw(this, canvas, dividerPaint, startOffset = (iconSize + iconGap).toFloat())
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setWillNotDraw(!showDivider)
            val vPad = dimen(R.dimen.hp_row_v_padding)
            setPaddingRelative(0, vPad, 0, vPad)
            addView(IconTile.create(context, iconRes, tileColorRes, iconSize),
                LayoutParams(iconSize, iconSize).apply { marginEnd = iconGap })
            val text = LinearLayout(context).apply { orientation = VERTICAL }
            text.addView(label(titleRes, R.style.HpText_EnhancementFeature))
            text.addView(label(detailRes, R.style.HpText_Footnote), rowParams(R.dimen.hp_row_subtitle_gap))
            addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun envPrefs() = context.getSharedPreferences("hyperpods_settings", Context.MODE_PRIVATE)

    private fun readUserHasRoot(profile: DeviceCapabilityProfile): Boolean {
        val prefs = envPrefs()
        return if (prefs.contains("onboarding_user_has_root")) {
            prefs.getBoolean("onboarding_user_has_root", false)
        } else {
            profile.hasActiveHostEvidence || profile.rootGranted == true
        }
    }

    private fun readUserWantXiaomi(): Boolean =
        envPrefs().getBoolean("onboarding_want_xiaomi_enhancements", true)

    private fun saveUserHasRoot(hasRoot: Boolean) {
        envPrefs().edit().putBoolean("onboarding_user_has_root", hasRoot).apply()
        renderTierCard()
    }

    private fun saveUserWantXiaomi(want: Boolean) {
        envPrefs().edit().putBoolean("onboarding_want_xiaomi_enhancements", want).apply()
        renderTierCard()
    }

    private fun segmentedPair(
        leftRes: Int,
        leftTag: String,
        rightRes: Int,
        rightTag: String,
        onLeft: () -> Unit,
        onRight: () -> Unit
    ): Triple<LinearLayout, Button, Button> {
        fun segBtn(textRes: Int, btnTag: String, click: () -> Unit): Button = AppCompatButton(context).apply {
            tag = btnTag
            setText(textRes)
            setTextAppearance(R.style.HpText_Subheadline)
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            stateListAnimator = null
            elevation = 0f
            translationZ = 0f
            backgroundTintList = null
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                click()
            }
        }
        val left = segBtn(leftRes, leftTag, onLeft)
        val right = segBtn(rightRes, rightTag, onRight)
        val container = LinearLayout(context).apply {
            orientation = HORIZONTAL
            val pad = dp(3)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(color(R.color.hp_segment_bg))
            }
            addView(left, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(right, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(3) })
        }
        return Triple(container, left, right)
    }

    private fun styleSegment(button: Button, selected: Boolean) {
        button.isSelected = selected
        button.setTextColor(color(if (selected) R.color.hp_label else R.color.hp_label2))
        button.typeface = if (selected) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        button.background = if (selected) GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(color(R.color.hp_card_bg))
        } else null
    }

    private fun checkPage() {
        heading(R.string.setup_checks)
        val headerGap = if (compactLayout) R.dimen.hp_header_bottom_gap else R.dimen.hp_connection_action_gap
        body.addView(label(R.string.setup_check_intro, R.style.HpText_OnboardingDetail).apply {
            tag = "onboarding-check-intro"
        }, rowParams(R.dimen.hp_row_subtitle_gap))

        // Clean user-driven environment selector: no passive `su`, no duplicate mode pills.
        val tierCard = card().apply {
            val pad = dimen(R.dimen.hp_row_h_padding)
            setPadding(pad, pad, pad, pad)
            tag = "onboarding-tier-card"
        }
        val rootLabel = label(R.string.setup_choice_root_q, R.style.HpText_EnhancementFeature).apply {
            tag = "onboarding-tier-title"
            isAccessibilityHeading = true
        }
        tierTitle = rootLabel
        tierCard.addView(rootLabel, rowParams())
        val (rootSeg, rootNo, rootYes) = segmentedPair(
            R.string.setup_choice_root_no, "onboarding-choice-no-root",
            R.string.setup_choice_root_yes, "onboarding-choice-root",
            onLeft = { saveUserHasRoot(false) },
            onRight = { saveUserHasRoot(true) }
        )
        choiceRootNo = rootNo
        choiceRootYes = rootYes
        tierCard.addView(rootSeg, rowParams(R.dimen.hp_row_subtitle_gap))

        val xSection = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = GONE
        }
        xSection.addView(View(context).apply { setBackgroundResource(R.color.hp_separator) },
            LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dimen(R.dimen.hp_separator_height))).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            })
        xSection.addView(label(R.string.setup_choice_xiaomi_q, R.style.HpText_EnhancementFeature), rowParams())
        val (xSeg, xYes, xNo) = segmentedPair(
            R.string.setup_choice_xiaomi_yes, "onboarding-choice-xiaomi-yes",
            R.string.setup_choice_xiaomi_no, "onboarding-choice-xiaomi-no",
            onLeft = { saveUserWantXiaomi(true) },
            onRight = { saveUserWantXiaomi(false) }
        )
        choiceXiaomiYes = xYes
        choiceXiaomiNo = xNo
        xSection.addView(xSeg, rowParams(R.dimen.hp_row_subtitle_gap))
        xiaomiChoiceSection = xSection
        tierCard.addView(xSection, rowParams())

        nonXiaomiNote = label(R.string.setup_choice_non_xiaomi_note, R.style.HpText_Footnote).apply {
            visibility = GONE
        }.also { tierCard.addView(it, rowParams(R.dimen.hp_row_subtitle_gap)) }

        val pRow = LinearLayout(context).apply {
            orientation = if (compactLayout) VERTICAL else HORIZONTAL
            gravity = if (compactLayout) Gravity.START else Gravity.CENTER_VERTICAL
            visibility = GONE
            setPadding(0, dp(12), 0, 0)
        }
        tierSummary = label(R.string.setup_choice_probe_hint, R.style.HpText_Footnote).apply {
            tag = "onboarding-tier-summary"
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        }
        tierProbeButton = tierAction(R.string.tier_probe_root_action).apply {
            tag = "onboarding-probe-root"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onProbeRoot?.invoke()
            }
        }
        pRow.addView(tierSummary, if (compactLayout) rowParams() else LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        pRow.addView(tierProbeButton, if (compactLayout) rowParams(R.dimen.hp_row_subtitle_gap)
            else LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        probeRow = pRow
        tierCard.addView(pRow, rowParams())
        body.addView(tierCard, rowParams(headerGap))

        fun buildConnectionRow(item: Item, stepNumber: Int, showDivider: Boolean): LinearLayout {
            val i = item.ordinal
            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = dp(12)
            val block = object : LinearLayout(context) {
                private val dividerPaint = IosDivider.newPaint(context)
                override fun dispatchDraw(canvas: Canvas) {
                    if (showDivider) IosDivider.draw(this, canvas, dividerPaint, startOffset = (padH + dp(34)).toFloat())
                    super.dispatchDraw(canvas)
                }
            }.apply {
                orientation = VERTICAL
                setPaddingRelative(padH, padV, padH, padV)
                setWillNotDraw(!showDivider)
                tag = "onboarding-check-card-" + item.name
            }
            val headerRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val badge = ImageView(context).apply {
                setImageDrawable(checkMark())
                visibility = GONE
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val stepDot = TextView(context).apply {
                text = stepNumber.toString()
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 12f)
                includeFontPadding = false
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val indicatorWrap = FrameLayout(context).apply {
                addView(badge, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                addView(stepDot, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            }
            headerRow.addView(indicatorWrap, LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
            val textCol = LinearLayout(context).apply { orientation = VERTICAL }
            val title = label(CHECK_TITLES[i], R.style.HpText_EnhancementFeature).apply {
                tag = "onboarding-check-title-" + item.name
                isAccessibilityHeading = true
            }
            val status = label(R.string.setup_st_0, R.style.HpText_Footnote).apply {
                tag = "setup-check-status-" + item.name
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            }
            textCol.addView(title, rowParams())
            textCol.addView(status, rowParams(R.dimen.hp_row_subtitle_gap))
            headerRow.addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            block.addView(headerRow, rowParams())

            val detailWrap = LinearLayout(context).apply {
                orientation = VERTICAL
                setPaddingRelative(dp(34), dp(6), 0, 0)
            }
            val permissionDetail = if (item == Item.BLUETOOTH_PERMISSION) {
                label(R.string.onboarding_permission_detail, R.style.HpText_Footnote).apply {
                    tag = "setup-bluetooth-permission-detail"
                    visibility = GONE
                }.also { detailWrap.addView(it, rowParams()) }
            } else null
            val help = label(CHECK_HELP[i], R.style.HpText_Footnote).apply {
                tag = "setup-check-help-" + item.name
                visibility = GONE
            }.also { detailWrap.addView(it, rowParams(R.dimen.hp_row_subtitle_gap)) }
            val fix = action(CHECK_ACTIONS[i], primary = true).apply {
                tag = "setup-fix-" + item.name
                minHeight = dimen(R.dimen.hp_connection_action_height)
                minimumHeight = minHeight
                setTextAppearance(R.style.HpText_Subheadline)
                setTextColor(color(android.R.color.white))
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    onResolve?.invoke(item)
                }
            }
            detailWrap.addView(fix, rowParams(R.dimen.hp_header_bottom_gap))
            block.addView(detailWrap, rowParams())
            checks[item] = CheckViews(block, title, status, help, permissionDetail, fix, detailWrap, badge, stepDot)
            if (item == Item.BLUETOOTH_PERMISSION) {
                compatRows = LinearLayout(context).apply { orientation = VERTICAL; tag = "onboarding-headphone-compat"; visibility = GONE }
                block.addView(compatRows)
            }
            return block
        }

        fun buildNotificationRow(item: Item): LinearLayout {
            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = dp(12)
            val block = LinearLayout(context).apply {
                orientation = if (compactLayout) VERTICAL else HORIZONTAL
                gravity = if (compactLayout) Gravity.START else Gravity.CENTER_VERTICAL
                setPaddingRelative(padH, padV, padH, padV)
                tag = "onboarding-check-card-" + item.name
            }
            val badge = ImageView(context).apply {
                setImageDrawable(checkMark())
                visibility = GONE
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val stepDot = TextView(context).apply { visibility = GONE }
            val textCol = LinearLayout(context).apply { orientation = VERTICAL }
            val title = label(CHECK_TITLES[item.ordinal], R.style.HpText_EnhancementFeature).apply {
                tag = "onboarding-check-title-" + item.name
            }
            val status = label(R.string.setup_choice_notif_desc, R.style.HpText_Footnote).apply {
                tag = "setup-check-status-" + item.name
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            }
            val help = label(CHECK_HELP[item.ordinal], R.style.HpText_Footnote).apply {
                tag = "setup-check-help-" + item.name
                visibility = GONE
            }
            textCol.addView(title, rowParams())
            textCol.addView(status, rowParams(R.dimen.hp_row_subtitle_gap))
            val leftWrap = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(badge, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
                addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            block.addView(leftWrap, if (compactLayout) rowParams() else LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            val fix = tierAction(R.string.setup_choice_notif_action).apply {
                tag = "onboarding-notifications"
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    onResolve?.invoke(item)
                }
            }
            val actionRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(fix, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }
            block.addView(actionRow, if (compactLayout) rowParams(R.dimen.hp_row_subtitle_gap)
                else LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
            checks[item] = CheckViews(block, title, status, help, null, fix, actionRow, badge, stepDot)
            return block
        }

        val optionalItems = Item.entries.filter { it.shownInGuide && it == Item.NOTIFICATIONS }
        val permissionCard = card().apply {
            setPadding(0, 0, 0, 0)
            addView(buildConnectionRow(Item.BLUETOOTH_PERMISSION, 1, showDivider = false), rowParams())
            for (item in optionalItems) {
                addView(View(context).apply { setBackgroundResource(R.color.hp_separator) },
                    LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dimen(R.dimen.hp_separator_height))).apply {
                        marginStart = dimen(R.dimen.hp_row_h_padding)
                    })
                addView(buildNotificationRow(item), rowParams())
            }

            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = dp(12)
            fun addConditionalRow(
                titleRes: Int,
                descRes: Int,
                rowTag: String,
                onClick: () -> Unit
            ): Pair<View, LinearLayout> {
                val div = View(context).apply {
                    setBackgroundResource(R.color.hp_separator)
                    visibility = GONE
                }
                addView(div, LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dimen(R.dimen.hp_separator_height))).apply {
                    marginStart = padH
                })
                val row = LinearLayout(context).apply {
                    orientation = if (compactLayout) VERTICAL else HORIZONTAL
                    gravity = if (compactLayout) Gravity.START else Gravity.CENTER_VERTICAL
                    setPaddingRelative(padH, padV, padH, padV)
                    tag = rowTag
                    visibility = GONE
                }
                val textCol = LinearLayout(context).apply { orientation = VERTICAL }
                textCol.addView(label(titleRes, R.style.HpText_EnhancementFeature), rowParams())
                textCol.addView(label(descRes, R.style.HpText_Footnote), rowParams(R.dimen.hp_row_subtitle_gap))
                row.addView(textCol, if (compactLayout) rowParams() else LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                val btn = tierAction(R.string.setup_choice_open_action).apply {
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        onClick()
                    }
                }
                row.addView(btn, if (compactLayout) rowParams(R.dimen.hp_row_subtitle_gap)
                    else LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
                addView(row, rowParams())
                return div to row
            }

            val (autoDiv, autoRow) = addConditionalRow(
                R.string.setup_choice_autostart_title,
                R.string.setup_choice_autostart_desc,
                "onboarding-autostart-row"
            ) {
                runCatching {
                    context.startActivity(android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:${context.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            autostartDivider = autoDiv; autostartRow = autoRow
        }
        body.addView(permissionCard, rowParams(headerGap))

        // Live headphone-connection checks stay hidden during permission-only onboarding
        // so users without earbuds nearby are never asked to pair or connect here.
        val deferredConnectionChecks = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = GONE
            tag = "onboarding-deferred-connection-checks"
            listOf(Item.BLUETOOTH_POWER, Item.PAIRED_TARGET, Item.CONTROL_CONNECTION).forEachIndexed { idx, item ->
                addView(buildConnectionRow(item, idx + 2, showDivider = false), rowParams())
            }
        }
        body.addView(deferredConnectionChecks, rowParams())

        val extra = card().apply { visibility = GONE; val pad = dimen(R.dimen.hp_row_h_padding); setPadding(pad, pad, pad, pad) }
        compatSummaryDevice = label(0, R.style.HpText_Footnote).also { it.tag = "onboarding-compat-device"; extra.addView(it) }
        compatSummary = label(0, R.style.HpText_EnhancementFeature).also { it.tag = "onboarding-compat-summary"; extra.addView(it) }
        val group = SystemEnhancementCatalog.groups.single { it.category == SystemEnhancementCatalog.Category.SYSTEM_ENHANCEMENTS }
        for (item in group.items) extra.addView(enhancementRow(item, SystemEnhancementCatalog.iconRes(item), SystemEnhancementCatalog.tileColor(item)))
        val hostToggle = bodyAction(R.string.onboarding_step_enhancements, "setup-host-evidence") {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            val expanded = extra.visibility == GONE
            if (isAttachedToWindow && isShown && ValueAnimator.areAnimatorsEnabled()) {
                android.transition.TransitionManager.beginDelayedTransition(body, android.transition.AutoTransition().apply {
                    duration = 180L
                    interpolator = DecelerateInterpolator()
                })
            }
            extra.visibility = if (expanded) VISIBLE else GONE
            if (expanded) renderEnvironment()
            androidx.core.view.ViewCompat.setStateDescription(
                body.findViewWithTag("setup-host-evidence"),
                context.getString(if (expanded) R.string.system_enhancements_expanded else R.string.system_enhancements_collapsed)
            )
        }
        hostEvidenceToggle = hostToggle
        hostEvidenceCard = extra
        androidx.core.view.ViewCompat.setStateDescription(
            hostToggle, context.getString(R.string.system_enhancements_collapsed)
        )
        body.addView(extra, rowParams(R.dimen.hp_connection_action_gap))
        compatibilityLink = bodyAction(R.string.setup_diag, "onboarding-open-compatibility") {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            onCompatibility?.invoke()
        }
        secondary.setText(R.string.setup_skip_group); secondary.visibility = VISIBLE
        renderTierCard()
        showChecks(checking ?: OnboardingSetupChecks.evaluate(null, 0L))
    }

    internal fun renderTierCard(probing: Boolean? = null) {
        if (probing != null) tierProbing = probing
        if (step != OnboardingProgress.CONNECT) return
        val active = tierProbing
        val profile = DeviceCapabilityDetector.detect(context, sharedSnapshot)
        val hasRootChoice = readUserHasRoot(profile)
        val isXiaomiOrHyper = profile.isXiaomiDevice || profile.hasHyperOsHosts
        val wantXiaomi = if (isXiaomiOrHyper) readUserWantXiaomi() else false
        choiceRootNo?.let { styleSegment(it, selected = !hasRootChoice) }
        choiceRootYes?.let { styleSegment(it, selected = hasRootChoice) }
        xiaomiChoiceSection?.visibility = if (hasRootChoice && isXiaomiOrHyper) VISIBLE else GONE
        choiceXiaomiYes?.let { styleSegment(it, selected = wantXiaomi) }
        choiceXiaomiNo?.let { styleSegment(it, selected = !wantXiaomi) }
        nonXiaomiNote?.visibility = if (hasRootChoice && !isXiaomiOrHyper) VISIBLE else GONE
        val showProbeSection = hasRootChoice && (wantXiaomi || !isXiaomiOrHyper)
        probeRow?.visibility = if (showProbeSection) VISIBLE else GONE
        tierSummary?.text = when {
            profile.hasActiveHostEvidence || profile.rootGranted == true -> profile.summary(context)
            else -> context.getString(R.string.setup_choice_probe_hint)
        }
        tierProbeButton?.apply {
            val showProbe = showProbeSection && profile.tier == DeviceCapabilityTier.NO_ROOT
            visibility = if (showProbe) VISIBLE else GONE
            isEnabled = !active
            alpha = if (active) .5f else 1f
            setText(if (active) R.string.tier_probe_root_checking else R.string.tier_probe_root_action)
        }
        val showXiaomiHosts = hasRootChoice && wantXiaomi && profile.tier == DeviceCapabilityTier.XIAOMI_ENHANCED
        hostEvidenceToggle?.visibility = if (showXiaomiHosts) VISIBLE else GONE
        if (!showXiaomiHosts) hostEvidenceCard?.visibility = GONE
        compatibilityLink?.visibility = if (showXiaomiHosts) VISIBLE else GONE

        val showAutostart = hasRootChoice && wantXiaomi && isXiaomiOrHyper
        autostartDivider?.visibility = if (showAutostart) VISIBLE else GONE
        autostartRow?.visibility = if (showAutostart) VISIBLE else GONE
    }

    internal fun showChecks(report: Report) {
        checking = report
        if (step != OnboardingProgress.CONNECT) return
        val activeItem = report.rows.firstOrNull {
            it.item.required && it.status != OnboardingSetupChecks.Status.VERIFIED
        }?.item
        for (row in report.rows) {
            val v = checks[row.item] ?: continue
            val verified = row.status == OnboardingSetupChecks.Status.VERIFIED
            if (row.item == Item.NOTIFICATIONS) {
                v.badge.visibility = if (verified) VISIBLE else GONE
                v.status.setText(if (verified) R.string.setup_st_1 else R.string.setup_choice_notif_desc)
                v.status.setTextColor(color(if (verified) R.color.hp_pill_green_text else R.color.hp_label2))
                v.actionRow.visibility = if (verified) GONE else VISIBLE
                continue
            }
            val isActive = row.item == activeItem
            val allowSwitch = row.item == Item.PAIRED_TARGET && !verified &&
                (row.status == OnboardingSetupChecks.Status.OUTSIDE_RELEASE ||
                    row.status == OnboardingSetupChecks.Status.UNKNOWN ||
                    report.rows.any { it.item == Item.CONTROL_CONNECTION && it.hint == OnboardingSetupChecks.Hint.IDENTITY_REJECTED })
            val showAction = isActive || allowSwitch
            val parts = if (row.item == Item.CONTROL_CONNECTION && !verified &&
                report.rows.any { it.item == Item.PAIRED_TARGET && it.status != OnboardingSetupChecks.Status.VERIFIED } &&
                row.hint == OnboardingSetupChecks.Hint.CHOOSE_TARGET
            ) {
                listOf(context.getString(R.string.setup_choice_wait_pair))
            } else {
                listOfNotNull(
                    context.getString(CHECK_STATUS[row.status.ordinal]),
                    if (row.item == Item.BLUETOOTH_PERMISSION && !verified) context.getString(R.string.setup_choice_perm_required) else null,
                    row.value,
                    HINTS[row.hint.ordinal].takeIf { it != 0 }?.let(context::getString)
                )
            }
            val line = parts.joinToString(" · ")
            if (v.status.text.toString() != line) v.status.text = line
            v.status.setTextColor(color(when {
                verified -> R.color.hp_pill_green_text
                isActive -> R.color.hp_label
                else -> R.color.hp_label2
            }))
            v.title.setTextColor(color(if (verified || isActive) R.color.hp_label else R.color.hp_label2))
            v.badge.visibility = if (verified) VISIBLE else GONE
            v.stepDot.visibility = if (verified) GONE else VISIBLE
            v.stepDot.setTextColor(color(if (isActive) android.R.color.white else R.color.hp_label2))
            v.stepDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(if (isActive) R.color.hp_enhancement_primary else R.color.hp_segment_bg))
            }
            v.help.visibility = if (isActive) VISIBLE else GONE
            v.permissionDetail?.visibility = if (isActive && row.item == Item.BLUETOOTH_PERMISSION) VISIBLE else GONE
            v.fix.visibility = if (showAction) VISIBLE else GONE
            v.actionRow.visibility = if (showAction) VISIBLE else GONE
            if (row.item == Item.BLUETOOTH_PERMISSION) {
                v.fix.setText(if (needsPermissionSettings) R.string.onboarding_permission_settings else R.string.setup_grant)
            }
        }
        val permissionVerified = report.rows.any {
            it.item == Item.BLUETOOTH_PERMISSION && it.status == OnboardingSetupChecks.Status.VERIFIED
        }
        val canProceed = report.canContinue || permissionVerified
        enable(primary, canProceed)
        secondary.visibility = if (!canProceed) VISIBLE else GONE
    }

    private fun featurePage(feature: Feature) {
        val headGestures = feature == Feature.HEAD_GESTURES
        heading(QUESTIONS[feature.ordinal])
        featureStatus = label(0, R.style.HpText_EnhancementFeature).also {
            it.tag = "setup-feature-status"; it.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            body.addView(it, rowParams(R.dimen.hp_card_gap))
        }
        featureBlock = label(0, if (headGestures)
            R.style.HpText_OnboardingWarning else R.style.HpText_Footnote).also {
            it.tag = "setup-feature-block"
            body.addView(it, rowParams(R.dimen.hp_header_bottom_gap))
        }
        val detailLabel = if (headGestures) R.string.setup_detail_head else R.string.setup_detail_access
        detail = bodyAction(detailLabel, "setup-feature-detail") { onFeatureDetail?.invoke() }
        if (!headGestures) {
            val chooseOn = choiceAction(R.string.setup_on, "setup-choice-on") {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onFeatureChoice?.invoke(true)
            }
            val chooseOff = choiceAction(R.string.setup_off, "setup-choice-off") {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onFeatureChoice?.invoke(false)
            }
            if (compactLayout) {
                val choices = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                choices.addView(chooseOn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                choices.addView(chooseOff, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dimen(R.dimen.hp_connection_action_gap)
                })
                body.addView(choices, rowParams(R.dimen.hp_connection_action_gap))
            } else {
                note(FEATURE_HELP[feature.ordinal], "setup-feature-explanation")
                body.addView(chooseOn, rowParams(R.dimen.hp_connection_action_gap))
                body.addView(chooseOff, rowParams(R.dimen.hp_connection_action_gap))
            }
            yes = chooseOn
            no = chooseOff
        }
        if (headGestures || compactLayout) {
            note(FEATURE_HELP[feature.ordinal], "setup-feature-explanation")
        }

        val previewCard = card().apply {
            val pad = dimen(R.dimen.hp_row_h_padding)
            setPaddingRelative(pad, pad, pad, pad)
            sample = OnboardingFeaturePreview(context).also {
                addView(it, rowParams())
                it.bind(feature)
            }
        }
        body.addView(previewCard, rowParams(R.dimen.hp_card_gap))
        secondary.setText(R.string.setup_later); secondary.visibility = VISIBLE
        showFeature(State(feature), null)
    }

    private fun choiceAction(res: Int, id: String, click: () -> Unit): Button = AppCompatButton(context).apply {
        tag = id
        setText(res)
        setTextAppearance(R.style.HpText_EnhancementFeature)
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minWidth = 0
        minimumWidth = 0
        minHeight = dimen(R.dimen.hp_row_min_height)
        minimumHeight = minHeight
        val inset = dimen(R.dimen.hp_page_margin)
        setPaddingRelative(inset, dimen(R.dimen.hp_connection_action_gap), inset, dimen(R.dimen.hp_connection_action_gap))
        stateListAnimator = null
        backgroundTintList = null
        setTextColor(context.getColorStateList(R.color.hp_label))
        compoundDrawablePadding = dimen(R.dimen.hp_support_page_gap_label)
        styleChoiceButton(this, selected = false)
        setOnClickListener { click() }
    }

    private fun styleChoiceButton(button: Button, selected: Boolean) {
        val strokePx = dp(if (selected) 2 else 1)
        val strokeColor = color(if (selected) R.color.hp_text_tint else R.color.hp_separator)
        val normal = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_enhancement_control_radius)
            setColor(color(R.color.hp_card_bg))
            setStroke(strokePx, strokeColor)
        }
        val pressed = LayerDrawable(arrayOf(normal, shape(R.color.hp_press_highlight)))
        button.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(android.R.attr.state_focused), pressed)
            addState(intArrayOf(), normal)
        }
        button.setTextColor(color(if (selected) R.color.hp_text_tint else R.color.hp_label))
        val trailing = if (selected) checkMark() else null
        button.setCompoundDrawablesRelative(null, null, trailing, null)
    }

    internal fun showFeature(state: State, outcome: OnboardingSetupFlow.Outcome?, draft: Boolean? = null) {
        if (OnboardingProgress.feature(step) != state.feature) return
        val syncing = state.status == OnboardingFeatureControls.Status.PENDING
        val choice = draft ?: state.value
        val stamp = context.getString(if (draft != null) R.string.setup_choice else FEATURE_STATUS[state.status.ordinal])
        val current = choice?.let { context.getString(if (it) R.string.setup_on else R.string.setup_off) }
        val valueText = listOfNotNull(stamp, current).joinToString(" · ")
        if (featureStatus?.text?.toString() != valueText) featureStatus?.text = valueText
        val explanation = listOfNotNull(BLOCKS[state.block.ordinal].takeIf { it != 0 }?.let(context::getString),
            if (state.popupTakesPriority) context.getString(R.string.setup_priority) else null,
            if (draft == null && !syncing && (outcome == OnboardingSetupFlow.Outcome.FAILED || outcome?.unconfirmed == true))
                context.getString(OUTCOMES[outcome.ordinal]) else null).joinToString("\n")
        featureBlock?.apply {
            text = explanation
            visibility = if (explanation.isEmpty()) GONE else VISIBLE
        }
        yes?.let {
            enable(it, state.canSet(true))
            val selected = choice == true
            it.isSelected = selected
            styleChoiceButton(it, selected)
        }
        no?.let {
            enable(it, state.canSet(false))
            val selected = choice == false
            it.isSelected = selected
            styleChoiceButton(it, selected)
        }
        detail?.visibility = if (state.detailPage != null) VISIBLE else GONE
        val acted = draft != null || syncing || state.status == OnboardingFeatureControls.Status.LAST_SET || (outcome != null && outcome != OnboardingSetupFlow.Outcome.SKIPPED && outcome != OnboardingSetupFlow.Outcome.FAILED)
        primary.setText(if (acted) R.string.onboarding_continue else R.string.setup_keep)
        val canContinue = acted || state.status == OnboardingFeatureControls.Status.PHONE_PREFERENCE ||
            state.status == OnboardingFeatureControls.Status.DEVICE_CONFIRMED
        enable(primary, canContinue)
    }

    private fun summaryPage() {
        heading(R.string.setup_summary)
        val profile = DeviceCapabilityDetector.detect(context, sharedSnapshot)
        val (badgeRes, pillState) = when (profile.tier) {
            DeviceCapabilityTier.NO_ROOT -> R.string.onboarding_tier_badge_base to OnboardingCompatibility.Pill.PENDING
            DeviceCapabilityTier.ROOT_GENERAL -> R.string.onboarding_tier_badge_root to OnboardingCompatibility.Pill.READY
            DeviceCapabilityTier.XIAOMI_ENHANCED -> R.string.onboarding_tier_badge_xiaomi to OnboardingCompatibility.Pill.READY
        }
        val modeCard = card().apply {
            val pad = dimen(R.dimen.hp_row_h_padding)
            setPadding(pad, pad, pad, pad)
            val modeTitle = label(profile.titleRes, R.style.HpText_Title3).apply {
                isAccessibilityHeading = true
            }
            val modeBadge = compatPill("onboarding-summary-tier-badge").apply {
                setText(badgeRes)
                stylePill(this, pillState)
            }
            addView(adaptiveBadgeHeader(modeTitle, modeBadge), rowParams())
            addView(label(0, R.style.HpText_Footnote).apply {
                text = profile.summary(context)
                setLineSpacing(0f, 1.25f)
            }, rowParams(R.dimen.hp_row_subtitle_gap))
        }
        body.addView(modeCard, rowParams(R.dimen.hp_connection_action_gap))

        summaryChecks = label(0, R.style.HpText_Footnote).also {
            body.addView(it, rowParams(R.dimen.hp_connection_action_gap))
        }

        body.addView(label(R.string.onboarding_summary_cap_header, R.style.HpText_SectionHeader).apply {
            isAccessibilityHeading = true
        }, rowParams(R.dimen.hp_header_top_gap))

        val capCard = card().apply {
            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = dp(4)
            setPaddingRelative(padH, padV, padH, padV)
            addView(summaryCapabilityRow(R.string.onboarding_summary_cap_base, R.color.hp_green, showDivider = false))
            if (profile.tier.hasRootOrEnhancement) {
                addView(summaryCapabilityRow(R.string.onboarding_summary_cap_root, R.color.hp_tint, showDivider = true))
            }
            if (profile.tier.hasXiaomiEnhancements) {
                addView(summaryCapabilityRow(R.string.onboarding_summary_cap_xiaomi, R.color.hp_green, showDivider = true))
            }
        }
        body.addView(capCard, rowParams(R.dimen.hp_header_bottom_gap))
        body.addView(label(R.string.onboarding_summary_cap_note, R.style.HpText_SectionFooter), rowParams())
        primary.setText(R.string.onboarding_summary_start)
    }

    private fun summaryCapabilityRow(textRes: Int, dotColorRes: Int, showDivider: Boolean): View {
        val dotSize = dp(8)
        return object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                if (showDivider) IosDivider.draw(this, canvas, dividerPaint, startOffset = (dotSize + dp(12)).toFloat())
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            setWillNotDraw(!showDivider)
            val padV = dimen(R.dimen.hp_row_v_padding)
            setPadding(0, padV, 0, padV)
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color(dotColorRes))
                }
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dotSize, dotSize).apply {
                topMargin = dp(7)
                marginEnd = dp(12)
            })
            addView(label(textRes, R.style.HpText_Subheadline).apply {
                setTextColor(color(R.color.hp_label))
                setLineSpacing(0f, 1.25f)
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    internal fun showSummary(flow: OnboardingSetupFlow) {
        val n = flow.skipped.count { it.required }
        summaryChecks?.text = if (n == 0) context.getString(R.string.setup_summary_checks) else context.getString(R.string.setup_checks_skipped, n)
        summaryRows.forEach { (feature, text) ->
            val outcome = flow.outcomes[feature]
            text.setText(outcome?.let { OUTCOMES[it.ordinal] } ?: R.string.setup_later)
            val tintRes = when (outcome) {
                OnboardingSetupFlow.Outcome.LOCAL_ON, OnboardingSetupFlow.Outcome.CONFIRMED_ON -> R.color.hp_pill_green_text
                OnboardingSetupFlow.Outcome.FAILED, OnboardingSetupFlow.Outcome.UNCONFIRMED_ON,
                OnboardingSetupFlow.Outcome.UNCONFIRMED_OFF -> R.color.hp_pill_orange_text
                else -> R.color.hp_label2
            }
            text.setTextColor(color(tintRes))
        }
    }

    /** One enhancement row: IconTile + title/detail + state pill on the right
     *  (below the text on narrow screens or large type, so nothing squeezes). */
    private fun enhancementRow(item: SystemEnhancementCatalog.Item, icon: Int, tileColor: Int): View {
        val iconSize = dimen(R.dimen.hp_onboarding_feature_tile)
        val iconGap = dimen(R.dimen.hp_row_icon_gap)
        val row = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                IosDivider.draw(this, canvas, dividerPaint,
                    startOffset = (iconSize + iconGap).toFloat())
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = VERTICAL
            isBaselineAligned = false
            setWillNotDraw(false)
            setPadding(0, dimen(R.dimen.hp_row_v_padding), 0, dimen(R.dimen.hp_row_v_padding))
        }
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(IconTile.create(context, icon, tileColor, iconSize),
            LayoutParams(iconSize, iconSize).apply { marginEnd = iconGap })
        val text = LinearLayout(context).apply { orientation = VERTICAL }
        text.addView(label(item.titleRes, R.style.HpText_EnhancementFeature))
        text.addView(label(item.detailRes, R.style.HpText_Footnote), rowParams(R.dimen.hp_footer_top_gap))
        val pill = compatPill("onboarding-surface-pill-${item.key}")
        compatPills[item.key] = pill
        val narrow = resources.configuration.screenWidthDp < 360 ||
            resources.configuration.fontScale > 1.25f
        if (narrow) {
            head.addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            text.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT).apply {
                topMargin = dimen(R.dimen.hp_row_subtitle_gap)
            })
        } else {
            head.addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            head.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT).apply {
                marginStart = dimen(R.dimen.hp_row_trailing_gap)
            })
        }
        row.addView(head)
        return row
    }

    private fun compatPill(tagValue: String): TextView =
        TextView(context, null, 0, R.style.HpText_Footnote).apply {
            tag = tagValue
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            val h = dimen(R.dimen.hp_footer_h_padding)
            val v = dimen(R.dimen.hp_row_subtitle_gap)
            setPaddingRelative(h, v, h, v)
        }

    /** Header row pairing a title and a pill badge; stacks vertically on narrow screens / large fonts so text never squeezes. */
    private fun adaptiveBadgeHeader(title: TextView, badge: TextView): LinearLayout = object : LinearLayout(context) {
        private val gap = dimen(R.dimen.hp_row_trailing_gap)

        init {
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(badge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = gap
            })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            fun widthOf(v: TextView) = v.paint.measureText(v.text.toString()) +
                v.compoundPaddingLeft + v.compoundPaddingRight
            val stack = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                widthOf(title) + gap + widthOf(badge) > MeasureSpec.getSize(widthMeasureSpec)
            val direction = if (stack) VERTICAL else HORIZONTAL
            if (orientation != direction) {
                orientation = direction
                gravity = if (stack) Gravity.START else Gravity.CENTER_VERTICAL
                title.layoutParams = LayoutParams(
                    if (stack) LayoutParams.MATCH_PARENT else 0,
                    LayoutParams.WRAP_CONTENT,
                    if (stack) 0f else 1f
                )
                badge.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    if (stack) topMargin = dimen(R.dimen.hp_row_subtitle_gap) else marginStart = gap
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    internal fun showCheckFrame(checks: Report, state: ConnectionRecovery.State,
        snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot?, fallbackModel: String,
        permissionNeedsSettings: Boolean) {
        if (step != OnboardingProgress.CONNECT) return
        needsPermissionSettings = permissionNeedsSettings
        sharedSnapshot = snapshot
        renderTierCard()
        showChecks(checks)
        if (compatSummary?.isShown == true) renderEnvironment()
        val container = compatRows ?: return
        val report = OnboardingCompatibility.connectedReport(state, sharedSnapshot, fallbackModel,
            android.os.SystemClock.elapsedRealtime())
        container.removeAllViews()
        if (report == null) {
            container.visibility = GONE
            return
        }
        container.visibility = VISIBLE
        report.rows.forEach { row -> container.addView(headphoneCompatRow(row)) }
    }

    /** Connected-headset detail line inside the status card: title+detail left, pill right. */
    private fun headphoneCompatRow(row: OnboardingCompatibility.Row): View {
        val line = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                IosDivider.draw(this, canvas, dividerPaint)
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = VERTICAL
            setWillNotDraw(false)
            setPadding(0, dimen(R.dimen.hp_row_v_padding), 0, dimen(R.dimen.hp_row_v_padding))
        }
        val detailText = row.detailText?.takeIf { it.isNotBlank() }
            ?: row.detailRes.takeIf { it != 0 }?.let(context::getString).orEmpty()
        val narrow = resources.configuration.screenWidthDp < 360 ||
            resources.configuration.fontScale > 1.25f
        val text = LinearLayout(context).apply { orientation = VERTICAL }
        text.addView(label(row.titleRes, R.style.HpText_EnhancementFeature))
        if (detailText.isNotEmpty()) {
            text.addView(label(0, R.style.HpText_Footnote).apply { this.text = detailText },
                rowParams(R.dimen.hp_footer_top_gap))
        }
        val pill = compatPill("").apply {
            setText(row.pillRes)
            stylePill(this, row.pill)
        }
        if (narrow) {
            text.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT).apply {
                topMargin = dimen(R.dimen.hp_row_subtitle_gap)
            })
            line.addView(text)
        } else {
            val head = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            head.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT).apply {
                marginStart = dimen(R.dimen.hp_row_trailing_gap)
            })
            line.addView(head)
        }
        return line
    }

    private fun renderEnvironment() {
        val paused = me.hyperpods.bridge.service.SystemEnhancementPreferences.paused(context)
        val hosts = EnhancementSetupReader.hosts(context)
        val localStates = mapOf(
            "native_settings" to me.hyperpods.bridge.service.HostCapabilityEvidence.state(context,
                me.hyperpods.bridge.service.HostCapabilityEvidence.SETTINGS),
            "official_widget" to me.hyperpods.bridge.service.HostCapabilityEvidence.state(context,
                me.hyperpods.bridge.service.HostCapabilityEvidence.WIDGET),
            "native_hub" to me.hyperpods.bridge.service.NativeHubAvailability.state(context))
        val report = OnboardingCompatibility.environmentReport(
            android.os.Build.MANUFACTURER, android.os.Build.MODEL, android.os.Build.VERSION.RELEASE,
            hosts, localStates, sharedSnapshot, android.os.SystemClock.elapsedRealtime(), paused)
        compatSummaryDevice?.text = context.getString(R.string.onboarding_compat_device,
            android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
            android.os.Build.MODEL, android.os.Build.VERSION.RELEASE)
        compatSummary?.text = if (report.summaryRes == R.string.onboarding_compat_summary_ready)
            context.getString(report.summaryRes, report.summaryArg)
        else context.getString(report.summaryRes)
        report.rows.forEachIndexed { index, row ->
            val key = EnhancementSetupChecklist.Surface.entries[index].key
            compatPills[key]?.let { pill ->
                pill.setText(row.pillRes)
                stylePill(pill, row.pill)
            }
        }
    }

    private fun stylePill(pill: TextView, state: OnboardingCompatibility.Pill) {
        val (bg, fg) = when (state) {
            OnboardingCompatibility.Pill.READY -> R.color.hp_pill_green_bg to R.color.hp_pill_green_text
            OnboardingCompatibility.Pill.UNAVAILABLE, OnboardingCompatibility.Pill.UNSUPPORTED ->
                R.color.hp_pill_orange_bg to R.color.hp_pill_orange_text
            else -> R.color.hp_pill_gray_bg to R.color.hp_pill_gray_text
        }
        pill.setTextColor(color(fg))
        pill.background = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_pill_radius)
            setColor(color(bg))
        }
    }

    private fun heading(textRes: Int, gap: Int? = null) {
        body.addView(label(textRes, R.style.HpText_OnboardingTitle).apply {
            isAccessibilityHeading = true
            tag = "onboarding-heading"
        }, rowParams(gap))
    }

    private fun card() = LinearLayout(context).apply {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.hp_ios_card)
    }

    private fun label(textRes: Int, style: Int) = TextView(context, null, 0, style).apply {
        if (textRes != 0) setText(textRes)
        layoutParams = rowParams()
    }

    private fun action(textRes: Int, primary: Boolean): Button = AppCompatButton(context).apply {
        setText(textRes)
        setTextAppearance(R.style.HpText_EnhancementFeature)
        isAllCaps = false
        gravity = Gravity.CENTER
        minWidth = 0
        minimumWidth = 0
        minHeight = dimen(if (primary) R.dimen.hp_row_min_height
            else R.dimen.hp_onboarding_secondary_height)
        minimumHeight = minHeight
        val inset = dimen(R.dimen.hp_connection_action_gap)
        val vPad = if (primary) inset else dimen(R.dimen.hp_row_subtitle_gap)
        setPadding(inset, vPad, inset, vPad)
        stateListAnimator = null
        backgroundTintList = null
        setTextColor(context.getColorStateList(if (primary) android.R.color.white else R.color.hp_action_text))
        val surface = if (primary) R.color.hp_enhancement_primary else android.R.color.transparent
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(shape(surface), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(shape(surface), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(), shape(surface))
        }
    }

    /** Inline secondary pill action inside a card (matches DiagnosticsView tier button; no chevron). */
    private fun tierAction(textRes: Int): Button = AppCompatButton(context).apply {
        setText(textRes)
        setTextAppearance(R.style.HpText_Subheadline)
        isAllCaps = false
        setSingleLine(false)
        ellipsize = null
        breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        gravity = Gravity.CENTER
        minWidth = 0
        minimumWidth = 0
        minHeight = dimen(R.dimen.hp_connection_action_height)
        minimumHeight = minHeight
        val gap = dimen(R.dimen.hp_connection_action_gap)
        setPadding(gap, gap, gap, gap)
        stateListAnimator = null
        elevation = 0f
        translationZ = 0f
        backgroundTintList = null
        setTextColor(context.getColorStateList(R.color.hp_action_text))
        fun pill(colorRes: Int) = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_enhancement_button_radius)
            setColor(color(colorRes))
        }
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(pill(R.color.hp_segment_bg), pill(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(pill(R.color.hp_segment_bg), pill(R.color.hp_press_highlight))))
            addState(intArrayOf(), pill(R.color.hp_segment_bg))
        }
    }

    /** Grouped-card secondary actions (import preferences, Bluetooth settings, notifications). */
    private fun rowAction(textRes: Int): Button = AppCompatButton(context).apply {
        setText(textRes)
        setTextAppearance(R.style.HpText_EnhancementFeature)
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minWidth = 0
        minimumWidth = 0
        minHeight = dimen(R.dimen.hp_connection_action_height)
        minimumHeight = minHeight
        val inset = dimen(R.dimen.hp_page_margin)
        setPaddingRelative(inset, dimen(R.dimen.hp_connection_action_gap), inset,
            dimen(R.dimen.hp_connection_action_gap))
        stateListAnimator = null
        backgroundTintList = null
        setTextColor(context.getColorStateList(R.color.hp_action_text))
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed),
                LayerDrawable(arrayOf(shape(R.color.hp_card_bg), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_focused),
                LayerDrawable(arrayOf(shape(R.color.hp_card_bg), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(), shape(R.color.hp_card_bg))
        }
        compoundDrawablePadding = dimen(R.dimen.hp_support_page_gap_label)
        setCompoundDrawablesRelative(null, null, chevronMark(), null)
    }

    private fun chevronMark(): LayerDrawable {
        val box = dimen(R.dimen.hp_support_page_chevron_box)
        return LayerDrawable(arrayOf(
            ContextCompat.getDrawable(context, R.drawable.hp_ios_chevron)!!.mutate().apply {
                setTint(color(R.color.hp_label3))
            })).apply {
            setLayerSize(0, dimen(R.dimen.hp_chevron_width), dimen(R.dimen.hp_chevron_height))
            setLayerGravity(0, Gravity.CENTER)
            setBounds(0, 0, box, box)
        }
    }

    private fun checkMark() = ContextCompat.getDrawable(context, R.drawable.hp_ios_check)!!
        .mutate().apply {
            setTint(color(R.color.hp_tile_green))
            setBounds(0, 0, intrinsicWidth, intrinsicHeight)
        }

    private fun progressBar(step: Int) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        tag = "onboarding-progress-bar"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val segmentHeight = dimen(R.dimen.hp_onboarding_progress_height)
        val gap = dimen(R.dimen.hp_onboarding_progress_gap)
        repeat(OnboardingProgress.pages.size) { index ->
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dimen(R.dimen.hp_onboarding_progress_radius).toFloat()
                    setColor(color(if (index <= step) R.color.hp_enhancement_primary
                        else R.color.hp_onboarding_progress_track))
                }
            }, LayoutParams(0, segmentHeight, 1f).apply {
                if (index > 0) marginStart = gap
            })
        }
    }

    private fun heroTile() {
        val size = dimen(R.dimen.hp_onboarding_hero_tile)
        val tile = IconTile.create(context, if (step == OnboardingProgress.ENHANCEMENTS)
            R.drawable.hp_enhancement_hub else R.drawable.hp_enhancement_bluetooth,
            R.color.hp_tile_blue, size).apply {
            tag = if (step == OnboardingProgress.WELCOME) "onboarding-hero-art" else "onboarding-hero-tile"
            if (step == OnboardingProgress.ENHANCEMENTS) background = IconTile.gradient(context,
                R.color.hp_support_hero_start, R.color.hp_support_hero_end, (size * .25f).toInt())
        }
        body.addView(tile, LayoutParams(size, size).apply {
            topMargin = dimen(R.dimen.hp_onboarding_hero_gap)
        })
    }

    private fun shape(colorRes: Int) = GradientDrawable().apply {
        cornerRadius = resources.getDimension(R.dimen.hp_enhancement_control_radius)
        setColor(color(colorRes))
    }

    private fun rowParams(gap: Int? = null) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        if (gap != null) topMargin = dimen(gap)
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    private companion object {
        val CHECK_TITLES = intArrayOf(
            R.string.setup_check_0, R.string.setup_check_1, R.string.setup_check_2, R.string.setup_check_3, R.string.setup_check_4, R.string.setup_check_5, R.string.setup_check_6, R.string.setup_check_7)
        val CHECK_HELP = intArrayOf(
            R.string.setup_how_0, R.string.setup_how_1, R.string.setup_how_2, R.string.setup_how_3, R.string.setup_how_4, R.string.setup_how_5, R.string.setup_how_6, R.string.setup_how_7)
        val CHECK_ACTIONS = intArrayOf(
            R.string.setup_grant, R.string.onboarding_bluetooth_settings, R.string.setup_pair, R.string.setup_connect, R.string.setup_about, R.string.setup_about, R.string.setup_diag, R.string.onboarding_notifications_action)
        val CHECK_STATUS = intArrayOf(
            R.string.setup_st_0, R.string.setup_st_1, R.string.setup_st_2, R.string.setup_st_3, R.string.setup_st_4)
        val HINTS = intArrayOf(
            0, R.string.setup_hint_perm, R.string.setup_hint_bt, R.string.setup_hint_target, R.string.setup_hint_system, R.string.setup_hint_off, R.string.setup_hint_unknown, R.string.setup_hint_reject, R.string.setup_hint_version)
        val QUESTIONS = intArrayOf(
            R.string.setup_q_0, R.string.setup_q_1, R.string.setup_q_2, R.string.setup_q_3, R.string.setup_q_4, R.string.setup_q_5)
        val FEATURE_HELP = intArrayOf(
            R.string.setup_f_0, R.string.setup_f_1, R.string.setup_f_2, R.string.setup_f_3, R.string.setup_f_4, R.string.setup_f_5)
        val FEATURE_NAMES = intArrayOf(
            R.string.row_adaptive_volume, R.string.setup_experimental, R.string.row_lid_island, R.string.row_lid_popup, R.string.multi_device_daily_title, R.string.row_conversation)
        val FEATURE_STATUS = intArrayOf(
            R.string.setup_s_0, R.string.setup_s_1, R.string.setup_s_2, R.string.setup_s_3, R.string.setup_s_4, R.string.setup_s_5, R.string.setup_s_6, R.string.setup_s_7)
        val BLOCKS = intArrayOf(
            0, R.string.setup_b_1, R.string.setup_b_2, R.string.setup_b_3, R.string.setup_b_4, 0, R.string.setup_b_6, R.string.setup_b_7)
        val OUTCOMES = intArrayOf(
            R.string.setup_kept, R.string.setup_local_on, R.string.setup_local_off, R.string.setup_confirmed_on, R.string.setup_confirmed_off, R.string.setup_pending_on, R.string.setup_pending_off, R.string.setup_failed, R.string.setup_skipped,
            R.string.setup_unconfirmed_on, R.string.setup_unconfirmed_off, R.string.setup_sent_on, R.string.setup_sent_off)
    }

    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
    private fun color(id: Int) = ContextCompat.getColor(context, id)
}
