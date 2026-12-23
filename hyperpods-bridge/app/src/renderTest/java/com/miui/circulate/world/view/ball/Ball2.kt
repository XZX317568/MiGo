package com.miui.circulate.world.view.ball

import android.content.Context
import android.widget.ImageView
import android.widget.LinearLayout
import me.hyperpods.bridge.R

/** ROM boundary only: product icon and an unrelated neighbour to catch overly broad replacement. */
class Ball2(context: Context) : LinearLayout(context) {
    val mIcon = ImageView(context).apply { id = R.id.icon }
    init { addView(mIcon) }
    fun setIcon(resource: Int) { mIcon.setImageResource(resource) }
}
