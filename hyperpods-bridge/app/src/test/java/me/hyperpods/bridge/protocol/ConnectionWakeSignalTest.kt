package me.hyperpods.bridge.protocol

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionWakeSignalTest {
    @Test fun anEventBetweenObservationAndWaitIsRetained() {
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        val beforeReadingDevice = wake.checkpoint(1L)!!
        assertTrue(wake.signal(1L))
        assertEquals(ConnectionWakeSignal.Result.CHANGED, wake.awaitChange(beforeReadingDevice, 0L))
    }

    @Test fun anObservedEventIsConsumedWithoutSpinningTheNextWait() {
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        val first = wake.checkpoint(1L)!!
        wake.signal(1L)
        assertEquals(ConnectionWakeSignal.Result.CHANGED, wake.awaitChange(first, 0L))
        assertEquals(ConnectionWakeSignal.Result.TIMEOUT, wake.awaitChange(wake.checkpoint(1L)!!, 0L))
    }

    @Test fun aMissingEventStillReachesTheBoundedFallback() {
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        assertEquals(ConnectionWakeSignal.Result.TIMEOUT, wake.awaitChange(wake.checkpoint(1L)!!, 5L))
    }

    @Test fun duplicatePlatformStormHasOneWakeAndARealEdgeHasAnother() {
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        val first = wake.checkpoint(1L)!!
        assertTrue(wake.signalChanged(1L, "acl", "selected:true"))
        val edge = wake.checkpoint(1L)!!
        repeat(10_000) { assertFalse(wake.signalChanged(1L, "acl", "selected:true")) }
        assertEquals(edge, wake.checkpoint(1L))
        assertEquals(ConnectionWakeSignal.Result.CHANGED, wake.awaitChange(first, 0L))
        assertEquals(ConnectionWakeSignal.Result.TIMEOUT, wake.awaitChange(edge, 0L))
        assertTrue(wake.signalChanged(1L, "acl", "selected:false"))
        assertTrue(wake.signalChanged(1L, "acl", "selected:true"))
        assertNotEquals(edge, wake.checkpoint(1L))
    }

    @Test fun stoppingReleasesTheWaitingWorkerWithoutStartingAReplacement() {
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        val checkpoint = wake.checkpoint(1L)!!
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicReference<ConnectionWakeSignal.Result>()
        val worker = Thread {
            try {
                entered.countDown()
                result.set(wake.awaitChange(checkpoint, 30_000L))
            } finally { finished.countDown() }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(2L, TimeUnit.SECONDS))
            wake.stop(1L)
            assertTrue("stop must release the long idle wait", finished.await(2L, TimeUnit.SECONDS))
            assertEquals(ConnectionWakeSignal.Result.STOPPED, result.get())
            assertNull(wake.checkpoint(1L))
            assertFalse(wake.signal(1L))
        } finally { worker.interrupt() }
    }

    @Test fun restartRejectsOldObserversAndOldStops() {
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        val old = wake.checkpoint(1L)!!
        wake.stop(1L)
        wake.start(2L)
        val current = wake.checkpoint(2L)!!
        assertFalse(wake.signal(1L))
        assertFalse(wake.signalChanged(1L, "playback", true))
        wake.stop(1L)
        assertEquals(ConnectionWakeSignal.Result.STOPPED, wake.awaitChange(old, 0L))
        assertEquals(ConnectionWakeSignal.Result.TIMEOUT, wake.awaitChange(current, 0L))
        assertTrue(wake.signalChanged(2L, "playback", true))
    }

    @Test fun platformHintsDoNotAuthorizeACancelledConnection() {
        val policy = ControlConnectionPolicy()
        policy.observeSystemLink(true, 1_000L)
        policy.cancel(LinkDropReason.YIELDED)
        val wake = ConnectionWakeSignal()
        wake.start(1L)
        wake.signalChanged(1L, "acl", true)
        policy.observeSystemLink(true, 2_000L)
        assertTrue(policy.isCancelled())
        assertFalse(policy.canOpen(true, false, 2_000L))
    }

    @Test fun fastRetriesAndProbeExpiryKeepTheirExistingDeadline() {
        val retry = ConnectRetryPolicy()
        val fastRetry = retry.nextDelay(attempted = true, connectedNow = false, attemptMs = 5_100L)
        assertEquals(250L, fastRetry)
        assertEquals(fastRetry, ConnectionWaitPolicy.nextWaitMs(fastRetry, false, null))
        assertEquals(2_500L, ConnectionWaitPolicy.nextWaitMs(2_500L, false, null))
        assertEquals(4_000L, ConnectionWaitPolicy.nextWaitMs(4_000L, false, null))
        assertEquals(17L, ConnectionWaitPolicy.nextWaitMs(120_000L, false, 17L))
        assertEquals(0L, ConnectionWaitPolicy.nextWaitMs(120_000L, false, 0L))
        assertEquals(8_000L, ConnectionWaitPolicy.nextWaitMs(8_000L, true, null))
    }

    @Test fun offlineIdleScheduleHasThirtyTimesFewerTimedObservations() {
        // This counts scheduled loop checkpoints, not Android wakeups or battery consumption.
        val eightHours = 8L * 60L * 60L * 1_000L
        var remaining = eightHours
        var checkpoints = 0
        while (remaining > 0L) {
            remaining -= ConnectionWaitPolicy.nextWaitMs(remaining, false, null)
            checkpoints++
        }
        assertEquals(960, checkpoints)
        assertEquals(28_800L, eightHours / 1_000L)
        assertEquals(4L, 120_000L / ConnectionWaitPolicy.IDLE_FALLBACK_MS)
    }
}
