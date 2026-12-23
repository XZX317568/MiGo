package me.hyperpods.bridge.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.core.widget.NestedScrollView
import me.hyperpods.bridge.R

/** Only the feature detail pages opt in. Leave the home, local preferences and diagnostics alone. */
internal class OfflineFeaturePage private constructor(
    val key: String,
    val title: Int,
    val detail: Int,
    private val column: LinearLayout
) {
    private val normalGravity = column.gravity
    private val deviceOnly = mutableListOf<IosCard>()

    init {
        for (card in column.children.filterIsInstance<IosCard>()) {
            // These groups have no local action. IosCard also owns their headings and footnotes.
            if (key == "eq" || key == "find" || key == "version" ||
                (key == "device" && card.findViewById<View>(R.id.rowName) == null) ||
                (key == "a11y" && card.children.any { it is IosOptionRow })) {
                deviceOnly += card
            } else {
                card.children.filterIsInstance<IosRow>().forEach { row ->
                    row.collapseUnreadOffline = true
                }
            }
        }
    }

    fun showOffline(offline: Boolean) {
        column.gravity = if (offline) Gravity.CENTER_VERTICAL else normalGravity
        deviceOnly.forEach { it.setContentSuppressed(offline) }
    }

    companion object {
        private val copy = mapOf(
            "sounds" to (R.string.offline_audio_title to R.string.offline_audio_body),
            "gestures" to (R.string.offline_gestures_title to R.string.offline_gestures_body),
            "a11y" to (R.string.offline_timing_title to R.string.offline_timing_body),
            "calls" to (R.string.offline_calls_title to R.string.offline_calls_body),
            "find" to (R.string.offline_find_title to R.string.offline_find_body),
            "battery" to (R.string.offline_battery_title to R.string.offline_battery_body),
            "device" to (R.string.offline_device_title to R.string.offline_device_body),
            "version" to (R.string.offline_version_title to R.string.offline_version_body),
            "eq" to (R.string.offline_eq_title to R.string.offline_eq_body),
            "hha" to (R.string.offline_hearing_title to R.string.offline_hearing_body),
            "hpp" to (R.string.offline_hearing_title to R.string.offline_hearing_body)
        )

        fun attach(key: String, view: View): ConnectionRecoveryView? {
            val (title, detail) = copy[key] ?: return null
            val scroll = view.findViewById<NestedScrollView>(R.id.pageScroll) ?: return null
            val column = scroll.getChildAt(0) as? LinearLayout ?: return null
            val page = OfflineFeaturePage(key, title, detail, column)
            return ConnectionRecoveryView(view.context).apply {
                id = R.id.connectionRecovery
                forFeature(page)
                column.addView(this, 0, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        }
    }
}
