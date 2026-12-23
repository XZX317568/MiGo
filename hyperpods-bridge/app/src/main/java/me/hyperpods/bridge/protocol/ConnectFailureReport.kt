package me.hyperpods.bridge.protocol

/**
 * 一句能直接定位的 AACP 连接失败摘要（OI-K37）。
 *
 * 原来只会打 `socket.connect failed` + 堆栈，实测抓到时**分不清**：
 * 是冷启动第一次、还是掉线后的重连、还是"刚连上又被顶掉"。
 * 这里把「第几次」「这次连接花了多久」压进一行，配合时间戳就能和宿主侧的
 * `blocked vendor AACP socket` / HFP 抖动对齐看。
 */
internal object ConnectFailureReport {
    fun describe(attemptsBefore: Int, elapsedMs: Long, error: Throwable?): String {
        val cls = error?.javaClass?.simpleName ?: "?"
        val message = error?.message?.takeIf { it.isNotBlank() } ?: "no message"
        return "AACP connect failed: attempt=" + (attemptsBefore + 1) +
            " spent=" + elapsedMs + "ms " + cls + ": " + message
    }
}
