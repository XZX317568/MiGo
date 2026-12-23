package me.hyperpods.bridge.protocol

/**
 * 关键状态的**一行快照**。
 *
 * 为什么要有：这次真机排查里反复出现同一类问题 —— 故障时没人知道"模块自己以为处于什么状态"。
 * 例如基线漂移那次，日志里只有回调，看不出内部旗标；只能靠离线回放去猜。
 * 现在每次状态转换都打一行 `HyperPods/State`，出问题先看这一行：
 *
 * ```
 * adb logcat -s HyperPods/State
 * ```
 *
 * 设计约束：
 *  - **纯数据 + 纯格式化**，不碰 Android API —— 单测直接钉住"每个字段都真的出现"
 *    （少一个字段就是静默丢信息，正是这个项目最忌讳的那类问题）；
 *  - **只读**：只是把已有字段读出来，不改变任何判定；
 *  - 只在状态转换处打印（连接就绪 / 让出 / 抢回 / 开关双设备），不按时间刷屏。
 */
internal data class StateDigest(
    val reason: String,
    val connected: Boolean,
    val controlReady: Boolean,
    val multiDevice: Boolean,
    val peerHoldsAudio: Boolean,
    val listeningMode: Int,
    val earWorn: String,
    val media: MediaState,
) {
    fun format(): String = buildString {
        append("reason=").append(reason)
        append(" connected=").append(connected)
        append(" controlReady=").append(controlReady)
        append(" multiDevice=").append(multiDevice)
        append(" peerHolds=").append(peerHoldsAudio)
        append(" mode=").append(listeningMode)
        append(" ear=").append(earWorn)
        append(" music=").append(media.musicActive)
        append(" lastKnown=").append(media.lastKnownActive?.toString() ?: "null")
        append(" pausedForOther=").append(media.pausedForOtherDevice)
        append(" recentlyLost=").append(media.recentlyLostOwnership)
        append(" takingOver=").append(media.pausedWhileTakingOver)
        append(" pendingReclaim=").append(media.pendingReclaim)
        append(" notBeforeIn=").append(media.notBeforeInMs).append("ms")
        append(" deadlineIn=").append(media.deadlineInMs).append("ms")
    }
}

/** [MediaActions] 的只读镜像字段（同样不碰 Android API，便于单测）。 */
internal data class MediaState(
    val musicActive: Boolean,
    val lastKnownActive: Boolean?,
    val pausedForOtherDevice: Boolean,
    val recentlyLostOwnership: Boolean,
    val pausedWhileTakingOver: Boolean,
    val pendingReclaim: Boolean,
    val notBeforeInMs: Long,
    val deadlineInMs: Long,
)
