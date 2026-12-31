package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.ViewCompat
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.transparency.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** Uses the App's existing grouped cards, dynamic text and full-size explicit apply actions. */
class TransparencyTuningView(context: Context) : LinearLayout(context) {
    var onRead: (() -> Unit)? = null
    var onDisable: (() -> Unit)? = null
    var onBack: (() -> Unit)? = null
    var onEdit: ((TransparencyEdit) -> Unit)? = null

    init {
        orientation = VERTICAL
        val pad = dimen(R.dimen.hp_page_margin)
        setPadding(pad, dimen(R.dimen.hp_page_top_padding), pad, dimen(R.dimen.hp_page_bottom_padding))
    }

    fun render(state: TransparencyTuningState) {
        removeAllViews()
        addView(label(R.string.transparency_intro), params(R.dimen.hp_footer_top_gap))
        card {
            addView(label(status(state), R.style.HpText_Body).apply {
                tag = "transparency-status"
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, params())
            state.failure?.let { failure -> addView(label(reason(failure)), params(R.dimen.hp_footer_top_gap)) }
            if (state.phase in setOf(TransparencyPhase.OFF, TransparencyPhase.UNAVAILABLE, TransparencyPhase.ERROR, TransparencyPhase.ACCEPTED_UNCONFIRMED)) {
                addView(button(if (state.phase == TransparencyPhase.OFF) R.string.transparency_read else R.string.transparency_retry, primary = true) { onRead?.invoke() }, params(R.dimen.hp_connection_action_gap))
            } else {
                addView(button(R.string.transparency_refresh, !state.busy) { onRead?.invoke() }, params(R.dimen.hp_connection_action_gap))
                addView(button(R.string.transparency_stop) { onDisable?.invoke() }, params(R.dimen.hp_connection_action_gap))
            }
        }
        val value = state.settings ?: return
        card {
            addView(toggle(R.string.transparency_enabled, value.enabled, state.canEdit) { onEdit?.invoke(TransparencyEdit.Enabled(it)) }, params())
            addView(label(R.string.transparency_shared), params(R.dimen.hp_footer_top_gap))
        }
        val editable = state.canEdit && value.enabled
        card {
            addView(label(R.string.transparency_gain_group, R.style.HpText_Body).apply {
                isAccessibilityHeading = true;typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            }, params())
            slider(R.string.transparency_amplification, R.string.transparency_amplification_hint,
                value.amplification, -value.amplificationLimit, value.amplificationLimit, editable) { TransparencyEdit.Amplification(it) }
            addView(divider(), params(R.dimen.hp_connection_action_gap))
            slider(R.string.transparency_balance, R.string.transparency_balance_hint,
                value.balance, -value.balanceLimit, value.balanceLimit, editable) { TransparencyEdit.Balance(it) }
            addView(label(R.string.transparency_gain_limit), params(R.dimen.hp_footer_top_gap))
        }
        for (ear in TransparencyEar.entries) card {
            addView(label(if (ear == TransparencyEar.LEFT) R.string.transparency_left else R.string.transparency_right,
                R.style.HpText_Body).apply {
                    isAccessibilityHeading = true;typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                }, params())
            slider(R.string.transparency_tone, R.string.transparency_tone_hint, value.tone(ear), -1f, 1f, editable,
                earLabel = ear) { TransparencyEdit.Tone(ear, it) }
            addView(divider(), params(R.dimen.hp_connection_action_gap))
            slider(R.string.transparency_noise, R.string.transparency_noise_hint, value.noiseReduction(ear), 0f, 1f, editable,
                earLabel = ear) { TransparencyEdit.NoiseReduction(ear, it) }
            addView(divider(), params(R.dimen.hp_connection_action_gap))
            addView(toggle(R.string.transparency_conversation, value.conversationBoost(ear), editable, ear) {
                onEdit?.invoke(TransparencyEdit.ConversationBoost(ear, it))
            }, params(R.dimen.hp_footer_top_gap))
        }
    }

    private fun LinearLayout.slider(title: Int, hint: Int, current: Float, low: Float, high: Float, enabled: Boolean,
                                    earLabel: TransparencyEar? = null, edit: (Float) -> TransparencyEdit) {
        val name = if (earLabel == null) context.getString(title) else context.getString(R.string.transparency_ear_control,
            context.getString(if (earLabel == TransparencyEar.LEFT) R.string.transparency_left else R.string.transparency_right), context.getString(title))
        var draft = current
        val text = TextView(context).apply {
            setTextAppearance(R.style.HpText_Body); text = valueText(name, draft)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL);fontFeatureSettings = "tnum"
        }
        addView(text, params(R.dimen.hp_connection_action_gap))
        addView(label(hint), params(R.dimen.hp_footer_top_gap))
        val apply = button(R.string.transparency_apply, false) { onEdit?.invoke(edit(draft)) }.apply {
            contentDescription = context.getString(R.string.transparency_apply_control, name)
        }
        val seek = SeekBar(context, null, 0, R.style.HpSeekBar).apply {
            max = 200
            progress = if (high > low) (((current - low) / (high - low)) * max).roundToInt().coerceIn(0, max) else 0
            isEnabled = enabled && high - low > .0001f
            alpha = if (isEnabled) 1f else .48f
            minimumHeight = dp(48)
            contentDescription = name
            ViewCompat.setStateDescription(this, valueText(name, current))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    draft = low + (high - low) * progress / bar.max
                    text.text = valueText(name, draft)
                    ViewCompat.setStateDescription(bar, text.text)
                    val dirty = enabled && abs(draft - current) > .0001f
                    apply.isEnabled = dirty
                    apply.alpha = if (dirty) 1f else .48f
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        // AbsSeekBar measures its drawable height; minimumHeight alone does not reserve a full hit area.
        addView(seek, params().apply { height = dp(48) })
        addView(apply, params(R.dimen.hp_footer_top_gap))
    }

    private fun valueText(name: String, value: Float) = context.getString(R.string.transparency_value, name, (value * 100).roundToInt())
    private fun toggle(title: Int, checked: Boolean, enabled: Boolean, ear: TransparencyEar? = null, action: (Boolean) -> Unit): View {
        val spokenLabel = if (ear != null) {
            context.getString(
                R.string.transparency_ear_control,
                context.getString(if (ear == TransparencyEar.LEFT) R.string.transparency_left else R.string.transparency_right),
                context.getString(title)
            )
        } else {
            context.getString(title)
        }
        val switchView = IosSwitch(context).apply {
            setCheckedSilently(checked, animate = false)
            isEnabled = enabled
            alpha = if (enabled) 1f else .48f
            contentDescription = spokenLabel
            onUserToggle = { value ->
                // Keep the switch on its last readback while the requested value is verified.
                setCheckedSilently(checked, animate = false)
                isEnabled = false
                alpha = .48f
                action(value)
            }
        }
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            addView(
                TextView(context).apply {
                    setText(title)
                    setTextAppearance(R.style.HpText_Body)
                    alpha = if (enabled) 1f else .6f
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) }
            )
            addView(switchView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            contentDescription = spokenLabel
            setOnClickListener {
                if (switchView.isEnabled) switchView.performClick()
            }
        }
    }

