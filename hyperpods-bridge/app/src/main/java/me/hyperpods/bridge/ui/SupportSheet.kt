package me.hyperpods.bridge.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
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
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.FragmentActivity
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import me.hyperpods.bridge.R
import java.util.WeakHashMap

private val floatingSheetBasePadding = WeakHashMap<View, Rect>()

/** Strips Material's rectangular sheet background/tint so our rounded floating card renders cleanly. */
internal fun configureFloatingSheet(dialog: BottomSheetDialog, content: View) {
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        navigationBarColor = Color.TRANSPARENT
    }
    val sheet = dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet) ?: return
    sheet.background = null
    sheet.setBackgroundColor(Color.TRANSPARENT)
    sheet.backgroundTintList = null
    sheet.elevation = 0f
    sheet.outlineProvider = null
    sheet.clipChildren = false
    sheet.clipToPadding = false
    sheet.setPadding(0, 0, 0, 0)
    (sheet.parent as? View)?.let { parent ->
        parent.background = null
        parent.setBackgroundColor(Color.TRANSPARENT)
    }
    val base = floatingSheetBasePadding.getOrPut(content) {
        Rect(content.paddingLeft, content.paddingTop, content.paddingRight, content.paddingBottom)
    }
    ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
        val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        v.setPadding(base.left, base.top, base.right, base.bottom + navBottom)
        insets
    }
    ViewCompat.requestApplyInsets(content)
    dialog.behavior.apply {
        skipCollapsed = true
        maxWidth = (540 * content.resources.displayMetrics.density).toInt()
        maxHeight = (content.resources.displayMetrics.heightPixels * .9f).toInt()
        state = BottomSheetBehavior.STATE_EXPANDED
    }
}

internal class SupportSheet : BottomSheetDialogFragment() {
    companion object {
        private const val TAG = "migo.support"
        fun open(activity: FragmentActivity, links: ProjectLinks.Links?) {
            val manager = activity.supportFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            SupportSheet().apply {
                arguments = Bundle().apply {
                    putString("home", links?.home)
                    putString("issues", links?.issues)
                }
            }.showNow(manager, TAG)
        }
    }

    private var card: SupportCard? = null

    override fun getTheme(): Int = R.style.HpFloatingBottomSheetDialog

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val home = arguments?.getString("home")
        val issues = arguments?.getString("issues")
        val assets = runCatching { requireContext().assets.list("support").orEmpty() }.getOrDefault(emptyArray())
        val channels = listOf("wechat.img" to R.string.about_wechat, "alipay.img" to R.string.about_alipay)
            .filter { it.first in assets }

        val content = SupportCard(requireActivity(), channels, hasHome = !home.isNullOrBlank(), hasIssues = !issues.isNullOrBlank())
        card = content
        content.close.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            dismiss()
        }
        content.primaryButton.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (!home.isNullOrBlank()) AboutActions(requireActivity()).open(home)
            else dismiss()
        }
        content.secondaryButton.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (!issues.isNullOrBlank()) AboutActions(requireActivity()).open(issues)
        }
        return content
    }

    override fun onStart() {
        super.onStart()
        val sheet = dialog as? BottomSheetDialog ?: return
        val content = card ?: return
        configureFloatingSheet(sheet, content)
    }

    override fun onDestroyView() {
        card = null
        super.onDestroyView()
    }
}

