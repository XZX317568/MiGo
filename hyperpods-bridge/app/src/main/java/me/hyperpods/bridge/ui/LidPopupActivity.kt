package me.hyperpods.bridge.ui

import android.app.Activity
import android.os.Bundle
import me.hyperpods.bridge.widget.BatterySnapshotStore

/**
 * 开盖卡片的**手动预览入口**（`adb shell am start -n <pkg>/.ui.LidPopupActivity`）。
 *
 * 为什么还要它：卡片平时只在开盖那一刻出现 4 秒，验收/调样式时没法等；
 * 而真正负责显示的是 [LidPopupWindow]（悬浮窗）—— 这里只负责把同一张卡片拉起来给眼睛看。
 * 直接在本 Activity 里画卡片是不行的：真正的开盖发生在后台，后台起 Activity 会被系统拦掉。
 */
class LidPopupActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        val snap = runCatching { BatterySnapshotStore.read(this) }.getOrNull()
        LidPopupWindow.show(applicationContext, snap)
        finish()
    }
}
