package me.hyperpods.bridge.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap

internal class UpdateSheet : BottomSheetDialogFragment() {
    companion object {
        private const val TAG = "migo.update"
        fun open(activity: FragmentActivity, links: ProjectLinks.Links) {
            val manager = activity.supportFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            UpdateSheet().apply {
                arguments = Bundle().apply { putString("web", links.releases) }
            }.showNow(manager, TAG)
        }

        private class StatusBinding(
            row: IosRow,
            private val activity: FragmentActivity,
            private val state: LiveData<UpdateState>,
        ) : View.OnAttachStateChangeListener {
            private val rowRef = WeakReference(row)
            private val observer = Observer<UpdateState> {
                val target = rowRef.get() ?: return@Observer
                target.setSubtitleText(when (it.phase) {
                    UpdatePhase.CHECKING -> R.string.update_checking
                    UpdatePhase.FAILED -> R.string.update_row_failed
                    else -> R.string.about_version_status
                })
            }

            override fun onViewAttachedToWindow(v: View) {
                state.observe(activity, observer)
            }

            override fun onViewDetachedFromWindow(v: View) {
                state.removeObserver(observer)
            }

            fun attach(row: IosRow) {
                row.addOnAttachStateChangeListener(this)
                if (row.isAttachedToWindow) {
                    state.observe(activity, observer)
                }
            }

            fun detach(row: IosRow) {
                row.removeOnAttachStateChangeListener(this)
                state.removeObserver(observer)
            }
        }

        private val statusBindings = WeakHashMap<IosRow, WeakReference<StatusBinding>>()

        fun bindStatus(activity: FragmentActivity, row: IosRow) {
            statusBindings.remove(row)?.get()?.detach(row)
            val binding = StatusBinding(row, activity, UpdateSession.get().state)
            statusBindings[row] = WeakReference(binding)
            binding.attach(row)
        }
    }

    private val session get() = UpdateSession.get()
    private var expanded = false
    private var lastPhase: UpdatePhase? = null
    private var card: UpdateCard? = null

    override fun getTheme(): Int = R.style.HpFloatingBottomSheetDialog

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        expanded = savedInstanceState?.getBoolean("expanded") == true
        val web = requireNotNull(requireArguments().getString("web"))
        val content = UpdateCard(requireActivity())
        card = content
        content.close.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dismiss()
        }
        content.version.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            expanded = !expanded
            animateIfLive(content)
            content.expand(expanded, animate = content.isAttachedToWindow && isResumed)
        }
        content.expand(expanded, animate = false)
        content.web.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            AboutActions(requireActivity()).open(web)
        }
        content.action.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            session.check()
        }
        return content
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        session.state.observe(viewLifecycleOwner) { render(it) }
    }

    override fun onStart() {
        super.onStart()
        val sheet = dialog as? BottomSheetDialog ?: return
        val content = card ?: return
        configureFloatingSheet(sheet, content)
    }

    private fun animateIfLive(view: ViewGroup) {
        if (!view.isAttachedToWindow || !isResumed) return
        TransitionManager.beginDelayedTransition(view, AutoTransition().apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
        })
    }

    private fun render(state: UpdateState) {
        val content = card ?: return
        val phaseChanged = lastPhase != null && lastPhase != state.phase
        if (phaseChanged) animateIfLive(content)
        lastPhase = state.phase
        content.render(state)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("expanded", expanded)
    }

    override fun onDestroyView() {
        card = null
        lastPhase = null
        super.onDestroyView()
    }
}

