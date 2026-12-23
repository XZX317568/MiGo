package me.hyperpods.bridge.protocol

/**
 * 「自定义耳机弹窗」要不要显示（纯逻辑，可单测）。
 *
 * 四条硬门槛，缺一不可：
 *  1. 用户在 prefs 里开着；
 *  2. 已授予「显示在其他应用上层」—— Android 10+ 后台起 Activity 要靠它；
 *  3. 屏幕亮着；
 *  4. 没锁屏（锁屏上画不了卡片，此时应退回原生面板）。
 *
 * 与可信开盖跟踪器统一为 6 秒冷却，不吞掉正常的再次开盖。
 */
object CustomLidPopupPolicy {

    const val VISIBLE_MS = 4_000L
    const val THROTTLE_MS = 6_000L

    fun shouldShow(
        enabled: Boolean,
        canDrawOverlays: Boolean,
        screenOn: Boolean,
        locked: Boolean,
        nowMs: Long,
        lastShownMs: Long
    ): Boolean {
        if (!enabled) return false
        if (!canDrawOverlays) return false
        if (!screenOn) return false
        if (locked) return false
        return lastShownMs == 0L || nowMs - lastShownMs >= THROTTLE_MS
    }
}
