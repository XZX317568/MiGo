package me.hyperpods.bridge.protocol.routing

/**
 * 接管音频的决策类型。
 *
 * [CONNECT_AUDIO_ONLY] — 本机已拥有 ownership 且音源为本机，
 *   只需恢复 A2DP/HFP 连接，不重复发送 Hijack。
 * [FULL_HIJACK] — 对端拥有或音源为对端，
 *   需发送 OWNS=1 + 媒体信息 + SmartRouting + Hijack + connectAudio。
 */
enum class TakeoverDecision {
    CONNECT_AUDIO_ONLY,
    FULL_HIJACK
}

/**
 * 纯函数：根据当前 ownership、音源归属、以及对端是否刚抢走过，决定接管策略。
 *
 * 与 LibrePods 上游 takeOver 逻辑一致：
 * - 已拥有 + 音源为本机 + **对端没有刚抢走** → 跳过重度 hijack
 * - 其他情况 → 完整 hijack
 *
 * @param ownsAlready 当前 OWNS_CONNECTION 状态（aacp.owns）
 * @param sourceIsLocal 音源是否为本机（mac 匹配或音源为 NONE）
 * @param peerTookOver 对端是否刚抢走过（`otherDeviceTookOver`）
 *
 * 挑刺第 4 轮 N3：**第 3 个参数是补上的** —— 此前这个函数只有两个入参、且**生产代码零调用**，
 * 而真正在跑的判据（`ProtocolSession.takeOverAudio`）一直是**三个**条件。也就是说它的单测
 * 钉住的契约与实际生效的不同：读测试会得出「已拥有+音源为本机就跳过」的错误结论。
 * 现在签名与线上一致，并由 `takeOverAudio` 真正调用它。
 */
fun decideTakeover(
    ownsAlready: Boolean,
    sourceIsLocal: Boolean,
    peerTookOver: Boolean,
): TakeoverDecision {
    return if (ownsAlready && sourceIsLocal && !peerTookOver) {
        TakeoverDecision.CONNECT_AUDIO_ONLY
    } else {
        TakeoverDecision.FULL_HIJACK
    }
}
