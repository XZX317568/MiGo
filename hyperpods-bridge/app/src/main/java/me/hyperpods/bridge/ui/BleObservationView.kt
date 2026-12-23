package me.hyperpods.bridge.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.BleObservationReason
import me.hyperpods.bridge.protocol.BleObservationState

/** Optional companion to the battery header; the Activity owns visibility and lifecycle. */
class BleObservationView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    var onRefresh: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null
    internal var onFixAccess: ((BleObservationReason) -> Unit)? = null
    private var state = BleObservationState()
    private var lastMessage = 0
    private val detail = TextView(context, null, 0, R.style.HpText_Body).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        val vertical = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
        setPaddingRelative(inset, vertical, 0, vertical)
    }
    private val action = AppCompatButton(context).apply {
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = null
        setBackgroundResource(R.drawable.hp_ios_row_bg)
        setTextAppearance(R.style.HpText_Body_Tint)
        minWidth = 0
        minimumWidth = 0
        minHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        minimumHeight = minHeight
        val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
        setPaddingRelative(inset, 0, inset, 0)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        clipToOutline = true
        setBackgroundResource(R.drawable.hp_ios_card)
        addView(detail, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(action, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        action.setOnClickListener {
            if (!action.isEnabled) return@setOnClickListener
            when {
                state.scanning -> onCancel?.invoke()
                state.reason in ACCESS_REASONS -> onFixAccess?.invoke(state.reason)
                else -> onRefresh?.invoke()
            }
        }
        showState(state)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val required = action.paint.measureText(action.text.toString()) + action.paddingLeft + action.paddingRight
            val stacked = action.visibility == VISIBLE && required > width / 2f
            val direction = if (stacked) VERTICAL else HORIZONTAL
            if (orientation != direction) {
                orientation = direction
                (detail.layoutParams as LayoutParams).apply {
                    this.width = if (stacked) LayoutParams.MATCH_PARENT else 0
                    weight = if (stacked) 0f else 1f
                }
                val inset = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
                val vertical = resources.getDimensionPixelSize(R.dimen.hp_row_v_padding)
                detail.setPaddingRelative(inset, vertical, if (stacked) inset else 0, if (stacked) 0 else vertical)
                (action.layoutParams as LayoutParams).apply {
                    gravity = if (stacked) Gravity.END else Gravity.CENTER_VERTICAL
                }
            }
            val limit = if (stacked) width else width / 2
            if (action.maxWidth != limit) action.maxWidth = limit
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    internal fun showState(next: BleObservationState) {
        state = next
        val message = when {
            next.scanning && next.reading != null -> R.string.ble_observation_reading
            next.scanning -> R.string.ble_observation_scanning
            next.reason == BleObservationReason.PERMISSION -> R.string.ble_observation_permission
            next.reason == BleObservationReason.BLUETOOTH_OFF -> R.string.ble_observation_bluetooth
            next.reason == BleObservationReason.LOCATION_OFF -> R.string.ble_observation_location
            next.reason == BleObservationReason.UNSUPPORTED -> R.string.ble_observation_unsupported
            next.reason == BleObservationReason.NO_TARGET || next.reason == BleObservationReason.NOT_PAIRED ->
                R.string.ble_observation_pair
            next.reason == BleObservationReason.SCAN_FAILED -> R.string.ble_observation_failed
            next.reason == BleObservationReason.RATE_LIMITED -> R.string.ble_observation_wait
            next.reading != null -> R.string.ble_observation_reading
            next.nearbyDetected -> R.string.ble_observation_unowned
            next.reason == BleObservationReason.TIMEOUT -> R.string.ble_observation_none
            next.reason == BleObservationReason.CANCELLED -> R.string.ble_observation_cancelled
            else -> R.string.ble_observation_idle
        }
        if (message != lastMessage) {
            detail.setText(message)
            lastMessage = message
        }
        val label = when {
            next.scanning -> R.string.ble_observation_stop
            next.reason == BleObservationReason.PERMISSION -> R.string.ble_observation_grant
            next.reason in ACCESS_REASONS -> R.string.ble_observation_settings
            else -> R.string.ble_observation_refresh
        }
        action.setText(label)
        action.contentDescription = context.getString(if (label == R.string.ble_observation_refresh)
            R.string.ble_observation_refresh_description else label)
        action.isEnabled = next.reason != BleObservationReason.UNSUPPORTED &&
            next.reason != BleObservationReason.CLOSED
        action.visibility = if (action.isEnabled) VISIBLE else GONE
    }

    private companion object {
        val ACCESS_REASONS = setOf(BleObservationReason.PERMISSION, BleObservationReason.BLUETOOTH_OFF,
            BleObservationReason.LOCATION_OFF, BleObservationReason.NO_TARGET, BleObservationReason.NOT_PAIRED)
    }
}
