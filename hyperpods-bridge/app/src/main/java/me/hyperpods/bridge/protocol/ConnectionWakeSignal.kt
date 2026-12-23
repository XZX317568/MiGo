package me.hyperpods.bridge.protocol

/**
 * One retained signal for the existing connection worker. It never starts work or grants control.
 * A checkpoint is taken before reading platform state, so an event between that read and await()
 * cannot be lost. Old workers and callbacks become inert when their generation is stopped.
 */
internal class ConnectionWakeSignal {
    data class Checkpoint internal constructor(internal val generation: Long, internal val revision: Long)
    enum class Result { CHANGED, TIMEOUT, STOPPED }

    private val monitor = Object()
    private var generation = 0L
    private var revision = 0L
    private var active = false
    private val observedValues = mutableMapOf<String, Any>()

    fun start(generation: Long) = synchronized(monitor) {
        this.generation = generation
        active = true
        revision++
        observedValues.clear()
        monitor.notifyAll()
    }

    fun stop(generation: Long) = synchronized(monitor) {
        if (!active || this.generation != generation) return@synchronized
        active = false
        revision++
        observedValues.clear()
        monitor.notifyAll()
    }

    fun checkpoint(generation: Long): Checkpoint? = synchronized(monitor) {
        if (!active || this.generation != generation) null else Checkpoint(generation, revision)
    }

    /** Explicit requests are retained even when the worker has not started waiting yet. */
    fun signal(generation: Long): Boolean = synchronized(monitor) {
        if (!active || this.generation != generation) return@synchronized false
        revision++
        monitor.notifyAll()
        true
    }

    /** Duplicate platform reports do not shorten retry delays or create discovery storms. */
    fun signalChanged(generation: Long, source: String, value: Any): Boolean = synchronized(monitor) {
        if (!active || this.generation != generation || observedValues[source] == value)
            return@synchronized false
        observedValues[source] = value
        revision++
        monitor.notifyAll()
        true
    }

    @Throws(InterruptedException::class)
    fun awaitChange(checkpoint: Checkpoint, timeoutMs: Long): Result = synchronized(monitor) {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (active && generation == checkpoint.generation && revision == checkpoint.revision) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return@synchronized Result.TIMEOUT
            monitor.wait(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
        }
        if (!active || generation != checkpoint.generation) Result.STOPPED else Result.CHANGED
    }
}

/** Keep existing retry/probe deadlines; only idle observation uses the slower fallback. */
internal object ConnectionWaitPolicy {
    /**
     * A connected session already has event wakeups for socket EOF, ACL/A2DP edges, UI visibility,
     * playback and explicit requests. The old 250 ms slice only woke the worker to discover that
     * none of those things had happened yet; it did not improve the normal event path. Keep one
     * bounded liveness checkpoint per connected idle interval instead.
     */
    const val CONNECTED_POLL_MS = 8_000L
    const val IDLE_FALLBACK_MS = 30_000L

    fun nextWaitMs(remainingMs: Long, connected: Boolean, probeBudgetMs: Long?): Long {
        val observationDelay = if (connected) CONNECTED_POLL_MS else IDLE_FALLBACK_MS
        return minOf(remainingMs.coerceAtLeast(0L), observationDelay,
            probeBudgetMs?.coerceAtLeast(0L) ?: Long.MAX_VALUE)
    }
}
