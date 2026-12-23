package me.hyperpods.bridge.protocol.bluetooth

import java.io.IOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.WeakHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Pure (Android-free) outbound write helper for AACP packets.
 *
 * Extracted so the send behaviour is testable with plain JUnit: the failure modes that
 * used to be invisible — a null stream, an IOException on write, a failed flush — must
 * all surface as `false` instead of being swallowed by `?.write()/?.flush()`.
 *
 * Contract:
 *  - `null` stream      -> `false` (nothing was sent)
 *  - write throws       -> `false`
 *  - flush throws       -> `false`
 *  - success            -> writes all bytes, then flushes, returns `true` (order guaranteed)
 *
 * Callable from Java as `PacketWriter.write(packet, out)`.
 */
object PacketWriter {
    const val DEFAULT_TIMEOUT_MS = 3_000L

    // At most two physical writers can exist, including an uncooperative old native write.
    // A small bounded queue bridges the microsecond handoff window while a free worker returns
    // to idle; a replacement still fails closed within its timeout if both workers are stuck.
    private val workers = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>(8), { task ->
            Thread(task, "HyperPods-aacp-write").apply { isDaemon = true }
        }, ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
    // Values never retain the stream/key after a task completes. A timed-out stream stays
    // retired while its socket owns it, so a subsequent control cannot resurrect its lane.
    private val lanes = WeakHashMap<OutputStream, Lane>()

    /** One active write and one queued write per physical stream, FIFO and fail-closed. */
    private class Lane {
        private val pending = ArrayDeque<FutureTask<Boolean>>()
        private var active = false
        private var retired = false
        private val runner = Runnable { drain() }

        fun submit(task: FutureTask<Boolean>): Boolean = synchronized(this) {
            if (retired || pending.size >= 1) return@synchronized false
            pending.addLast(task)
            if (!active) {
                active = true
                try { workers.execute(runner) } catch (_: RejectedExecutionException) {
                    active = false
                    pending.remove(task)
                    return@synchronized false
                }
            }
            true
        }

        private fun drain() {
            while (true) {
                val next = synchronized(this) {
                    if (retired || pending.isEmpty()) { active = false; return }
                    pending.removeFirst()
                }
                next.run()
            }
        }

        fun retire() {
            synchronized(this) {
                retired = true
                while (pending.isNotEmpty()) pending.removeFirst().cancel(false)
            }
            workers.remove(runner)
        }
    }

    /**
     * The caller captures both stream and abort target before enqueueing. No physical I/O runs
     * on the caller (which may own a session monitor). Validation runs immediately before and
     * after the physical operation; timeout can close only that captured old socket.
     */
    @JvmStatic
    fun writeBounded(packet: ByteArray, outputStream: OutputStream?,
        isCurrent: () -> Boolean, abort: () -> Unit, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        if (outputStream == null || timeoutMs <= 0L || !isCurrent()) return false
        val lane = synchronized(lanes) { lanes.getOrPut(outputStream) { Lane() } }
        val bytes = packet.copyOf()
        val task = FutureTask<Boolean> {
            isCurrent() && write(bytes, outputStream) && isCurrent()
        }
        if (!lane.submit(task)) return false
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS) && isCurrent()
        } catch (_: TimeoutException) {
            // Recheck before abort, but never look up a new global socket in the abort closure.
            // Even if the generation expired, closing its captured handle is harmless/required.
            isCurrent()
            lane.retire()
            task.cancel(true)
            runCatching(abort)
            false
        } catch (_: InterruptedException) {
            lane.retire()
            task.cancel(true)
            runCatching(abort)
            Thread.currentThread().interrupt()
            false
        } catch (_: CancellationException) {
            false
        } catch (_: ExecutionException) {
            false
        }
    }

    @JvmStatic
    fun write(packet: ByteArray, outputStream: OutputStream?): Boolean {
        if (outputStream == null) return false
        return try {
            outputStream.write(packet)
            outputStream.flush()
            true
        } catch (e: IOException) {
            false
        }
    }
}