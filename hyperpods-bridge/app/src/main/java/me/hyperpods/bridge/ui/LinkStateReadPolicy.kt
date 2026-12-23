package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.LinkState

/**
 * App 头图读 linkState 失败时怎么渲染（复核 L4）。
 *
 * 以前读失败直接沿用缓存：服务已经死了、App 也没有 binder 时，头图仍可能停在「已连接」。
 * 现在：桥接没起 → 0；读到就按读到的；**根本没有 control** → 按未连接（2）；
 * 只有「有 control 但这次 binder 读抛了」才沿用上一次值（瞬时抖动不该让界面乱跳）。
 */
internal object LinkStateReadPolicy {

    /**
     * 注意：`!bridgeStarted` 时返回 0（CONTROL_READY）只是沿用 AIDL 三态码的哨兵；
     * 调用方必须先判 `bridgeStarted` 再解释（App 用 `AppStatusCopy` 保证这一点）。
     */
    fun resolve(bridgeStarted: Boolean, readState: Int?, hasControl: Boolean, cachedState: Int): Int = when {
        !bridgeStarted -> LinkState.CONTROL_READY.code()
        readState != null -> readState
        !hasControl -> LinkState.OFFLINE.code()
        else -> cachedState
    }
}