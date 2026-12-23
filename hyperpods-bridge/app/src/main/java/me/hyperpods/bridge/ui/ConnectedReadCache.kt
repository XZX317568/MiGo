package me.hyperpods.bridge.ui

/**
 * 「耳机连没连着」的短缓存（纯逻辑、可脱 Android 单测）。
 *
 * 为什么需要：一次 `refresh()` 之后紧跟着一次扇出，每个可见行都会问一遍 `isConnected`
 * —— 40+ 行就是一屏 40+ 次同步跨进程调用，全压在主线程上。
 *
 * 只缓存**界面可用性**判断，不缓存写入路径：`HpControlBus.write` / `connectedApi()`
 * 始终读实时值，所以断连后最多 [TTL_MS] 内某一行还显示为可点，那一下写会被服务端拒掉
 * 并提示，不会静默成功。扇出与重新绑定都会 [invalidate]。
 */
internal class ConnectedReadCache(private val ttlMs: Long = TTL_MS) {

    private var atMs = Long.MIN_VALUE / 2
    private var value = false

    /**
     * @return 命中时返回缓存值；过期（或从未写入）返回 null。
     *
     * 年龄为负（时钟回拨 / 换了时钟源）一律当作过期：单调时钟本来不该往回走，真回走了就
     * 老老实实重读一次，绝不让一份"未来写入"的值长期冒充现状。
     */
    fun hit(nowMs: Long): Boolean? {
        val age = nowMs - atMs
        if (age < 0L || age >= ttlMs) return null
        return value
    }

    fun store(nowMs: Long, connected: Boolean) {
        atMs = nowMs
        value = connected
    }

    fun invalidate() {
        atMs = Long.MIN_VALUE / 2
    }

    companion object {
        /** 两帧左右：足够覆盖一屏扇出，又短到用户察觉不到。 */
        const val TTL_MS = 120L
    }
}