package me.hyperpods.bridge.ui

import android.content.Context
import android.util.AttributeSet
import me.hyperpods.bridge.R

/** Static localized Settings illustration. Only the support action is interactive. */
class BluetoothPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SystemSurfacePreviewView(context, attrs, defStyleAttr,
    R.string.bt_preview_headline, R.string.bt_preview_intro,
    R.drawable.hp_bluetooth_preview, R.string.bt_preview_picture_description,
    R.string.bt_preview_demo, 0, R.string.bt_preview_compatibility,
    bluetoothPreview = true)
