package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The desktop TTL is 10 minutes; this policy is the only thing that refills it. */
class BatteryRefreshPolicyTest {
    private val ttl = WidgetBatteryFreshness.TTL_MS
    private val minute = 60_000L

    private fun should(readingAgeMs: Long, gapMs: Long, misses: Int = 0): Boolean {
        val now = 10_000_000L
        val readingAt = if (readingAgeMs < 0L) 0L else now - readingAgeMs
        return BatteryRefreshPolicy.shouldRefresh(readingAt, now - gapMs, now, misses)
    }

    @Test fun anAdmissionScopedStartHasNotRequestedYet() {
        val now = 5_000L
        assertFalse(BatteryRefreshPolicy.shouldRefresh(now, 0L, now))
    }

    @Test fun aFreshReadingIsLeftAlone() {
        assertFalse("age 1 min, last request 6 min ago", should(1 * minute, 6 * minute))
        assertFalse("age 7 min is still ahead of the 8 min lead", should(7 * minute, 6 * minute))
    }

    @Test fun renewalStartsTwoMinutesBeforeTheDesktopTtl() {
        assertTrue("age 8 min renews", should(8 * minute, 5 * minute))
        assertTrue("age 9 min renews", should(9 * minute, 5 * minute))
        assertTrue("in the renewal band a 60 s retry is allowed", should(8 * minute, minute))
        assertFalse("but not faster than once a minute", should(8 * minute, 59_000L))
    }

    @Test fun aConnectedSessionWithNoReadingRetriesOnceAMinute() {
        assertFalse("59 s is too early", should(-1L, 59_000L))
        assertTrue("60 s retries", should(-1L, 60_000L))
    }

    @Test fun unansweredRequestsBackOffToFiveMinutes() {
        assertTrue("first misses retry at 60 s", should(-1L, 60_000L, misses = 2))
        assertFalse("after three misses the retry is bounded to 5 min", should(-1L, 60_000L, misses = 3))
        assertTrue(should(-1L, 5 * minute, misses = 3))
        assertFalse("an expired reading honours the same backoff", should(ttl + minute, 60_000L, misses = 3))
        assertTrue(should(ttl + minute, 5 * minute, misses = 3))
    }

    @Test fun anExpiredReadingRetriesAfterAMinuteEvenWithinTheFiveMinuteGap() {
        assertTrue(should(ttl, 60_000L))
        assertFalse(should(ttl, 1_000L))
    }

    @Test fun aFutureReadingIsNotEvidence() {
        val now = 10_000_000L
        assertFalse(BatteryRefreshPolicy.shouldRefresh(now + 1_000L, now - 5 * minute, now))
    }
}
