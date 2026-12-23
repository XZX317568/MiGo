package me.hyperpods.bridge.ui

/** Live strength editing: latest-value sampling plus an exact final value, within one session. */
internal class AdaptiveStrengthGesture {
    var progress = 50
        private set
    var dragging = false
        private set
    private var session: Pair<Long, String>? = null
    private var lastSubmitted = progress
    private var submittedAt: Long? = null

    fun sync(value: Int, active: Boolean, currentSession: Pair<Long, String>) {
        if (!active || session != currentSession) cancel()
        if (!dragging) progress = value.coerceIn(0, 100)
    }

    fun begin(currentSession: Pair<Long, String>) {
        session = currentSession
        lastSubmitted = progress
        submittedAt = null
        dragging = true
    }

    fun move(value: Int) {
        if (dragging) progress = value.coerceIn(0, 100)
    }

    /** First movement sends immediately; subsequent movement replaces, rather than queues, values. */
    fun sample(now: Long, active: Boolean, currentSession: Pair<Long, String>): Int? {
        if (!active || session != currentSession) cancel()
        if (nextSampleDelay(now) != 0L) return null
        lastSubmitted = progress
        submittedAt = now
        return progress
    }

    fun nextSampleDelay(now: Long): Long? {
        if (!dragging || progress == lastSubmitted) return null
        return submittedAt?.let { (it + SAMPLE_MS - now).coerceAtLeast(0L) } ?: 0L
    }

    fun release(active: Boolean, currentSession: Pair<Long, String>): Int? {
        val value = progress.takeIf { dragging && active && session == currentSession && it != lastSubmitted }
        cancel()
        return value
    }

    fun cancel() {
        dragging = false
        session = null
        submittedAt = null
    }

    // 100 → 200ms：每次写入都会让服务端回一整套状态回调，设置页那边是跨进程读，
    // 太频繁会把 UI 线程切成 100ms 一段（真机实测触摸事件都被攒成一批）。松手仍会补最后一次。
    companion object { const val SAMPLE_MS = 200L }
}
