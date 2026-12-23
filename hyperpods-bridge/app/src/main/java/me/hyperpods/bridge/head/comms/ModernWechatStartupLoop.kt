package me.hyperpods.bridge.head.comms

/** A serial background queue owns loading and startup. Settings changes only
 * invalidate queued attempts; they never close an installed process adapter. */
internal class ModernWechatStartupLoop(
    private val enqueue: (Long, Runnable) -> Unit,
    private val load: () -> Boolean,
    private val open: () -> Session,
    private val failed: (Int) -> Unit
) {
    interface Session {
        fun attempt(): Boolean
        val pending: Boolean
        fun close()
    }

    private var requested = false
    private var generation = 0L
    private var terminal = false
    // Accessed only on the supplied serial background queue.
    private var loaded = false
    private var session: Session? = null
    private var retryMillis = 1_000L

    fun requested(enabled: Boolean) {
        val ticket = synchronized(this) {
            if (terminal || requested == enabled) return
            requested = enabled
            ++generation
        }
        if (enabled) enqueue(0, Runnable { attempt(ticket, resetDelay = true) })
    }

    @Synchronized private fun current(ticket: Long) =
        !terminal && requested && generation == ticket

    private fun attempt(ticket: Long, resetDelay: Boolean = false) {
        if (!current(ticket)) return
        if (resetDelay) retryMillis = 1_000L
        try {
            if (!loaded) {
                if (!load()) { fail(4); return }
                loaded = true
            }
            if (!current(ticket)) return
            val active = session ?: open().also { session = it }
            if (!current(ticket)) return
            if (active.attempt()) return
            if (!active.pending) {
                // The startup session already reported its specific terminal reason.
                synchronized(this) { terminal = true; ++generation }
                active.close()
                return
            }
            if (!current(ticket)) return
            val delay = retryMillis
            retryMillis = (retryMillis * 2).coerceAtMost(30_000L)
            enqueue(delay, Runnable { attempt(ticket) })
        } catch (_: Throwable) { fail(8) }
    }

    private fun fail(reason: Int) {
        val notify = synchronized(this) {
            if (terminal) false else { terminal = true; ++generation; true }
        }
        if (!notify) return
        runCatching { failed(reason) }
        runCatching { session?.close() }
    }
}