    private fun divider() = View(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, resources.getDimensionPixelSize(R.dimen.hp_separator_height).coerceAtLeast(1))
        setBackgroundColor(context.getColor(R.color.hp_separator))
        alpha = 0.5f
    }

    private fun status(state: TransparencyTuningState) = when (state.phase) {
        TransparencyPhase.OFF -> R.string.transparency_off
        TransparencyPhase.UNAVAILABLE -> R.string.transparency_unavailable
        TransparencyPhase.READING -> R.string.transparency_reading
        TransparencyPhase.READY -> R.string.transparency_ready
        TransparencyPhase.WRITING -> R.string.transparency_writing
        TransparencyPhase.VERIFYING -> R.string.transparency_verifying
        TransparencyPhase.CONFIRMED -> R.string.transparency_confirmed
        TransparencyPhase.NOT_APPLIED -> R.string.transparency_not_applied
        TransparencyPhase.ACCEPTED_UNCONFIRMED -> R.string.transparency_accepted_unconfirmed
        TransparencyPhase.ERROR -> R.string.transparency_error
    }

    private fun reason(failure: TransparencyFailure) = when (failure) {
        TransparencyFailure.SESSION_CHANGED -> R.string.transparency_reason_session
        TransparencyFailure.UNAVAILABLE -> R.string.transparency_reason_unavailable
        TransparencyFailure.CONNECT, TransparencyFailure.DISCONNECTED -> R.string.transparency_reason_connection
        TransparencyFailure.TIMEOUT -> R.string.transparency_reason_timeout
        TransparencyFailure.PROTOCOL, TransparencyFailure.INVALID_VALUE -> R.string.transparency_reason_value
        TransparencyFailure.REJECTED -> R.string.transparency_reason_rejected
    }

    private fun card(block: LinearLayout.() -> Unit) {
        addView(IosCard(context).apply {
            val pad = dimen(R.dimen.hp_row_h_padding)
            setPadding(pad, pad, pad, pad)
            block()
        }, params(R.dimen.hp_card_gap))
    }
    private fun label(text: Int, style: Int = R.style.HpText_Subheadline) = TextView(context).apply { setTextAppearance(style); setText(text) }
    private fun button(text: Int, enabled: Boolean = true, primary: Boolean = false, action: () -> Unit) = AppCompatButton(context).apply {
        setText(text); isAllCaps = false; gravity = Gravity.CENTER
        setTextAppearance(R.style.HpText_Body_Tint)
        minWidth = 0; minimumWidth = 0
        minHeight = dimen(R.dimen.hp_connection_action_height); minimumHeight = minHeight
        isEnabled = enabled
        alpha = if (enabled) 1f else .48f
        backgroundTintList = null
        stateListAnimator = null
        elevation = 0f
        if (primary) setTextColor(context.getColor(android.R.color.white))
        else setTextColor(context.getColorStateList(R.color.hp_action_text))
        val surface = if (primary) R.color.hp_enhancement_primary else R.color.hp_card_bg
        val shape = { color: Int -> GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_pill_radius)
            setColor(context.getColor(color))
        } }
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(surface))
            addState(intArrayOf(android.R.attr.state_pressed), LayerDrawable(arrayOf(
                shape(surface), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(android.R.attr.state_focused), LayerDrawable(arrayOf(
                shape(surface), shape(R.color.hp_press_highlight))))
            addState(intArrayOf(), shape(surface))
        }
        val gap = dimen(R.dimen.hp_connection_action_gap)
        setPaddingRelative(gap, gap, gap, gap)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            action()
        }
    }
    private fun params(gap: Int? = null) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = gap?.let(::dimen) ?: 0
    }
    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
}
