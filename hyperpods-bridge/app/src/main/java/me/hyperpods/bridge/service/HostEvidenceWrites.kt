package me.hyperpods.bridge.service

/** Invalidation and the final preference writes share one boundary across all host reports. */
internal object HostEvidenceWrites {
    private val lock = Any()
    private var epoch = 0L
    private var preferenceChanges = 0
    @Volatile var onChanged: (() -> Unit)? = null

    fun begin(): Long = synchronized(lock) { epoch }

    /** Callers finish package/Provider reads and prepare editors before entering this block. */
    fun commit(expected: Long, write: () -> Boolean): Boolean {
        val stored = synchronized(lock) {
            if (preferenceChanges != 0 || expected != epoch) false else write()
        }
        // A report can contain current and legacy records. Publish only after all of them
        // commit, outside the storage lock; consumers then read the completed observation.
        if (stored) onChanged?.let { runCatching(it) }
        return stored
    }

    /**
     * A failed preferences commit briefly publishes its attempted generation in memory.
     * Reports cannot persist that generation before rollback, then revive on the next retry.
     */
    fun <T> changingPreferences(write: () -> T): T = synchronized(lock) {
        epoch++
        preferenceChanges++
        try {
            write()
        } finally {
            preferenceChanges--
        }
    }

    fun invalidate(clear: () -> Unit) = synchronized(lock) {
        epoch++
        clear()
    }
}
