package me.hyperpods.bridge.xposed

/**
 * 看门狗该不该把 A2DP 让给对端。
 *
 * 两枚时间戳、同一条 TTL：
 * - 耳机上报「音频在对端」；
 * - App 声明「控制通道被动」（双设备开着、本机没在放、也没有待处理的接管）。
 *
 * 未知或过期都**不**抑制重连。App 被 HyperOS 冻结后若不再刷新，
 * 过期必须失效 —— 否则看门狗会永远以为「不该重连 A2DP」，本机再放也没声音。
 * 活着的 App 每次广播都会重新盖戳，所以正常让出不会被这条 TTL 提前打断。
 */
internal object PeerAudioHold {
    fun suppressesA2dpReclaim(
        peerAtMs: Long,
        passiveAtMs: Long,
        nowMs: Long,
        ttlMs: Long,
    ): Boolean = fresh(peerAtMs, nowMs, ttlMs) || fresh(passiveAtMs, nowMs, ttlMs)

    /** 广播断言为真时盖上 [nowMs]；断言为假时清成 0。 */
    fun stamp(asserted: Boolean, nowMs: Long): Long = if (asserted) nowMs else 0L

    private fun fresh(atMs: Long, nowMs: Long, ttlMs: Long): Boolean {
        if (atMs == 0L || ttlMs <= 0L) return false
        val age = nowMs - atMs
        // 时钟回拨不算「还新鲜」：负年龄若当成未过期，会又粘住。
        return age >= 0L && age < ttlMs
    }
}
