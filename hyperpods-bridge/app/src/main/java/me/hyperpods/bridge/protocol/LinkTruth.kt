package me.hyperpods.bridge.protocol

/**
 * 「到底连没连」的**唯一**判据 —— 纯函数，无 Android、无 Binder。
 *
 * 为什么要有它（2026-10-18）：AACP 控制通道断掉不等于耳机断开。多设备（多点）模式下，
 * 本模块刻意只在"系统链路在、且没在放本地音频"时**不主动开**控制通道（为了不惊动耳机、
 * 也为了不跟 iPad 抢音频），此时系统 ACL 明明连着、音乐也照常从耳机出，但界面却统一写
 * 「未连接」—— 用户看到的就是"它自己断连了"。这是**假信息**，和本项目历史上
 * "看着有、其实不动" 属同一族缺陷。
 *
 * 三个状态：
 * - [LinkState.CONTROL_READY]：控制通道在线（能读能写、电量/模式都是真值）；
 * - [LinkState.SYSTEM_ONLY]：系统蓝牙链路在，控制通道按策略待命（可以说"接管控制"，但**不能**说"未连接"）；
 * - [LinkState.OFFLINE]：系统链路也不在，才是真正的未连接。
 */
internal enum class LinkState {
    CONTROL_READY,
    SYSTEM_ONLY,
    OFFLINE;

    /** Binder/AIDL 上的码值：0/1/2，与 `IAirPodsControl.getLinkState` 的文档一致。 */
    fun code(): Int = when (this) {
        CONTROL_READY -> 0
        SYSTEM_ONLY -> 1
        OFFLINE -> 2
    }

    companion object {
        /** Unknown observations stay unknown; callers must not infer a physical disconnect. */
        fun fromCode(code: Int): LinkState? = when (code) {
            0 -> CONTROL_READY
            1 -> SYSTEM_ONLY
            2 -> OFFLINE
            else -> null
        }

    }
}

internal object LinkTruth {

    fun of(controlConnected: Boolean, systemLinkUp: Boolean): LinkState = when {
        controlConnected -> LinkState.CONTROL_READY
        systemLinkUp -> LinkState.SYSTEM_ONLY
        else -> LinkState.OFFLINE
    }
}
