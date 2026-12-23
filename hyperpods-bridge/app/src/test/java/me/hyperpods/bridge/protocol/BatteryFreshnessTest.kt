package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 复核 M1：四个面共用同一条电量新鲜度判据。 */
class BatteryFreshnessTest {

    private val now = 10_000_000L

    @Test fun aRecentReadingIsFresh() {
        assertTrue(BatteryFreshness.isFresh(now - 1_000L, now))
    }

    @Test fun anOldReadingIsNotFresh() {
        assertFalse(BatteryFreshness.isFresh(now - BatteryFreshness.STALE_AFTER_MS - 1L, now))
    }

    @Test fun aMissingReadingIsNeverFresh() {
        assertFalse(BatteryFreshness.isFresh(0L, now))
    }

    @Test fun clockSkewBeyondToleranceIsTreatedAsStale() {
        assertFalse(BatteryFreshness.isFresh(now + BatteryFreshness.CLOCK_TOLERANCE_MS + 1L, now))
        assertTrue(BatteryFreshness.isFresh(now + BatteryFreshness.CLOCK_TOLERANCE_MS, now))
    }
}