package me.hyperpods.bridge.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot

/** Phone policy, independent of the earphone's automatic Bluetooth connection setting. */
class AutomaticReturnView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    var onChoose: ((Boolean) -> Unit)? = null
    var onSetup: (() -> Unit)? = null
    private val manual = IosOptionRow(context)
    private val automatic = IosOptionRow(context)
    private val detail = TextView(context, null, 0, R.style.HpText_SectionFooter)
    private val setup = AppCompatButton(context).apply {
        setText(R.string.peer_audio_setup)
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        minHeight = minimumHeight
        stateListAnimator = null
        elevation = 0f
        setTextAppearance(R.style.HpText_Body_Tint)
        val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        val vertical = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
        setPadding(inset, vertical, inset, vertical)
        setBackgroundResource(R.drawable.hp_ios_row_bg)
        backgroundTintList = null
    }

    init {
        orientation = VERTICAL
        addView(TextView(context, null, 0, R.style.HpText_SectionHeader).apply {
            setText(R.string.audio_return_policy_title)
        })
        addView(IosCard(context).apply {
            addView(manual); addView(automatic); addView(setup)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(detail)
        manual.onSelected = { onChoose?.invoke(false); false }
        automatic.onSelected = { onChoose?.invoke(true); false }
        setup.setOnClickListener { onSetup?.invoke() }
        showSnapshot(null)
    }

    internal fun showSnapshot(snapshot: ControlUiSnapshot?) {
        val flags = snapshot?.booleanValues.orEmpty()
        val value = flags["automatic_audio_return"]
        val access = PeerAudioPresentation.access(flags)
        manual.bind(context.getString(R.string.audio_return_manual), value == false)
        automatic.bind(context.getString(R.string.audio_return_automatic), value == true)
        // Reading is essential: do not paint a default check when an older service lacks the key.
        listOf(manual, automatic).forEach {
            it.isEnabled = value != null && access.active
            it.alpha = if (it.isEnabled) 1f else .5f
        }
        val needsSetup = access.enabled == false || access.paused
        setup.visibility = if (needsSetup) View.VISIBLE else View.GONE
        detail.visibility = if (needsSetup && !access.paused) View.GONE else View.VISIBLE
        detail.setText(when {
            access.paused -> R.string.peer_audio_paused_detail
            !access.active || value == null -> R.string.audio_return_unread
            value -> R.string.audio_return_automatic_detail
            else -> R.string.audio_return_manual_detail
        })
    }
}
