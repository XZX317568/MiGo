package me.hyperpods.bridge.protocol

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [BoundedConnect] 的真实线程回归。
 *
 * 为什么必须有这组测试（2026-10-18）：`BluetoothSocket.connect()` 没有超时参数，在蓝牙
 * 服务重启 / 厂商占着通道时会**长时间不返回**（历史实测 116 s）。它跑在唯一的重连循环
 * 线程上，一旦卡住，用户点「重连」也不会被处理 —— 现场表现就是"点了没反应，一直断着"。
 * [BoundedConnect] 把调用挪到 worker 线程，超时就 abort 并返回 null；这组用例保证：
 *  - 正常完成返回真实结果、**不**误调 abort；
 *  - 超时返回 null 且确实 abort（有界性来源）；
 *  - 异常原样透传（不能把失败吞成"超时"）；
 *  - abort 自身出错也不能破坏超时返回值；
 *  - 探针预算到期即收尾，用户接管后只取消探针上限，不取消普通上限；
 *  - 预算耗尽不能启动新工作，也不能接纳迟到成功。
 *
 * 用真实线程、单调时钟与 latch 编排，不引入 mockito/robolectric。
 */
class BoundedConnectTest {

    @Test(timeout = 5_000L)
    fun `ordinary connect revoked after null budget is captured aborts promptly`() {
        val current = AtomicBoolean(true)
        val capturedOrdinaryBudget = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val reads = AtomicInteger()
        val abortCount = AtomicInteger()
        val workerFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val result = try {
            BoundedConnect.run(
                timeoutMs = 3_000L,
                remainingBudgetMs = {
                    // Cancel only after the wait has captured null. Revocation before
                    // capture already worked and would make this regression falsely pass.
                    val budget: Long? = if (current.get()) null else 0L
                    if (reads.incrementAndGet() == 2) capturedOrdinaryBudget.countDown()
                    budget
                },
                abort = {
                    abortCount.incrementAndGet()
                    aborted.countDown()
                    releaseWorker.countDown()
                }
            ) {
                try {
                    check(capturedOrdinaryBudget.await(1, TimeUnit.SECONDS))
                    current.set(false)
                    if (!aborted.await(800, TimeUnit.MILLISECONDS)) {
                        workerFailure.set(AssertionError("ordinary cancellation waited for the full timeout"))
                    }
                    // Stay blocked until actual abort, including on the old implementation.
                    check(releaseWorker.await(4, TimeUnit.SECONDS))
                    "obsolete-result"
                } finally {
                    workerExited.countDown()
                }
            }
        } finally {
            releaseWorker.countDown()
            assertTrue("cancelled test worker must finish", workerExited.await(1, TimeUnit.SECONDS))
        }
        workerFailure.get()?.let { throw it }
        assertNull("a revoked ordinary request cannot admit its socket", result)
        assertEquals("one cancelled socket, one abort", 1, abortCount.get())
    }

    @Test
    fun `正常完成：返回 block 的结果且不调用 abort`() {
        var aborted = false
        val result = BoundedConnect.run(timeoutMs = 2_000L, abort = { aborted = true }) { 42 }
        assertEquals(
            "正常完成必须把结果原样交回，否则调用方无法判断 connect 成功",
            42,
            result
        )
        assertFalse(
            "没有超时就不该动 abort：误关 socket 会把刚建好的连接自己打断",
            aborted
        )
    }

    @Test
    fun `慢但在超时内完成：照常返回，不触发 abort`() {
        var aborted = false
        val result = BoundedConnect.run(timeoutMs = 2_000L, abort = { aborted = true }) {
            Thread.sleep(100L)
            7
        }
        assertEquals(
            "耗时约 100 ms，远小于 2 s 上限：必须拿到真实结果而不是 null",
            7,
            result
        )
        assertFalse(aborted)
    }

