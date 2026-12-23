package me.hyperpods.bridge.service

/**
 * Owns one backend until destruction. Closing rejects new work immediately and never waits for
 * Bluetooth/Binder work; the last already-entered call disposes the backend outside the gate lock.
 */
internal class BackendLifecycleGate<T : Any>(
    create: () -> T,
    start: (T) -> Unit,
    private val stop: (T) -> Unit
) {
    private val lock = Any()
    private var closed = false
    private var activeCalls = 0
    private var stopClaimed = false
    private var owner: T? = null

    private val holder = lazy {
        val created = create()
        try {
            start(created)
        } catch (failure: Throwable) {
            try {
                stop(created)
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
        synchronized(lock) { owner = created }
        created
    }

    /** An initialization in progress is not an available snapshot. Never waits for the lazy lock. */
    fun isInitialized(): Boolean = synchronized(lock) { !closed && holder.isInitialized() }

    fun acquire(): Lease<T> = tryAcquire()
        ?: throw IllegalStateException("HyperPods: service is shutting down")

    /** Same-process events may initialize while open; a destroyed service quietly ignores them. */
    fun tryAcquire(): Lease<T>? {
        synchronized(lock) {
            if (closed) return null
            activeCalls++
        }
        return try {
            Lease(holder.value, ::release)
        } catch (failure: Throwable) {
            release()
            throw failure
        }
    }

    /** Passive rendering/state readers never initialize a backend, including during destruction. */
    fun acquireExisting(): Lease<T>? = synchronized(lock) {
        if (closed || !holder.isInitialized()) return null
        activeCalls++
        Lease(checkNotNull(owner), ::release)
    }

    fun close() {
        val stopping = synchronized(lock) {
            closed = true
            claimStopIfIdle()
        }
        stopping?.let(stop)
    }

    private fun release() {
        val stopping = synchronized(lock) {
            check(activeCalls > 0) { "backend lease released twice" }
            activeCalls--
            claimStopIfIdle()
        }
        stopping?.let(stop)
    }

    private fun claimStopIfIdle(): T? {
        if (!closed || activeCalls != 0 || stopClaimed) return null
        val stopping = owner ?: return null
        stopClaimed = true
        owner = null
        return stopping
    }

    class Lease<T : Any> internal constructor(val backend: T, private val release: () -> Unit) : AutoCloseable {
        private val released = java.util.concurrent.atomic.AtomicBoolean()
        override fun close() {
            if (released.compareAndSet(false, true)) release()
        }
    }
}
