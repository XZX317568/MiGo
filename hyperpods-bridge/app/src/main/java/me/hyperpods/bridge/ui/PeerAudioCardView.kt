package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import kotlin.math.roundToInt

/** Appears only when another source or an unfinished return needs attention. */
class PeerAudioCardView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    internal var onReturn: ((PeerAudioPresentation.Target) -> Unit)? = null
    var onSetup: (() -> Unit)? = null
    private var display = PeerAudioPresentation.Display()
    private var nativeHubStyle = false
    private val title = TextView(context, null, 0, R.style.HpText_EnhancementFeature).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detail = TextView(context, null, 0, R.style.HpText_Footnote)
    private val copy: LinearLayout
    private val action: AppCompatButton = object : AppCompatButton(context) {
        private val dividerPaint = IosDivider.newPaint(context)
        override fun dispatchDraw(canvas: Canvas) {
            if (!nativeHubStyle) IosDivider.draw(this, canvas, dividerPaint)
            super.dispatchDraw(canvas)
        }
    }.apply {
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        minHeight = minimumHeight
        setTextColor(context.getColorStateList(R.color.hp_action_text))
        setBackgroundResource(R.drawable.hp_ios_row_bg)
        backgroundTintList = null
        stateListAnimator = null
        elevation = 0f
        translationZ = 0f
        val horizontal = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        val vertical = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
        setPadding(horizontal, vertical, horizontal, vertical)
        setWillNotDraw(false)
    }

    init {
        orientation = VERTICAL
        visibility = GONE
        setBackgroundResource(R.drawable.hp_ios_card)
        clipToOutline = true
        val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        copy = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(inset, inset, inset, 0)
            addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = resources.getDimensionPixelSize(R.dimen.hp_footer_top_gap)
                bottomMargin = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
            })
        }
        addView(copy, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(action, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        action.setOnClickListener {
            if (!action.isEnabled) return@setOnClickListener
            when (display.action) {
                PeerAudioPresentation.Action.RETURN -> display.target?.let { onReturn?.invoke(it) }
                PeerAudioPresentation.Action.SETUP -> onSetup?.invoke()
                PeerAudioPresentation.Action.NONE -> Unit
            }
            // Acceptance is not completion; the service owns the result.
        }
    }

    /** Visual presentation override when injected inside HyperOS native Hub headset card. */
    internal fun applyNativeHubStyle(night: Boolean) {
        nativeHubStyle = true
        val surfaceBg = if (night) 0x14FFFFFF else 0x0A000000
        val titleColor = if (night) 0xE6FFFFFF.toInt() else 0xE6000000.toInt()
        val detailColor = if (night) 0x8AFFFFFF.toInt() else 0x8A000000.toInt()
        val pillBg = if (night) 0x294D9BFF else 0x143482FF
        val pillPressedBg = if (night) 0x3D4D9BFF else 0x243482FF
        val pillText = if (night) 0xFF5CA3FF.toInt() else 0xFF3482FF.toInt()
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(surfaceBg)
        }
        val padH = dp(14)
        val padTop = dp(12)
        copy.setPadding(padH, padTop, padH, 0)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.setTextColor(titleColor)
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        detail.setTextColor(detailColor)
        (detail.layoutParams as? LayoutParams)?.bottomMargin = dp(10)
        fun capsule(color: Int) = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(color)
        }
        action.apply {
            setTextColor(pillText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumHeight = dp(48)
            minHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), capsule(pillPressedBg))
                addState(intArrayOf(android.R.attr.state_focused), capsule(pillPressedBg))
                addState(intArrayOf(), capsule(pillBg))
            }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = padH
                marginEnd = padH
                bottomMargin = dp(12)
            }
            invalidate()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    internal fun showSnapshot(snapshot: ControlUiSnapshot?, dispatching: PeerAudioPresentation.Target? = null) {
        display = PeerAudioPresentation.from(snapshot)
        visibility = if (display.state == PeerAudioPresentation.State.HIDDEN) GONE else VISIBLE
        if (visibility != VISIBLE) return
        val state = display.state
        title.text = when (state) {
            PeerAudioPresentation.State.REMOTE_MEDIA -> if (display.peerName.isBlank())
                context.getString(R.string.peer_audio_remote_unknown)
                else context.getString(R.string.peer_audio_remote_named, display.peerName)
            PeerAudioPresentation.State.REMOTE_CALL -> if (display.peerName.isBlank())
                context.getString(R.string.peer_audio_call_unknown)
                else context.getString(R.string.peer_audio_call_named, display.peerName)
            PeerAudioPresentation.State.LOCAL_CALL -> context.getString(R.string.peer_audio_local_call)
            PeerAudioPresentation.State.UNAVAILABLE -> context.getString(R.string.peer_audio_state_unavailable)
            PeerAudioPresentation.State.REQUESTING -> context.getString(R.string.peer_audio_returning)
            PeerAudioPresentation.State.CONFIRMED -> context.getString(R.string.peer_audio_confirmed)
            PeerAudioPresentation.State.FAILED -> context.getString(R.string.peer_audio_failed)
            PeerAudioPresentation.State.HIDDEN -> ""
        }
        detail.text = context.getString(when {
            state == PeerAudioPresentation.State.UNAVAILABLE -> R.string.peer_audio_state_unavailable_detail
            state == PeerAudioPresentation.State.LOCAL_CALL || state == PeerAudioPresentation.State.REMOTE_CALL ->
                R.string.peer_audio_call_detail
            state == PeerAudioPresentation.State.REQUESTING -> R.string.peer_audio_returning_detail
            state == PeerAudioPresentation.State.CONFIRMED -> R.string.peer_audio_confirmed_detail
            display.paused -> R.string.peer_audio_paused_detail
            display.entitled != true -> R.string.peer_audio_access_detail
            display.action == PeerAudioPresentation.Action.NONE -> R.string.peer_audio_wait_detail
            state == PeerAudioPresentation.State.FAILED -> R.string.peer_audio_failed_detail
            else -> R.string.peer_audio_remote_detail
        })
        action.visibility = if (display.action == PeerAudioPresentation.Action.NONE) GONE else VISIBLE
        val busy = display.action == PeerAudioPresentation.Action.RETURN && dispatching != null && dispatching == display.target
        action.text = context.getString(when {
            busy -> R.string.peer_audio_returning
            display.action == PeerAudioPresentation.Action.SETUP -> R.string.peer_audio_setup
            else -> R.string.peer_audio_return
        })
        action.isEnabled = !busy && display.action != PeerAudioPresentation.Action.NONE
        action.alpha = if (busy) .5f else 1f
    }
}
