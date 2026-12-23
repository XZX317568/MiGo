package com.tencent.mm.plugin.voip.ui

import android.app.Activity
import android.os.Bundle
import android.widget.FrameLayout

class VideoActivity : Activity() {
    @JvmField var d: y43.c? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(FrameLayout(this))
    }
}
