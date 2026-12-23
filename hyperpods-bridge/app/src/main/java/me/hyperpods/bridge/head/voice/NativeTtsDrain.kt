package me.hyperpods.bridge.head.voice

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** Invalidation is immediate; output operations share the stop lock, never drain/network waits. */
internal class NativeTtsOutputGate(private val isCurrent: () -> Boolean) {
    private val output = Any()
    private val disposed = AtomicBoolean(false)
    @Volatile private var live = true

    fun isLive() = live && isCurrent()
    fun leaseIsCurrent() = isCurrent()
    fun <T> withOutput(action: () -> T): T? = synchronized(output) {
        if (isLive()) action() else null
    }

    fun invalidate(stopOutput: () -> Unit) {
        live = false
        synchronized(output) { stopOutput() }
    }

    fun beginCleanup() = disposed.compareAndSet(false, true)
}

/** Counts accepted PCM, not requested bytes or elapsed speaking time. No Android dependencies. */
internal class NativeTtsDrain(private val sampleRate: Int) {
    enum class Result { WAITING, DRAINED, FAILED, CANCELLED }

    private var live = true
    private var failed = false
    private var transmitted = false
    private var finished = false
    private var acceptedBytes = 0L
    private var head = 0L
    private var previousRawHead = 0L
    private var wraps = 0L

    init { require(sampleRate > 0) }

    @Synchronized fun isLive() = live && !failed

    @Synchronized fun write(requested: Int, accepted: Int) {
        if (!live || failed) return
        if (requested <= 0 || accepted != requested || accepted % BYTES_PER_FRAME != 0) {
            failed = true
        } else acceptedBytes += accepted
    }

    @Synchronized fun transmissionEnded(success: Boolean) {
        if (live) { transmitted = success; if (!success) failed = true }
    }

    @Synchronized fun nativeFinished() {
        if (live) { finished = true; if (!transmitted || acceptedBytes == 0L) failed = true }
    }

    @Synchronized fun fail() { if (live) failed = true }
    @Synchronized fun cancel() { live = false }

    @Synchronized fun observe(rawPlaybackHead: Int): Result {
        if (!live) return Result.CANCELLED
        if (failed) return Result.FAILED
        val raw = rawPlaybackHead.toLong() and 0xffffffffL
        if (raw < previousRawHead) {
            if (previousRawHead - raw > 0x80000000L) wraps++ else failed = true
        }
        previousRawHead = raw
        head = (wraps shl 32) + raw
        if (failed) return Result.FAILED
        return if (transmitted && finished && acceptedBytes > 0 && head >= acceptedBytes / BYTES_PER_FRAME)
            Result.DRAINED else Result.WAITING
    }

    @Synchronized fun drainBudgetMs(): Long =
        (((acceptedBytes / BYTES_PER_FRAME - head).coerceAtLeast(0) * 1000 / sampleRate) + 1000)
            .coerceIn(1000, 6000)

    companion object { private const val BYTES_PER_FRAME = 2 }
}

/** Weak keys use reference identity, and tombstones outlive a disposed owner without retaining it. */
internal class NativeTtsBindings<T : Any> {
    private class Entry<T : Any>(key: Any, value: T) {
        val key = WeakReference(key)
        val value = WeakReference(value)
    }
    data class Lookup<T>(val owned: Boolean, val value: T?)
    private val entries = ArrayList<Entry<T>>()

    @Synchronized fun bind(key: Any, value: T) {
        entries.removeAll { it.key.get() == null }
        check(entries.none { it.key.get() === key }) { "Native object already owned" }
        entries += Entry(key, value)
    }

    @Synchronized fun lookup(key: Any): Lookup<T> {
        entries.removeAll { it.key.get() == null }
        val entry = entries.firstOrNull { it.key.get() === key }
        return Lookup(entry != null, entry?.value?.get())
    }
}
