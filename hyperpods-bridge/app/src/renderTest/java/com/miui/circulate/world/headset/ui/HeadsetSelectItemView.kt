package com.miui.circulate.world.headset.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.R

/** Host boundary fixture: real Android views, host's reflected A/z field contract. Not HyperOS artwork. */
class HeadsetSelectItemView(context: Context) : LinearLayout(context) {
    val A = TextView(context).apply { textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
    val z = ImageView(context).apply { setImageResource(R.drawable.hp_hub_adaptive_selector) }
    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(0, 12, 0, 12)
        addView(z, LayoutParams(28, 28))
        addView(A, LayoutParams(-1, -2))
    }
}