internal class SupportCard(
    activity: FragmentActivity,
    private val channels: List<Pair<String, Int>>,
    hasHome: Boolean,
    hasIssues: Boolean,
) : LinearLayout(activity) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun dpf(value: Float) = value * resources.displayMetrics.density
    private fun color(id: Int) = context.getColor(id)
    private fun text(id: Int) = resources.getString(id)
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
        setOnScrollChangeListener { v: NestedScrollView, _, scrollY, _, _ ->
            topDivider.alpha = if (scrollY > dp(2)) 0.6f else 0f
            bottomDivider.alpha = if (v.canScrollVertically(1)) 0.6f else 0f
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

    private val heroIcon = FrameLayout(context).apply {
        val tile = ImageView(context).apply {
            setBackgroundResource(R.drawable.migo_about_tile)
            setImageResource(R.drawable.ic_launcher_foreground)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val heartBadge = ImageView(context).apply {
            background = rawCircle(color(R.color.hp_red), color(R.color.hp_card_bg), 2f)
            setImageResource(R.drawable.hp_update_badge_heart)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(5), dp(5), dp(5), dp(5))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(tile, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
        addView(heartBadge, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.BOTTOM or Gravity.END))
    }

    val primaryButton = actionButton(if (hasHome) R.string.about_support_github_cta else R.string.update_close).apply {
        minHeight = dp(50)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(color(android.R.color.white))
        background = ripple(R.color.hp_enhancement_primary, resources.getDimension(R.dimen.hp_pill_radius))
    }

    val secondaryButton = actionButton(R.string.about_feedback).apply {
        minHeight = dp(48)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.hp_text_subheadline))
        setCompoundDrawablesWithIntrinsicBounds(0, 0, R.drawable.hp_update_external, 0)
        compoundDrawablePadding = dp(5)
        isVisible = hasIssues
    }

    private val qrImage = ImageView(context).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    private val segmentViews = mutableListOf<TextView>()
    private var selectedIndex = 0

    private val body = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(6), dp(20), dp(14))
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

        // Grabber handle.
        panel.addView(View(context).apply {
            background = shape(R.color.hp_label3, dpf(2f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        })

        // Fixed header.
        panel.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(4), dp(10), dp(4))
            addView(label(R.style.HpText_Title3).apply {
                gravity = Gravity.START
                setText(R.string.about_donate)
                isAccessibilityHeading = true
            }, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(closeSlot, LayoutParams(dp(48), dp(48)))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        panel.addView(topDivider, LayoutParams(MATCH_PARENT, dpf(0.5f).toInt().coerceAtLeast(1)))

        scroller.addView(body, MATCH_PARENT, WRAP_CONTENT)
        panel.addView(scroller, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        body.addView(heroIcon, LayoutParams(dp(74), dp(72)))
        body.addView(label(R.style.HpText_Title3).apply {
            setText(R.string.about_support_heading)
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        body.addView(label(R.style.HpText_Subheadline).apply {
            val baseText = text(R.string.about_support_text)
            text = if (hasHome) baseText else "$baseText\n\n${text(R.string.about_github_pending)}"
            setLineSpacing(0f, 1.28f)
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        if (channels.isNotEmpty()) {
            // iOS-style segmented pill selector for WeChat / Alipay.
            val track = LinearLayout(context).apply {
                orientation = HORIZONTAL
                setPadding(dp(2), dp(2), dp(2), dp(2))
                background = shape(R.color.hp_segment_bg, dpf(26f))
            }
            channels.forEachIndexed { idx, (_, labelRes) ->
                val tab = TextView(context, null, 0, R.style.HpText_Subheadline).apply {
                    setText(labelRes)
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setOnClickListener {
                        if (selectedIndex != idx) performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        selectChannel(idx)
                    }
                }
                segmentViews += tab
                track.addView(tab, LayoutParams(0, WRAP_CONTENT, 1f))
            }
            body.addView(track, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })

            // Borderless in light mode (blends directly into the white sheet);
            // pure white rounded quiet-zone card in dark mode with zero harsh stroke.
            val isNight = (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            val qrFrame = FrameLayout(context).apply {
                val pad = if (isNight) dp(12) else dp(4)
                setPadding(pad, pad, pad, pad)
                if (isNight) {
                    background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dpf(20f)
                    }
                }
                addView(qrImage, FrameLayout.LayoutParams(dp(224), dp(224), Gravity.CENTER))
            }
            body.addView(qrFrame, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(12) })
            selectChannel(0)
        } else {
            val tipCard = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(14))
                background = shape(R.color.hp_segment_bg, dpf(18f), R.color.hp_separator, 0.5f)
                addView(TextView(context, null, 0, R.style.HpText_Footnote).apply {
                    setText(R.string.about_support_tip_title)
                    setTextColor(color(R.color.hp_label))
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(TextView(context, null, 0, R.style.HpText_Subheadline).apply {
                    setText(R.string.about_support_tip_body)
                    setLineSpacing(0f, 1.28f)
                }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
            }
            body.addView(tipCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        }

        // Fixed footer.
        panel.addView(bottomDivider, LayoutParams(MATCH_PARENT, dpf(0.5f).toInt().coerceAtLeast(1)))
        val footer = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
            addView(primaryButton, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(secondaryButton, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        panel.addView(footer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        attachPressScale(primaryButton)
        scroller.post { bottomDivider.alpha = if (scroller.canScrollVertically(1)) 0.6f else 0f }
    }

    private fun selectChannel(index: Int) {
        selectedIndex = index
        segmentViews.forEachIndexed { idx, view ->
            val active = idx == index
            view.isSelected = active
            view.background = if (active) shape(R.color.hp_segment_thumb, dpf(24f)) else null
            view.setTextColor(color(if (active) R.color.hp_segment_selected_tint else R.color.hp_label2))
        }
        val (file, labelRes) = channels[index]
        val art = runCatching {
            context.assets.open("support/$file").use { Drawable.createFromStream(it, null) }
        }.getOrNull()
        qrImage.setImageDrawable(art)
        qrImage.contentDescription = text(labelRes)
        if (qrImage.isLaidOut && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            qrImage.animate().cancel()
            qrImage.alpha = 0.25f
            qrImage.scaleX = 0.96f
            qrImage.scaleY = 0.96f
            qrImage.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }
}
