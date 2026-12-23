package me.hyperpods.bridge.head.voice

import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A failed attempt cannot release a newer install's ownership. */
internal class HeadVoiceInstallationSlot {
    private var current: Any? = null
    @Synchronized fun acquire(): Any? = if (current != null) null else Any().also { current = it }
    @Synchronized fun owns(ticket: Any): Boolean = current === ticket
    @Synchronized fun release(ticket: Any) { if (current === ticket) current = null }
}

/** The production adapter's main-thread transaction, including asynchronously posted installation. */
internal class HeadVoiceClientLifecycle(
    private val main: Handler,
    private val isCurrent: () -> Boolean,
    private val initialize: () -> Unit,
    private val bind: () -> Unit,
    private val cleanup: () -> Unit,
    private val release: () -> Unit,
    private val onFailure: (Throwable) -> Unit,
) {
    private val retired = AtomicBoolean()
    private val attempt = AtomicLong()
    // A separate Handler keeps completion producers reachable when adapter cleanup clears main.
    private val handoff = Handler(main.looper)
    @Volatile private var pendingWork: HeadVoiceWorkBudget.Lane? = null
    private var adopted: RemoteConnection? = null
    @Volatile private var ready = false
    private var attempted = false
    val active: Boolean get() = ready && !retired.get() && isCurrent()
    private val installation = Runnable { installOnMain() }
    private val binding = Runnable { if (active) bind() }

    fun install() {
        if (retired.get() || !isCurrent()) return
        if (Looper.myLooper() === main.looper) installOnMain() else main.post(installation)
    }

    private fun installOnMain() {
        if (retired.get() || !isCurrent() || attempted) return
        attempted = true
        try {
            initialize()
            if (retired.get() || !isCurrent()) { retire(); return }
            ready = true
            main.post(binding)
        } catch (failure: Throwable) {
            // Retire before allowing another attempt; no bind may escape a failed install.
            retire()
            onFailure(failure)
        }
    }

    /** A connection's reports are serial; exact remote cleanup remains possible after retirement. */
    internal class RemoteConnection internal constructor(val attempt: Long,
        private val work: HeadVoiceWorkBudget.Lane, private val current: () -> Boolean) {
        private val alive = AtomicBoolean(true)
        private val cleanupSent = AtomicBoolean()
        fun event(generation: Long, terminal: Boolean, action: () -> Unit): Boolean {
            if (!alive.get() || !current()) return false
            return work.event(generation, terminal) { if (alive.get() && current()) action() }
        }
        fun close(cleanup: (() -> Unit)? = null) {
            alive.set(false)
            if (cleanup != null && cleanupSent.compareAndSet(false, true)) work.cancelThrough(1, cleanup)
            work.close()
        }
    }

    /**
     * Main performs only admission/adoption. The process-wide handshake lease is held until the
     * real connect returns, even if the client times out before remote registration has happened.
     */
    fun <T> acceptConnection(connect: () -> T, adopt: (T, RemoteConnection) -> Unit, discard: (T) -> Unit): Boolean {
        check(Looper.myLooper() === main.looper)
        if (!active || !handshake.compareAndSet(false, true)) return false
        val work = remoteBudget.acquire()
        if (work == null) { handshake.set(false); return false }
        val expected = attempt.incrementAndGet()
        pendingWork = work
        val releaseProducer = checkNotNull(work.holdProducer())
        val timeout = Runnable {
            if (active && attempt.get() == expected) failConnection(IllegalStateException("小爱桥接连接超时"))
        }
        handoff.postDelayed(timeout, 2_000)
        if (!work.request {
                val result = try { runCatching(connect) } finally { handshake.set(false) }
                handoff.post {
                    var kept = false
                    try {
                        handoff.removeCallbacks(timeout)
                        if (pendingWork === work) pendingWork = null
                        val value = result.getOrElse {
                            if (active && attempt.get() == expected) failConnection(it)
                            return@post
                        }
                        if (!active || attempt.get() != expected) {
                            work.cancelThrough(1) { runCatching { discard(value) } }
                            return@post
                        }
                        val channel = RemoteConnection(expected, work) { active && attempt.get() == expected }
                        try {
                            adopt(value, channel)
                            if (!active || attempt.get() != expected) {
                                channel.close { discard(value) }
                            } else {
                                adopted?.close()
                                adopted = channel
                                kept = true
                            }
                        } catch (failure: Throwable) {
                            channel.close { discard(value) }
                            failConnection(failure)
                        }
                    } finally {
                        releaseProducer()
                        if (!kept) work.close()
                    }
                }
            }) {
            handshake.set(false)
            handoff.removeCallbacks(timeout)
            if (pendingWork === work) pendingWork = null
            releaseProducer()
            work.close()
            return false
        }
        return true
    }

    /** Service loss invalidates a pending handshake without waiting for its Binder thread. */
    fun invalidateConnection(expectedAttempt: Long? = null) {
        if (expectedAttempt == null) attempt.incrementAndGet()
        else if (!attempt.compareAndSet(expectedAttempt, expectedAttempt + 1)) return
        pendingWork?.close()
        pendingWork = null
    }

    private fun failConnection(failure: Throwable) {
        retire()
        onFailure(failure)
    }

    fun retire() {
        if (!retired.compareAndSet(false, true)) return
        ready = false
        invalidateConnection()
        main.removeCallbacks(installation)
        main.removeCallbacks(binding)
        val finish = Runnable {
            try { cleanup() } finally {
                adopted?.close()
                adopted = null
                release()
            }
        }
        if (Looper.myLooper() === main.looper) finish.run() else main.post(finish)
    }

    private companion object {
        val handshake = AtomicBoolean()
        val remoteBudget = HeadVoiceWorkBudget()
    }
}