    @Test
    fun `超时返回 null 并调用 abort：有界性就靠这里保证`() {
        val abortCount = AtomicInteger(0)
        val startedAt = System.nanoTime()
        val result = BoundedConnect.run(
            timeoutMs = 50L,
            abort = { abortCount.incrementAndGet() }
        ) {
            Thread.sleep(500L)
            "late"
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L

        assertNull(
            "超时后必须返回 null：生产调用方靠 `?: run { 超时分支 }` 走超时处理，返回别的值会让它误判成功",
            result
        )
        assertEquals(
            "abort 必须被调用恰好一次：socket.close() 是让阻塞中的 connect 退出的唯一手段",
            1,
            abortCount.get()
        )
        assertTrue(
            "必须在超时附近（~50 ms）返回，而不是等 block 睡完 500 ms；实测 ${elapsedMs}ms。" +
                "否则唯一的重连循环会被整条卡死，用户点重连也没反应",
            elapsedMs < 400L
        )
    }

    @Test
    fun `abort 自己抛异常也不能影响超时返回值`() {
        val result = BoundedConnect.run(
            timeoutMs = 50L,
            abort = { throw IllegalStateException("socket already closed") }
        ) {
            Thread.sleep(300L)
            "late"
        }
        assertNull(
            "socket.close() 抛异常时，超时路径仍必须安全返回 null：abort 是尽力而为，" +
                "不能因为清理动作失败把超时异常/崩溃带给调用方",
            result
        )
    }

    @Test
    fun `block 抛异常原样透传，不被吞成 null也不调用 abort`() {
        var aborted = false
        try {
            BoundedConnect.run<Unit>(timeoutMs = 2_000L, abort = { aborted = true }) {
                throw IllegalStateException("socket busy")
            }
            fail(
                "block 的异常必须原样抛出：吞成 null 会让调用方把'失败'当成'超时'，" +
                    "丢掉了 ConnectFailureReport 需要的归因信息"
            )
        } catch (e: IllegalStateException) {
            assertEquals(
                "异常类型与消息必须原样保留，才能和宿主日志/真机现场对上",
                "socket busy",
                e.message
            )
        }
        assertFalse("异常返回不是超时路径，abort 不应被调用", aborted)
    }

    @Test
    fun `生产用法：阻塞调用返回 Unit 正常完成，超时才得到 null`() {
        // ProtocolSession 的实际写法：`BoundedConnect.run { sock.connect() } ?: run { 超时分支 }`。
        // 所以“正常完成 = Unit（非 null）”与“超时 = null”必须能区分开。
        val ok = BoundedConnect.run(timeoutMs = 2_000L, abort = {}) { }
        assertEquals(
            "正常完成必须返回 Unit（非 null），否则每次成功连接都会被当成超时",
            Unit,
            ok
        )

        val timeout = BoundedConnect.run(timeoutMs = 50L, abort = {}) { Thread.sleep(400L) }
        assertNull("超时必须返回 null，生产代码靠它进入超时分支", timeout)
    }

    @Test
    fun `一次超时不会污染下一次调用（每次调用状态独立）`() {
        val first = BoundedConnect.run(timeoutMs = 50L, abort = {}) {
            Thread.sleep(300L)
            "late"
        }
        assertNull("第一次调用超时返回 null", first)

        val second = BoundedConnect.run(timeoutMs = 2_000L, abort = {}) { "fresh" }
        assertEquals(
            "latch/结果容器必须每次调用独立：上一次的迟到结果不能污染下一次连接",
            "fresh",
            second
        )
    }

    @Test(timeout = 5_000L)
    fun `探针预算短于普通上限：到期即 abort 一次而非等待普通超时`() {
        val abortCount = AtomicInteger(0)
        val workerStarted = AtomicBoolean(false)
        val workerExited = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val deadlineNs = AtomicLong(0L)
        val probeBudgetMs = 200L
        val startedAt = System.nanoTime()
        val result = try {
            BoundedConnect.run(
                timeoutMs = 3_000L,
                remainingBudgetMs = {
                    // Start this test's probe clock with the real worker, not before it
                    // has been scheduled. The caller still has its independent 3 s cap.
                    val deadline = deadlineNs.get()
                    if (deadline == 0L) {
                        probeBudgetMs
                    } else {
                        val remainingNs = deadline - System.nanoTime()
                        if (remainingNs <= 0L) 0L
                        else TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L)
                    }
                },
                abort = {
                    abortCount.incrementAndGet()
                    releaseWorker.countDown()
                }
            ) {
                try {
                    deadlineNs.set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(probeBudgetMs))
                    workerStarted.set(true)
                    assertTrue("abort 必须释放阻塞的 worker", releaseWorker.await(4L, TimeUnit.SECONDS))
                    "late"
                } finally {
                    workerExited.countDown()
                }
            }
        } finally {
            releaseWorker.countDown()
            assertTrue("测试不应留下阻塞 worker", workerExited.await(1L, TimeUnit.SECONDS))
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L

        assertTrue("要验证运行中的连接被探针预算打断，而非跳过工作", workerStarted.get())
        assertNull("探针的较短预算到期必须返回 null", result)
        assertEquals("同一次超时不能重复关闭 socket", 1, abortCount.get())
        assertTrue(
            "200 ms 探针预算不能退化为等待 3 s 普通上限；实测 ${elapsedMs}ms",
            elapsedMs < 1_500L
        )
    }

