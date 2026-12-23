package me.hyperpods.bridge.head.voice

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Exercise the production executors, rather than pinning a queue type or source spelling. */
class HeadVoiceCancellationReliabilityTest {
    @Test fun retiringConnectionStillDeliversCompensatingCancelAfterLateRequestReturns() {
        val lane = HeadVoiceWorkBudget().acquire()!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            assertTrue(lane.request {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                // Production start() performs this compensation before leaving its worker.
                if (lane.cancelThrough(1) { cancelled.countDown() }) finished.countDown()
            })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            lane.close()
            assertFalse(lane.request { fail("retired connection accepted new start") })
            release.countDown()
            assertTrue(finished.await(1, TimeUnit.SECONDS))
            assertTrue(cancelled.await(1, TimeUnit.SECONDS))
        } finally { release.countDown(); lane.close() }
    }
}
