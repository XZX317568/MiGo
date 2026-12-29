package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.LinkState

/** App 头图状态行的取值（T1 抽出来是为了和通知/磁贴/组件做同一物理状态的对照）。 */
internal object AppStatusCopy {

    /** @return 非连接时该显示的字符串资源；已连接返回 null（调用方显示设备名）。 */
    fun statusRes(connected: Boolean, bridgeStarted: Boolean, linkStateCode: Int): Int? = when {
        connected -> null
        !bridgeStarted -> R.string.app_status_bridge_not_started
        LinkState.fromCode(linkStateCode) == LinkState.SYSTEM_ONLY -> R.string.app_status_system_only
        LinkState.fromCode(linkStateCode) == LinkState.OFFLINE -> R.string.app_status_disconnected
        else -> R.string.app_status_unknown
    }
}
