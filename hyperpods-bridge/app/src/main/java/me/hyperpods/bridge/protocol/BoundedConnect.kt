package me.hyperpods.bridge.protocol

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 有界阻塞：把没有超时参数的调用（典型是 `BluetoothSocket.connect()`）放进 worker 线程，
 * 超时就 `abort()` 并返回 null。
 *
 * 为什么需要（2026-10-18）：`BluetoothSocket.connect()` 在蓝牙服务正在重启 / 厂商占着通道时
 * 会**长时间不返回**（历史实测 116 s）。它跑在唯一的重连循环线程上，一旦卡住，整个循环
 * （包括用户点「重连」后的即时应答）都停摆 —— 用户看到的就是"点了没反应，一直断着"。
 *
 * 纯 Java 实现，不碰 Android 类，可单测。
 */
internal object BoundedConnect {

    const val DEFAULT_TIMEOUT_MS = 12_000L

    /**
     * @param timeoutMs 超时上限
     * @param remainingBudgetMs 当前额外预算；null 表示只受 timeoutMs 限制。到期时重读，允许用户接管。
     * @param abort 超时后用来打断阻塞调用（通常是 `socket.close()`）
     * @param block 真正会阻塞的调用
     * @return [block] 的返回值；**超时返回 null**。若 [block] 抛异常，则在返回后原样抛出。
     */
    fun <T> run(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        remainingBudgetMs: () -> Long? = { null },
        abort: () -> Unit,
        block: () -> T
    ): T? {
        val startedAtNs = System.nanoTime()
        val timeoutNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        if (timeoutNs == 0L || remainingBudgetMs()?.let { it <= 0L } == true) {
            runCatching { abort() }
            return null
        }
        val latch = CountDownLatch(1)
        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable>()

        val worker = Thread({
            try {
                result.set(block())
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                latch.countDown()
            }
        }, "HyperPods-connect-bounded")
        worker.isDaemon = true
        worker.start()

        var finished = false
        try {
            while (true) {
                val remainingNs = timeoutNs - (System.nanoTime() - startedAtNs)
                val budgetMs = remainingBudgetMs()
                if (remainingNs <= 0L || (budgetMs != null && budgetMs <= 0L)) break
                // Both a probe and an ordinary request can lose their session/target while
                // connect() blocks. Recheck cancellation only during this active connect;
                // the overall timeout and the separate disconnected idle wait stay unchanged.
                val cancellationWaitNs = TimeUnit.MILLISECONDS.toNanos(minOf(budgetMs ?: 250L, 250L))
                val waitNs = minOf(remainingNs, cancellationWaitNs)
                if (latch.await(waitNs, TimeUnit.NANOSECONDS)) {
                    // A result delivered after the probe deadline is not permission to
                    // handshake. A user promotion clears that deadline and keeps it valid.
                    finished = remainingBudgetMs()?.let { it > 0L } ?: true
                    break
                }
                // Re-read cancellation/promotion without extending the ordinary cap.
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!finished) {
            // 打断阻塞中的 connect：关掉底层 socket 会让它立刻抛 IOException 退出。
            runCatching { abort() }
            return null
        }
        failure.get()?.let { throw it }
        return result.get()
    }
}
