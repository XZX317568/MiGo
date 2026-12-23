package me.hyperpods.bridge.protocol

/**
 * 「本机是否该**自动**抢回音频」的判据，从 [MediaActions] 的播放回调里抽出来（挑刺第 3 轮）。
 *
 * 为什么值得抽：原先这条决策埋在 `MediaActions` 的 `onPlaybackConfigChanged` 里，含 6 个旗标与
 * 两个时间量；而它声称的保护 **`autoReclaimAllowed` 根本没有被读到**（声明在 `MediaActions.kt:65`、
 * 赋值在 `ProtocolSession.kt:490`、**全仓零调用**）—— 于是"让出音频后静默 3 秒"从来没生效。
 * 抽成纯函数后，旗标组合可穷尽单测，接线错误也会被测试抓住。
 *
 * 语义（对齐 `MediaActions` 的既有注释与 LibrePods 规则）：
 *  - 用户显式调用「切回手机」入口不经过本函数；
 *  - 播放回调中的真实上升沿可跨静默窗暂存，到期复核并仅消费一次；
 *  - **自动**抢回（音乐上升沿）→ 必须是耳机回报「对端持有音频」才考虑，
 *    且必须**已过静默窗**（`autoReclaimAllowed`）——否则会把对端正准备起播的第一下踢掉。
 *
 * 为什么对端的持有证据是**必要**条件，而不是只在让出窗口内才要求：本机持续播放时
 * （短视频信息流每次换片都会产生新的播放上升沿），音频本来就在本机、耳机也没被对端占用，
 * 此时发起一次 reclaim 没有任何可切回的东西 —— 却会弹出「正在切回」并把 A2DP 停/起一次。
 * 没有对端持有的证据就保持安静；只有耳机确实回报对端在用，才把声音拉回来。
 */
internal object ReclaimDecision {

    /**
     * 自动抢回（无用户按键）是否放行。
     *
     * @param isActive 当前系统有音乐在放
     * @param hasMusicOrMovie 这个播放会话是音乐/视频（排除提示音之类）
     * @param pausedWhileTakingOver 正在接管途中（避免重入）
     * @param lastKnownIsMusicActive 上一拍记录的播放态；只有"从非播放变播放"（上升沿）才动作
     * @param peerOccupiesAudio 耳机回报"对端正放着音"；为 false 时不抢回（本机在放，抢了也无事可做）
     * @param autoReclaimAllowed 静默窗是否已过（拿不到闸门时按 `true` 处理，保持旧行为）
     */
    fun shouldAutoReclaim(
        isActive: Boolean,
        hasMusicOrMovie: Boolean,
        pausedWhileTakingOver: Boolean,
        lastKnownIsMusicActive: Boolean?,
        peerOccupiesAudio: Boolean,
        autoReclaimAllowed: Boolean,
    ): Boolean {
        if (pausedWhileTakingOver) return false
        if (!isActive || !hasMusicOrMovie) return false
        // 只在上升沿动作:同一拍的重复回调（UI/状态刷新）不算"用户重新播放"。
        if (lastKnownIsMusicActive == true) return false
        // 没有对端正放着音的证据就不抢：本地本来就在放，抢回来是无操作，
        // 只会白弹一次「正在切回」并把 A2DP 停/起一次。
        if (!peerOccupiesAudio) return false
        // 自动抢回必须等静默窗过 —— 这一条原先没接线(见类 KDoc)。
        return autoReclaimAllowed
    }
}
