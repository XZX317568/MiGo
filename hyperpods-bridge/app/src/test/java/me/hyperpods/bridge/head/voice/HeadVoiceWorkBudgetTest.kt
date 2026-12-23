package me.hyperpods.bridge.head.voice

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test

class HeadVoiceWorkBudgetTest {
    @Test fun cancellationBurstsRetainOnlyTheHighestRevokeAndReleaseBudgetAfterDraining() {
        val budget = HeadVoiceWorkBudget(capacity = 3)
        val old = budget.acquire()!!
        val second = budget.acquire()!!
        val third = budget.acquire()!!
        assertNull(budget.acquire())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val latestDone = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Long>()
        try {
            assertTrue(old.cancelThrough(1) {
                delivered += 1L; entered.countDown(); release.await(5, TimeUnit.SECONDS)
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            for (generation in 2L..100L) assertTrue(old.cancelThrough(generation) {
                delivered += generation
                if (generation == 100L) latestDone.countDown()
            })
            assertTrue(old.cancelThrough(50) { delivered += 50L })
            val freshConnectionRequest = CountDownLatch(1)
            assertTrue(second.request { freshConnectionRequest.countDown() })
            assertTrue(freshConnectionRequest.await(2, TimeUnit.SECONDS))
            old.close()
            assertNull("in-flight cancel still owns its budget", budget.acquire())
            release.countDown()
            second.close(); third.close()
            assertTrue(latestDone.await(2, TimeUnit.SECONDS))
            await { old.terminated && second.terminated && third.terminated }
            assertEquals(listOf(1L, 100L), delivered)
            val recovered = budget.acquire()
            assertNotNull("drained retired lanes must not leak their permits", recovered)
            recovered!!.close()
        } finally {
            release.countDown(); old.close(); second.close(); third.close()
        }
    }

    @Test fun failedRevokeAllowsTheProducersSameGenerationCompensationWithoutAutomaticRetries() {
        val lane = HeadVoiceWorkBudget().acquire()!!
        val producer = lane.holdProducer()!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = CopyOnWriteArrayList<Long>()
        try {
            assertTrue(lane.cancelThrough(7) {
                attempts += 7L
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                error("first cancel never reached native")
            })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            lane.close()
            assertTrue(lane.cancelThrough(7) {
                attempts += 7L
                error("the bounded producer compensation also failed")
            })
            release.countDown()
            producer()
            await { lane.terminated }
            assertEquals("failure cannot consume the producer's compensation or create retries",
                listOf(7L, 7L), attempts.toList())
        } finally { release.countDown(); producer(); lane.close() }
    }

    @Test fun successfulHigherRevokeStillSupersedesFailedOlderAttemptsAndLateDuplicates() {
        val lane = HeadVoiceWorkBudget().acquire()!!
        val producer = lane.holdProducer()!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val higherDone = CountDownLatch(1)
        val attempts = CopyOnWriteArrayList<Long>()
        val unexpected = CopyOnWriteArrayList<String>()
        try {
            assertTrue(lane.cancelThrough(7) {
                attempts += 7L; entered.countDown(); release.await(2, TimeUnit.SECONDS)
                error("older cancel failed")
            })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertTrue(lane.cancelThrough(9) { attempts += 9L; higherDone.countDown() })
            assertTrue(lane.cancelThrough(7) { unexpected += "older compensation displaced the higher revoke" })
            release.countDown()
            assertTrue(higherDone.await(1, TimeUnit.SECONDS))
            assertTrue(lane.cancelThrough(7) { unexpected += "successful higher acknowledgement was lost" })
            assertTrue(lane.cancelThrough(9) { unexpected += "successful same-generation acknowledgement was retried" })
            lane.close(); producer()
            await { lane.terminated }
            assertEquals(listOf(7L, 9L), attempts.toList())
            assertTrue(unexpected.toString(), unexpected.isEmpty())
        } finally { release.countDown(); producer(); lane.close() }
    }

    @Test fun blockedReportKeepsTheNewestSessionsStartedAndTerminalInOrderWithBoundedPendingWork() {
        val lane = HeadVoiceWorkBudget().acquire()!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val terminal = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        try {
            assertTrue(lane.event(1, false) {
                reports += "1-start"; entered.countDown(); release.await(5, TimeUnit.SECONDS)
            })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            for (generation in 2L..100L) {
                assertTrue(lane.event(generation, false) { reports += "$generation-start" })
                assertTrue(lane.event(generation, true) {
                    reports += "$generation-end"
                    if (generation == 100L) terminal.countDown()
                })
            }
            assertTrue(lane.event(100, false) { reports += "100-late-start" })
            release.countDown()
            assertTrue(terminal.await(2, TimeUnit.SECONDS))
            lane.close()
            await { lane.terminated }
            assertEquals(listOf("1-start", "100-start", "100-end"), reports)
        } finally { release.countDown(); lane.close() }
    }

    @Test fun postedHandoffKeepsCompensationAvailableUntilItsProducerReleases() {
        val budget = HeadVoiceWorkBudget(capacity = 1)
        val lane = budget.acquire()!!
        val releaseProducer = lane.holdProducer()!!
        lane.close()
        assertNull(budget.acquire())
        val discarded = CountDownLatch(1)
        assertTrue(lane.cancelThrough(1) { discarded.countDown() })
        assertTrue(discarded.await(1, TimeUnit.SECONDS))
        assertNull(budget.acquire())
        releaseProducer(); releaseProducer() // release is exactly once
        await { lane.terminated }
        budget.acquire()!!.close()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition() && System.nanoTime() < deadline) Thread.yield()
        assertTrue(condition())
    }
}
