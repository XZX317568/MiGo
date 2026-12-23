package me.hyperpods.bridge.head.comms

/** Owns one cold l1.o invocation and its detached root launch. All host calls and
 * client callbacks happen outside the monitor. A prepared engine remains owned
 * until the page/preparation path explicitly commits it. */
internal class ModernWechatColdSession(
    private val valid: () -> Boolean,
    private val cancelJobs: () -> Unit,
    private val release: (committed: Boolean) -> Unit,
    private val prepared: (Boolean) -> Unit
) : ModernWechatSubcallUi.Route {
    private val lock = Any()
    private var frames = 0
    private var roots = 0
    private var outerDone = false
    private var stopped = false
    private var notified = false
    private var accepted = false
    private var released = false
    private var jobsCancelled = false

    inner class Frame internal constructor() : AutoCloseable {
        private var closed = false
        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                check(frames > 0)
                frames--
            }
            drain()
        }
    }

    inner class Root internal constructor() {
        private var done = false
        fun complete(success: Boolean) {
            synchronized(lock) {
                if (done) return
                done = true
                check(roots > 0)
                roots--
                if (!success) stopped = true
            }
            drain()
        }
    }

    fun current(): Boolean {
        val live = synchronized(lock) { !stopped && !released }
        if (!live) return false
        if (valid()) return true
        cancel()
        return false
    }

    fun enter(): Frame? {
        if (!current()) return null
        return synchronized(lock) {
            if (stopped || released) null else { frames++; Frame() }
        }
    }

    /** Reserve before invoking launch: inline completion must not outrun attach. */
    fun root(): Root? {
        if (!current()) return null
        return synchronized(lock) {
            if (stopped || released) null else { roots++; Root() }
        }
    }

    fun outerCompleted(success: Boolean) {
        synchronized(lock) {
            if (outerDone) return
            outerDone = true
            if (!success) stopped = true
        }
        drain()
    }

    /** Called only after the guarded page + target-bound preparation succeeds. */
    fun commit(): Boolean {
        if (!current()) return false
        val committed = synchronized(lock) {
            if (!notified || !outerDone || roots != 0 || frames != 0 || stopped || released) false
            else { accepted = true; true }
        }
        drain()
        return committed
    }

    override fun cancel() {
        synchronized(lock) {
            if (accepted || released) return
            stopped = true
        }
        drain()
    }

    private fun drain() {
        var cancel = false
        var notify: Boolean? = null
        var finish: Boolean? = null
        synchronized(lock) {
            if (released) return
            if (stopped && !jobsCancelled) { jobsCancelled = true; cancel = true }
            if (!notified && stopped) { notified = true; notify = false }
            if (outerDone && roots == 0 && frames == 0) {
                if (!stopped && !notified) { notified = true; notify = true }
                if (stopped || accepted) { released = true; finish = accepted }
            }
        }
        if (cancel) cancelJobs()
        // Cleanup before a negative client result once host frames have unwound.
        if (finish != null) release(finish)
        if (notify != null) {
            prepared(notify == true && current())
        }
    }
}