/** The same view is measured and drawn by the offline rendering tests. */
internal class UpdateCard(activity: FragmentActivity) : LinearLayout(activity) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun dpf(value: Float) = value * resources.displayMetrics.density
    private fun color(id: Int) = context.getColor(id)
    private fun text(id: Int, vararg args: Any?) = resources.getString(id, *args)
    private fun shape(fill: Int, radius: Float, strokeColor: Int? = null, strokeWidthDp: Float = 0f) =
        GradientDrawable().apply {
            setColor(color(fill))
            cornerRadius = radius
            if (strokeColor != null && strokeWidthDp > 0f) {
                setStroke(dpf(strokeWidthDp).toInt().coerceAtLeast(1), color(strokeColor))
            }
        }
    private fun rawCircle(argb: Int, strokeArgb: Int? = null, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            this.shape = GradientDrawable.OVAL
            setColor(argb)
            if (strokeArgb != null && strokeDp > 0f) {
                setStroke(dpf(strokeDp).toInt().coerceAtLeast(1), strokeArgb)
            }
        }
    private fun ripple(fill: Int, radius: Float) = RippleDrawable(
        ColorStateList.valueOf(color(R.color.hp_press_highlight)),
        shape(fill, radius),
        shape(fill, radius),
    )
    private fun clearRipple(radius: Float) = RippleDrawable(
        ColorStateList.valueOf(color(R.color.hp_press_highlight)),
        null,
        shape(R.color.hp_card_bg, radius),
    )
    private fun label(style: Int) = TextView(context, null, 0, style).apply { gravity = Gravity.CENTER }
    private fun actionButton(title: Int) = android.widget.Button(context, null, 0, R.style.HpText_Body_Tint).apply {
        setText(title)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = clearRipple(dpf(24f))
        stateListAnimator = null
        isAllCaps = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressScale(target: View) {
        target.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90L)
                    .setInterpolator(DecelerateInterpolator()).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setDuration(180L).setInterpolator(OvershootInterpolator(1.2f)).start()
            }
            false
        }
    }

    private val body = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(6), dp(20), dp(14))
    }

    private fun addBody(child: View, top: Int = 0, width: Int = MATCH_PARENT) =
        body.addView(child, LayoutParams(width, WRAP_CONTENT).apply { topMargin = dp(top) })

    private val topDivider = View(context).apply {
        setBackgroundColor(color(R.color.hp_separator))
        alpha = 0f
    }
    private val bottomDivider = View(context).apply {
        setBackgroundColor(color(R.color.hp_separator))
        alpha = 0f
    }

    private val scroller = NestedScrollView(context).apply {
        isFillViewport = false
        clipToPadding = false
        clipChildren = true
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        isVerticalScrollBarEnabled = false
        setOnScrollChangeListener { _: NestedScrollView, _, _, _, _ ->
            updateScrollDividers()
        }
    }

    private val closeGlyph = ImageView(context).apply {
        setImageResource(R.drawable.hp_update_close)
        background = shape(R.color.hp_segment_bg, dpf(16f))
        scaleType = ImageView.ScaleType.CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val close: View = ImageButton(context).apply {
        background = clearRipple(dpf(24f))
        contentDescription = text(R.string.update_close)
        setImageDrawable(null)
    }

    private val closeSlot = FrameLayout(context).apply {
        addView(closeGlyph, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
        addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
    }

    private val badge = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(4)
        setPadding(pad, pad, pad, pad)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val heroIcon = FrameLayout(context).apply {
        val tile = ImageView(context).apply {
            setBackgroundResource(R.drawable.migo_about_tile)
            setImageResource(R.drawable.ic_launcher_foreground)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(tile, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
        addView(badge, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.BOTTOM or Gravity.END))
    }

    private val installedShort = BuildConfig.VERSION_NAME.substringBefore('+')

    private val versionHero = label(R.style.HpText_Title3).apply {
        text = installedShort
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_update_version))
        letterSpacing = -0.03f
        fontFeatureSettings = "tnum"
    }

    private val versionLabel = TextView(context, null, 0, R.style.HpText_Footnote).apply {
        text = text(R.string.update_current)
        setTextColor(color(R.color.hp_label2))
        gravity = Gravity.CENTER
        fontFeatureSettings = "tnum"
    }

    private val versionChevron = ImageView(context).apply {
        setImageResource(R.drawable.hp_update_chevron)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val versionPill = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(32)
        setPadding(dp(12), dp(6), dp(10), dp(6))
        background = ripple(R.color.hp_segment_bg, dpf(16f))
        isDuplicateParentStateEnabled = true
        addView(versionLabel, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(versionChevron, LayoutParams(dp(12), dp(12)).apply { marginStart = dp(5) })
    }

    val version: View = FrameLayout(context).apply {
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        addView(versionPill, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }

    private val fullVersionTitle = TextView(context, null, 0, R.style.HpText_Caption).apply {
        setText(R.string.update_full_version_label)
        setTextColor(color(R.color.hp_label2))
    }

    private val fullVersionValue = TextView(context, null, 0, R.style.HpText_Subheadline).apply {
        text = BuildConfig.VERSION_NAME
        setTextColor(color(R.color.hp_label))
        setTextIsSelectable(true)
        fontFeatureSettings = "tnum"
    }

    private val fullCodeTitle = TextView(context, null, 0, R.style.HpText_Caption).apply {
        setText(R.string.update_full_code_label)
        setTextColor(color(R.color.hp_label2))
    }

    private val fullCodeValue = TextView(context, null, 0, R.style.HpText_Subheadline).apply {
        text = BuildConfig.VERSION_CODE.toString()
        setTextColor(color(R.color.hp_label))
        setTextIsSelectable(true)
        fontFeatureSettings = "tnum"
    }

    private val fullCard = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = shape(R.color.hp_segment_bg, dpf(14f))
        addView(fullVersionTitle, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(fullVersionValue, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        addView(View(context).apply { setBackgroundColor(color(R.color.hp_separator)); alpha = 0.4f },
            LayoutParams(MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
                height = dpf(0.5f).toInt().coerceAtLeast(1)
            })
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(fullCodeTitle, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(fullCodeValue, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private val spinner = ProgressBar(context).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(color(R.color.hp_tint))
    }

    private val status = label(R.style.HpText_Title3).apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        fontFeatureSettings = "tnum"
    }

    private val statusRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        addView(spinner, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        addView(status, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    private val detail = label(R.style.HpText_Subheadline).apply {
        setLineSpacing(0f, 1.15f)
    }

    private val notesTitle = TextView(context, null, 0, R.style.HpText_Footnote).apply {
        setTextColor(color(R.color.hp_label))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val notesSize = TextView(context, null, 0, R.style.HpText_Caption).apply {
        setTextColor(color(R.color.hp_label2))
        fontFeatureSettings = "tnum"
    }

    private val notes = label(R.style.HpText_Subheadline).apply {
        gravity = Gravity.START
        setLineSpacing(0f, 1.15f)
        setTextIsSelectable(true)
    }

    private val notesHeader = LinearLayout(context).apply {
        val stacked = resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.3f
        orientation = if (stacked) VERTICAL else HORIZONTAL
        gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
        if (stacked) {
            addView(notesTitle, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(notesSize, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        } else {
            addView(notesTitle, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(notesSize, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        }
    }

    private val notesCard = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(14))
        background = shape(R.color.hp_segment_bg, dpf(18f), R.color.hp_separator, 0.5f)
        addView(notesHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(View(context).apply { setBackgroundColor(color(R.color.hp_separator)); alpha = 0.45f },
            LayoutParams(MATCH_PARENT, dpf(0.5f).toInt().coerceAtLeast(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            })
        addView(notes, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    val action = actionButton(R.string.about_updates).apply {
        minHeight = dp(50)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(color(android.R.color.white))
        background = ripple(R.color.hp_enhancement_primary, resources.getDimension(R.dimen.hp_pill_radius))
    }

    val web = actionButton(R.string.about_open_releases).apply {
        minHeight = dp(48)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        setCompoundDrawablesWithIntrinsicBounds(0, 0, R.drawable.hp_update_external, 0)
        compoundDrawablePadding = dp(5)
        setPadding(dp(14), dp(8), dp(14), dp(8))
    }

    private val footer = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(10), dp(20), dp(10))
        addView(action, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(web, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
    }

    private val grabberSlot = View(context).apply {
        background = shape(R.color.hp_label3, dpf(2f))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val headerBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(4), dp(10), dp(4))
        addView(label(R.style.HpText_Title3).apply {
            gravity = Gravity.START
            setText(R.string.update_title)
            isAccessibilityHeading = true
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(closeSlot, LayoutParams(dp(48), dp(48)))
    }

    private val panel = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val hMode = MeasureSpec.getMode(heightMeasureSpec)
            val hSize = MeasureSpec.getSize(heightMeasureSpec)
            if (hMode == MeasureSpec.UNSPECIFIED) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val childWidthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
            val freeHeightSpec = MeasureSpec.makeMeasureSpec(hSize, MeasureSpec.AT_MOST)
            var fixedHeight = paddingTop + paddingBottom
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === scroller || child.visibility == View.GONE) continue
                measureChildWithMargins(child, childWidthSpec, 0, freeHeightSpec, 0)
                val lp = child.layoutParams as MarginLayoutParams
                fixedHeight += child.measuredHeight + lp.topMargin + lp.bottomMargin
            }
            val scrollerLp = scroller.layoutParams as MarginLayoutParams
            val avail = (hSize - fixedHeight - scrollerLp.topMargin - scrollerLp.bottomMargin).coerceAtLeast(0)
            scroller.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST))
            val totalHeight = (fixedHeight + scroller.measuredHeight + scrollerLp.topMargin + scrollerLp.bottomMargin)
                .coerceAtMost(hSize)
            setMeasuredDimension(width, if (hMode == MeasureSpec.EXACTLY) hSize else totalHeight)
        }
    }.apply {
        orientation = VERTICAL
        clipChildren = true
        clipToOutline = true
        elevation = 0f
        background = shape(R.color.hp_card_bg, resources.getDimension(R.dimen.hp_update_sheet_radius))
    }

    init {
        orientation = VERTICAL
        clipChildren = false
        background = null
        addView(panel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(10), 0, dp(10), dp(10)) })

        // Subtle iOS-style grabber handle.
        panel.addView(grabberSlot, LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        })

        // Fixed header with refined circular close button.
        panel.addView(headerBar, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        panel.addView(topDivider, LayoutParams(MATCH_PARENT, dpf(0.5f).toInt().coerceAtLeast(1)))

        // Scrollable middle region measured to fit content up to the sheet height cap.
        scroller.addView(body, MATCH_PARENT, WRAP_CONTENT)
        panel.addView(scroller, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        body.addView(heroIcon, LayoutParams(dp(74), dp(72)))
        addBody(versionHero, 10)
        addBody(version, 0, WRAP_CONTENT)
        addBody(fullCard, 4)
        addBody(statusRow, 8)
        addBody(detail, 6)
        addBody(notesCard, 14)

        // Fixed footer keeps primary action reachable even at 2x font scale.
        panel.addView(bottomDivider, LayoutParams(MATCH_PARENT, dpf(0.5f).toInt().coerceAtLeast(1)))
        panel.addView(footer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        attachPressScale(action)
        scroller.post { updateScrollDividers() }
    }

    private fun updateScrollDividers() {
        topDivider.alpha = if (scroller.scrollY > dp(2)) 0.6f else 0f
        bottomDivider.alpha = if (scroller.canScrollVertically(1)) 0.6f else 0f
    }

    private fun refreshScrollDividers() {
        updateScrollDividers()
        scroller.post { updateScrollDividers() }
    }

    fun expand(open: Boolean, animate: Boolean = false) {
        fullCard.isVisible = open
        fullVersionValue.isVisible = open
        fullCodeValue.isVisible = open
        val targetRot = if (open) 180f else 0f
        if (animate) {
            versionChevron.animate().rotation(targetRot).setDuration(180L)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            versionChevron.rotation = targetRot
        }
        version.contentDescription = text(if (open) R.string.update_collapse else R.string.update_expand)
        refreshScrollDividers()
    }

    fun render(state: UpdateState) {
        val phase = state.phase
        val release = state.release
        val showTargetHero = release != null && phase == UpdatePhase.AVAILABLE
        versionHero.text = if (showTargetHero) release!!.version else installedShort
        versionLabel.text = if (showTargetHero) {
            text(R.string.update_version_transition, installedShort, release!!.version)
        } else {
            text(R.string.update_current)
        }

        // Badge icon communicates state at a glance.
        val badgeSpec: Pair<Int, Int>? = when (phase) {
            UpdatePhase.CURRENT -> R.color.hp_green to R.drawable.hp_update_badge_check
            UpdatePhase.FAILED -> R.color.hp_orange to R.drawable.hp_update_badge_warn
            else -> null
        }
        badge.isVisible = badgeSpec != null
        if (badgeSpec != null) {
            badge.background = rawCircle(color(badgeSpec.first), color(R.color.hp_card_bg), 2f)
            badge.setImageResource(badgeSpec.second)
        }

        val (heading, message, cta) = when (phase) {
            UpdatePhase.IDLE -> Triple("", R.string.update_intro, R.string.about_updates)
            UpdatePhase.CHECKING -> Triple(text(R.string.update_checking), R.string.update_checking_hint, 0)
            UpdatePhase.EMPTY -> Triple(text(R.string.update_empty), R.string.update_empty_detail, R.string.update_again)
            UpdatePhase.CURRENT -> Triple(text(R.string.update_current_title), R.string.update_current_hint, R.string.update_again)
            UpdatePhase.AVAILABLE -> Triple(text(R.string.update_available, release?.version),
                R.string.update_download_deferred, R.string.update_again)
            UpdatePhase.FAILED -> Triple(text(R.string.update_error), requireNotNull(state.issue).message(), R.string.update_retry)
        }

        spinner.isVisible = phase == UpdatePhase.CHECKING
        statusRow.isVisible = heading.isNotEmpty()
        status.text = heading
        detail.setText(message)

        action.isVisible = cta != 0
        if (cta != 0) {
            action.setText(cta)
            action.setTextColor(color(R.color.hp_card_bg))
            action.background = ripple(R.color.hp_text_tint, dpf(26f))
        }

        notesCard.isVisible = release != null && phase in setOf(
            UpdatePhase.AVAILABLE, UpdatePhase.CURRENT, UpdatePhase.FAILED,
        )
        if (notesCard.isVisible && release != null) {
            notesTitle.text = text(R.string.update_release, release.tag)
            notesSize.isVisible = release.bytes > 0L
            if (release.bytes > 0L) notesSize.text = formatSize(release.bytes)
            val bodyText = release.notes.ifBlank { text(R.string.update_no_notes) }
            notes.text = formatReleaseNotes(bodyText, color(R.color.hp_label))
        }

        // Check scroll dividers immediately for static captures and again after layout settles.
        refreshScrollDividers()
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb)
        else String.format(Locale.US, "%.0f KB", (bytes / 1024.0).coerceAtLeast(1.0))
    }

    /** Lightweight offline Markdown formatter: headings, bullet items, and **bold** spans only. */
    private fun formatReleaseNotes(raw: String, headingColor: Int): CharSequence {
        val lines = raw.lines()
        val out = SpannableStringBuilder()
        lines.forEachIndexed { index, original ->
            val trimmed = original.trimStart()
            val start = out.length
            when {
                trimmed.startsWith("#") && trimmed.dropWhile { it == '#' }.startsWith(' ') -> {
                    val title = trimmed.dropWhile { it == '#' }.trimStart()
                    out.append(title)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(headingColor), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    out.append("• ")
                    appendInlineBold(out, trimmed.substring(2), headingColor)
                }
                else -> appendInlineBold(out, original, headingColor)
            }
            if (index < lines.lastIndex) out.append('\n')
        }
        return out
    }

    private fun appendInlineBold(target: SpannableStringBuilder, text: String, boldColor: Int) {
        var cursor = 0
        while (cursor < text.length) {
            val open = text.indexOf("**", cursor)
            if (open < 0) {
                target.append(text, cursor, text.length)
                return
            }
            val close = text.indexOf("**", open + 2)
            if (close < 0) {
                target.append(text, cursor, text.length)
                return
            }
            target.append(text, cursor, open)
            val boldStart = target.length
            target.append(text, open + 2, close)
            if (target.length > boldStart) {
                target.setSpan(StyleSpan(Typeface.BOLD), boldStart, target.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                target.setSpan(ForegroundColorSpan(boldColor), boldStart, target.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            cursor = close + 2
        }
    }

    private fun UpdateIssue.message() = when (this) {
        UpdateIssue.NETWORK -> R.string.update_network
        UpdateIssue.LIMITED -> R.string.update_limit
        UpdateIssue.METADATA -> R.string.update_metadata
        UpdateIssue.NO_ASSET -> R.string.update_file
        UpdateIssue.WRONG_CHANNEL -> R.string.update_channel
        UpdateIssue.SOURCE -> R.string.update_source
        UpdateIssue.SIZE -> R.string.update_size
        else -> R.string.update_metadata
    }
}
