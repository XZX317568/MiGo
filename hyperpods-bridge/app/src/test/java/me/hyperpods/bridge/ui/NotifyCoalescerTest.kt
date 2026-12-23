package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A burst of state notifications must cost one fan-out, not one per notification — every fan-out
 * makes each attached row re-read the service over Binder.
 */
class NotifyCoalescerTest {

    @Test
    fun theFirstRequestSchedulesTheFanOut() {
        assertTrue(NotifyCoalescer().request())
    }

    @Test
    fun aSecondRequestInsideTheWindowIsDropped() {
        val coalescer = NotifyCoalescer()
        assertTrue(coalescer.request())
        assertFalse(coalescer.request())
    }

    @Test
    fun aRequestAfterTheWindowIsAcceptedAgain() {
        val coalescer = NotifyCoalescer()
        assertTrue(coalescer.request())
        // Time passing does not execute a queued callback. The queue replay covers overdue work.
        assertFalse(coalescer.request())
        coalescer.fired()
        assertTrue(coalescer.request())
    }

    @Test
    fun afterTheFanOutRanTheNextBurstIsAccepted() {
        val coalescer = NotifyCoalescer()
        assertTrue(coalescer.request())
        coalescer.fired()
        assertTrue(coalescer.request())
        assertFalse(coalescer.request())
    }

    @Test
    fun anImmediateRequestPromotesDelayedWorkOnlyOnce() {
        val coalescer = NotifyCoalescer()
        assertTrue(coalescer.request())
        assertTrue(coalescer.request(immediate = true))
        assertFalse(coalescer.request(immediate = true))
        assertFalse(coalescer.request())
        coalescer.fired()
        assertTrue(coalescer.request())
    }
}
