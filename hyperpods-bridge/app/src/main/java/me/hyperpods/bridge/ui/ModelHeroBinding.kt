package me.hyperpods.bridge.ui

import android.view.View
import android.widget.ImageView
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.AirPodsModel

/** Supported AirPods keep separate left, right and case imagery. */
internal object ModelHeroBinding {
    fun bind(header: View, model: AirPodsModel) = bind(header, model.modelNumbers.firstOrNull().orEmpty())

    fun bind(header: View, modelNumber: String) {
        val publicArt = me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK
        if (publicArt) {
            // The labelled battery columns are sufficient; no picture implies an unverified model.
            for (id in listOf(R.id.heroProductImage, R.id.heroRightImage, R.id.heroCaseImage))
                header.findViewById<View>(id)?.visibility = View.GONE
        } else {
            for (id in listOf(R.id.heroProductImage, R.id.heroRightImage, R.id.heroCaseImage))
                header.findViewById<View>(id)?.visibility = View.VISIBLE
        }
        val badgeVisibility = if (publicArt) View.VISIBLE else View.GONE
        for (id in listOf(R.id.heroLeftBadge, R.id.heroRightBadge, R.id.heroCaseBadge))
            header.findViewById<View>(id)?.visibility = badgeVisibility
        if (!publicArt) {
            val art = AppleDeviceArt.of(modelNumber)
            val image = header.findViewById<ImageView>(R.id.heroProductImage) ?: return
            fun bindImage(target: ImageView?, key: Int?) {
                if (target == null || target.tag == key) return
                target.setImageDrawable(AppleDeviceArt.drawable(header.context, key))
                target.tag = key
            }
            // Preserve the existing generic earphone placeholder without assigning it a model or capabilities.
            bindImage(image, art?.left ?: R.drawable.pair_pro2_left)
            bindImage(header.findViewById(R.id.heroRightImage), art?.right ?: R.drawable.pair_pro2_right)
            bindImage(header.findViewById(R.id.heroCaseImage), art?.case ?: R.drawable.pair_pro2_case)
        }
        header.findViewById<View>(R.id.heroRightColumn)?.visibility = View.VISIBLE
        header.findViewById<View>(R.id.heroCaseColumn)?.visibility = View.VISIBLE
        header.findViewById<TextView>(R.id.heroLeftBadge)?.setText(R.string.app_battery_left)
        header.findViewById<IosBatteryView>(R.id.batteryLeft)?.a11yLabel =
            header.context.getString(R.string.app_battery_left)
    }
}