    @Test(timeout = 5_000L)
    fun `合盖撤销运行中探针：不等待十二秒且只关闭一次`() {
        val budget = AtomicLong(12_000L)
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val aborts = AtomicInteger()
        val reads = AtomicInteger()
        val began = System.nanoTime()
        val result = try {
            BoundedConnect.run(timeoutMs = 12_000L, remainingBudgetMs = {
                val captured = budget.get()
                // Publish cancellation only after the waiting thread captured a long budget.
                if (reads.incrementAndGet() >= 2) waiting.countDown()
                captured
            }, abort = { aborts.incrementAndGet(); release.countDown() }) {
                try {
                    assertTrue(waiting.await(2, TimeUnit.SECONDS))
                    budget.set(0L)
                    assertTrue(release.await(2, TimeUnit.SECONDS))
                    "cancelled"
                } finally { exited.countDown() }
            }
        } finally {
            release.countDown()
            assertTrue(exited.await(1, TimeUnit.SECONDS))
        }
        assertNull(result)
        assertEquals(1, aborts.get())
        assertTrue("取消应在短切片内被重读", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 1_000L)
    }

    @Test
    fun `开始前预算为零或负数：abort 一次且 block 完全不启动`() {
        for (budgetMs in listOf(0L, -1L)) {
            val abortCount = AtomicInteger(0)
            val starts = AtomicInteger(0)
            val result = BoundedConnect.run(
                timeoutMs = 2_000L,
                remainingBudgetMs = { budgetMs },
                abort = { abortCount.incrementAndGet() }
            ) {
                starts.incrementAndGet()
                "must-not-start"
            }

            assertNull("预算 $budgetMs 已耗尽，不能接受连接结果", result)
            assertEquals("预算 $budgetMs 已耗尽，连 worker 都不应启动", 0, starts.get())
            assertEquals("预算 $budgetMs 已耗尽，仍须清理已创建的 socket", 1, abortCount.get())
        }
    }

    @Test(timeout = 5_000L)
    fun `等待期间用户接管：取消旧探针 deadline 并接纳普通上限内的成功`() {
        val promoted = AtomicBoolean(false)
        val firstBudgetRead = AtomicBoolean(true)
        val allowPromotion = CountDownLatch(1)
        val promotionRechecked = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val sawPromotion = AtomicBoolean(false)
        val abortCount = AtomicInteger(0)
        val result = try {
            BoundedConnect.run(
                timeoutMs = 3_000L,
                remainingBudgetMs = {
                    val budget = if (promoted.get()) null else 100L
                    if (budget == null) {
                        sawPromotion.set(true)
                        promotionRechecked.countDown()
                    } else if (!firstBudgetRead.getAndSet(false)) {
                        // The positive value has already been captured for this wait.
                        // Promote only now, so the caller must wake and re-read it.
                        allowPromotion.countDown()
                    }
                    budget
                },
                abort = {
                    abortCount.incrementAndGet()
                    allowPromotion.countDown()
                    promotionRechecked.countDown()
                }
            ) {
                try {
                    assertTrue("等待 caller 读取探针预算", allowPromotion.await(2L, TimeUnit.SECONDS))
                    promoted.set(true)
                    assertTrue("接管后要重读预算，而非沿用旧 deadline", promotionRechecked.await(2L, TimeUnit.SECONDS))
                    42
                } finally {
                    workerExited.countDown()
                }
            }
        } finally {
            allowPromotion.countDown()
            promotionRechecked.countDown()
            assertTrue("测试不应留下等待接管的 worker", workerExited.await(1L, TimeUnit.SECONDS))
        }

        assertTrue("成功必须发生在 caller 重新观察到接管之后", sawPromotion.get())
        assertEquals("旧探针等待结束后仍应接纳用户接管的连接", 42, result)
        assertEquals("接管后的正常成功不能误关 socket", 0, abortCount.get())
    }

