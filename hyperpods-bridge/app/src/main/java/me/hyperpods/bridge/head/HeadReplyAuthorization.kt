package me.hyperpods.bridge.head

/** Public reasons are fixed strings; native account/message/error details never cross this interface. */
enum class HeadReplyAuthorization(val wireCode: Int, val reason: String) {
    ALLOWED(0, ""),
    APP_UNLOCK_REQUIRED(1, "请先解锁原应用，再发起新的回复"),
    UNAVAILABLE(2, "原应用授权检查暂不可用，本次回复已取消"),
    EXPIRED(3, "回复目标已失效"),
    POLICY_DENIED(4, "原应用当前不允许回复"),
    TIMEOUT(5, "回复授权已超时，本次回复已取消"),
    DIFFERENT_USER(6, "此通知属于其他 Android 用户，专用回复已暂停"),
    QQ_UNLOCK_REQUIRED(7, "请先在 QQ 完成手势解锁，再发起新的回复"),
    GROUP_UNAVAILABLE(8, "当前群的发言权限尚未就绪，本次回复已取消");

    companion object {
        fun fromWire(value: Int): HeadReplyAuthorization = values().firstOrNull { it.wireCode == value } ?: UNAVAILABLE
    }
}
