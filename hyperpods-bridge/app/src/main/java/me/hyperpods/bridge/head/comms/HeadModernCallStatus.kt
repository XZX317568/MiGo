package me.hyperpods.bridge.head.comms

/** Numeric installer diagnostics only. No account, invitation or message data crosses this boundary. */
internal data class HeadModernCallStatus(val phase: Int, val reason: Int) {
    val ready get() = phase == READY && reason == 0
    val terminal get() = phase == DISABLED || phase == FAILED

    fun unavailableReason(): String = when (reason) {
        1 -> "微信版本或进程不匹配，适配已暂停"
        2 -> "微信通话组件版本不匹配，适配已暂停"
        3 -> "微信通话接口已变化，适配已暂停"
        4 -> "原生适配加载失败，需在微信空闲时重载"
        5 -> "原生通话接口安装失败，需在微信空闲时重载"
        6 -> "原生适配已停用，需在微信空闲时重载"
        7 -> "微信通话组件已卸载，需在微信空闲时重载"
        8 -> "当前适配缺少必要通话接口"
        INVALID_REPORT -> "无法识别原生适配状态，需更新适配"
        else -> when (phase) {
            PENDING -> "等待微信通话组件加载"
            READY -> "等待通话能力上报"
            DISABLED -> "原生适配已停用，需在微信空闲时重载"
            else -> "原生通话接口初始化失败"
        }
    }

    companion object {
        // JNI Receiver::state phases; reasons 0..8 match hpwc::Reason.
        const val PENDING = 0
        const val READY = 1
        const val DISABLED = 2
        const val FAILED = 3
        private const val INVALID_REPORT = 9

        fun advance(current: HeadModernCallStatus?, phase: Int, reason: Int): HeadModernCallStatus {
            // Native installation cannot restart in one process. A delayed callback is not recovery.
            if (current?.terminal == true) return current
            val next = when {
                phase !in PENDING..FAILED || reason !in 0..8 -> HeadModernCallStatus(FAILED, INVALID_REPORT)
                reason != 0 && phase in PENDING..READY -> HeadModernCallStatus(FAILED, reason)
                else -> HeadModernCallStatus(phase, reason)
            }
            return if (current?.ready == true && next.phase == PENDING) current else next
        }
    }
}
