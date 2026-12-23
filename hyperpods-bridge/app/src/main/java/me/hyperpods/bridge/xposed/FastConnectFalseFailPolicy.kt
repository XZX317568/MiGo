package me.hyperpods.bridge.xposed

/**
 * 一次「连接失败」到底该不该画到用户眼前。
 *
 * 2026-11-11 19:45 现场（`dumpsys bluetooth_manager` 的 btm 段，同一副耳机）：
 *
 * ```
 * 42.118  手机发起 ACL        ← 本模块 42.096 请求的那一次
 * 43.906  ACL 连上
 * 44.119  RFCOMM 打开
 * 44.482  ACL 断开 reason=0x14 REMOTE_DEVICE_TERMINATED_CONNECTION_LOW_RESOURCES
 * 44.484  蓝牙栈自己重新发起  ← 距断开 2ms，不是模块发的
 * 45.846  ACL 连上
 * 47.300/47.638  A2DP/HFP 就绪
 * 51.13   电量 100|100 到手 → 超级岛
 * ```
 *
 * 19:41:32 那次一模一样（32.083 连上 → 32.615 =0x14 → 32.652 重连 → 33.385 成功）。
 * 这副耳机开盖那一下会先接受再放手，蓝牙栈随即自己重页。
 *
 * ROM 的快连面板跟着 profile 状态走：44.49 那一刻 HFP 从 CONNECTING 跳 DISCONNECTED，
 * `MiuiAirPodsFastConnectController$4.handleMessage` 收到 `what=4` 就把
 * `R.string.fast_connect_connection_fail` 画到面板上 —— 它**不检查此刻 profile 是否已经连上**，
 * 只看 view / PairingDialog 还在不在。于是出现「第一次显示连接失败、第二次才显示电量」。
 *
 * 判据只看可证的事实，不猜耳机内部在做什么：
 *  1. 耳机是不是**自己**把 ACL 拆了（0x14 / 0x08 / 0x3E 这类资源与超时），而不是用户合盖（0x13）；
 *  2. 拆掉之后蓝牙栈有没有**立刻**重新发起，并且现在确实连上了。
 *
 * 两者同时成立，这次「失败」就是已被后续链路推翻的中间态，不该占着面板。
 * 任一条件不成立（真没下文、用户合盖、栈没重连、超出宽限）就照原样画失败 ——
 * 把真失败吞掉比多显示一次失败糟得多。
 */
internal object FastConnectFalseFailPolicy {
    /** 耳机侧资源不足：接上又立刻放手。 */
    const val REASON_LOW_RESOURCES = 0x14
    /** 寻呼超时：耳机没响应；只有栈立刻重连并成功时才算中间态。 */
    const val REASON_PAGE_TIMEOUT = 0x08
    /** LMP 响应超时 / 各种临时拒绝。 */
    const val REASON_LMP_TIMEOUT = 0x3E
    /** 本地用户合盖或主动断开：真实结束。 */
    const val REASON_USER_TERMINATED = 0x13
    /** 耳机侧主动结束（通常也是合盖）。 */
    const val REASON_USER_TERMINATED_REMOTE = 0x16

    /** 从 ACL 断开到面板想画失败之间，允许多久算"同一轮尝试"。 */
    const val RECONNECT_WINDOW_MS = 12_000L

    /**
     * 这次失败是否已被后续链路推翻。
     *
     * @param dropReason 最近一次 ACL 断开原因；null = 不知道（一律不抑制）
     * @param stackRetried 断开之后蓝牙栈是否自己重新发起过连接
     * @param profilesConnected 此刻 A2DP/HFP 是否真的连着
     * @param sinceDropMs 距离那次断开过去了多久
     */
    fun shouldDeferFailure(
        dropReason: Int?,
        stackRetried: Boolean,
        profilesConnected: Boolean,
        sinceDropMs: Long
    ): Boolean {
        // 不知道断开原因就不动：宁可多显示一次失败，也不猜。
        val reason = dropReason ?: return false
        if (!isTransient(reason)) return false
        if (sinceDropMs < 0 || sinceDropMs > RECONNECT_WINDOW_MS) return false
        // 栈没重连 = 真的没下文，失败是真实的。
        if (!stackRetried) return false
        // 栈重连了但此刻还没连上：结果是未知，不是成功；让 ROM 自己报。
        return profilesConnected
    }

    /** 这些原因是"对端临时没接住"，可能在同一轮里自愈。 */
    fun isTransient(reason: Int): Boolean = when (reason) {
        REASON_LOW_RESOURCES, REASON_PAGE_TIMEOUT, REASON_LMP_TIMEOUT -> true
        REASON_USER_TERMINATED, REASON_USER_TERMINATED_REMOTE -> false
        else -> false
    }
}
