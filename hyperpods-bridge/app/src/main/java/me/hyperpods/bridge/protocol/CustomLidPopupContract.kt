package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.service.LidPopupPreferences

/**
 * 开盖 → 自定义弹窗的跨进程契约（蓝牙进程 → 本 App）。
 *
 * 为什么要有它：开盖事件只有蓝牙进程里的扫描回调能可靠拿到（见 AirPodsLidTrigger），
 * 而卡片要由 App 画。两边只共用这里的常量，避免再出现「一边写 A、一边听 B」的死链。
 */
object CustomLidPopupContract {
    const val ACTION = "me.hyperpods.bridge.action.LID_POPUP_OPEN"
    const val ACTION_CANCEL = "me.hyperpods.bridge.action.LID_POPUP_CANCEL"

    /**
     * 接收器要求的**发送方**权限。
     *
     * 不能用我们自己的签名权限：这条通道是**蓝牙进程（uid 1002）→ 本 App**，
     * 蓝牙进程拿不到我们的签名，写了就收不到（R17 同款自伤）。
     * 实测 `com.android.bluetooth` 持有 `BLUETOOTH_PRIVILEGED: granted=true`，
     * 而普通 App 没有 → 既能收到，又挡住了伪造。
     */
    const val SENDER_PERMISSION = "android.permission.BLUETOOTH_PRIVILEGED"

    const val EXTRA_ADDRESS = "address"
    const val EXTRA_ID = "opening_id"
    const val EXTRA_DEADLINE = "deadline_elapsed"
    const val REQUEST_MS = 2_000L
    const val SHOWN = 1

    /** 「用户是否开启自定义弹窗」的跨进程只读偏好键（见 service/ExposedPrefs 白名单）。 */
    const val PREF_KEY = LidPopupPreferences.FEATURE_ID
}
