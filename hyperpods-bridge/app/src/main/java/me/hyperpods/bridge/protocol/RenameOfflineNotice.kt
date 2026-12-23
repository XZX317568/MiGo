package me.hyperpods.bridge.protocol

/**
 * Rename is an explicit live write. No reconnect path replays a remembered name.
 */
internal object RenameOfflineNotice {
    @Suppress("UNUSED_PARAMETER")
    fun message(connected: Boolean, multiDeviceEnabled: Boolean, name: String): String =
        if (connected) "已发送重命名请求：$name"
        else "耳机控制尚未就绪，请连接后重新修改名称；不会在重连后写入"
}