    @Test(timeout = 5_000L)
    fun `用户接管只取消探针预算：仍受普通 timeout 限制`() {
        val promoted = AtomicBoolean(false)
        val firstBudgetRead = AtomicBoolean(true)
        val allowPromotion = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val sawPromotion = AtomicBoolean(false)
        val abortCount = AtomicInteger(0)
        val startedAt = System.nanoTime()
        val result = try {
            BoundedConnect.run(
                timeoutMs = 500L,
                remainingBudgetMs = {
                    val budget = if (promoted.get()) null else 75L
                    if (budget == null) {
                        sawPromotion.set(true)
                    } else if (!firstBudgetRead.getAndSet(false)) {
                        allowPromotion.countDown()
                    }
                    budget
                },
                abort = {
                    abortCount.incrementAndGet()
                    allowPromotion.countDown()
                    releaseWorker.countDown()
                }
            ) {
                try {
                    assertTrue("等待 caller 读取探针预算", allowPromotion.await(2L, TimeUnit.SECONDS))
                    promoted.set(true)
                    assertTrue("普通上限到期必须 abort worker", releaseWorker.await(3L, TimeUnit.SECONDS))
                    "late"
                } finally {
                    workerExited.countDown()
                }
            }
        } finally {
            allowPromotion.countDown()
            releaseWorker.countDown()
            assertTrue("测试不应留下接管后的阻塞 worker", workerExited.await(1L, TimeUnit.SECONDS))
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L

        assertTrue("要先观察到接管，不能把旧探针超时当成普通上限", sawPromotion.get())
        assertNull("接管不能把普通连接 timeout 变成无限等待", result)
        assertEquals("普通超时仍须恰好 abort 一次", 1, abortCount.get())
        assertTrue("500 ms 普通上限仍须有界；实测 ${elapsedMs}ms", elapsedMs < 1_500L)
    }

    @Test(timeout = 5_000L)
    fun `worker 完成时预算已耗尽：丢弃迟到成功并 abort 一次`() {
        val budgetMs = AtomicLong(3_000L)
        val firstBudgetRead = AtomicBoolean(true)
        val allowCompletion = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val checkedAfterCompletion = AtomicBoolean(false)
        val abortCount = AtomicInteger(0)
        val result = try {
            BoundedConnect.run(
                timeoutMs = 3_000L,
                remainingBudgetMs = {
                    val remaining = budgetMs.get()
                    if (completed.get()) checkedAfterCompletion.set(true)
                    if (!firstBudgetRead.getAndSet(false)) {
                        // Return a captured positive budget, then let the worker make
                        // it zero before finishing. This exercises the completion check
                        // without racing a precise sleep against the caller's deadline.
                        allowCompletion.countDown()
                    }
                    remaining
                },
                abort = {
                    abortCount.incrementAndGet()
                    allowCompletion.countDown()
                }
            ) {
                try {
                    assertTrue("等待 caller 捕获正预算", allowCompletion.await(2L, TimeUnit.SECONDS))
                    budgetMs.set(0L)
                    completed.set(true)
                    "late-success"
                } finally {
                    workerExited.countDown()
                }
            }
        } finally {
            allowCompletion.countDown()
            assertTrue("测试不应留下迟到 worker", workerExited.await(1L, TimeUnit.SECONDS))
        }

        assertTrue("worker 的成功确实已经完成", completed.get())
        assertTrue("不能只检查启动/等待预算，还要检查完成时的预算", checkedAfterCompletion.get())
        assertNull("预算为零的迟到成功不能被调用方拿去握手", result)
        assertEquals("丢弃迟到 socket 时仍须恰好 abort 一次", 1, abortCount.get())
    }
}
