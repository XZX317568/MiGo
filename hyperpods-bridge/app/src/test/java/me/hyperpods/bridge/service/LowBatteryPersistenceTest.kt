package me.hyperpods.bridge.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 复核 L3：低电量去重必须跨进程重启保留，但不能无限期压掉新提醒。 */
class LowBatteryPersistenceTest {

    private val now = 1_700_000_000_000L

    @Test fun freshMemoryIsRestored() {
        assertEquals(setOf(0, 1), LowBatteryPersistence.shouldRestore(setOf(0, 1), now - 1_000L, now))
    }

    @Test fun expiredMemoryIsDropped() {
        assertTrue(
            LowBatteryPersistence.shouldRestore(setOf(0), now - LowBatteryPersistence.TTL_MS - 1L, now).isEmpty()
        )
    }

    @Test fun emptyOrMissingTimestampIsNotRestored() {
        assertTrue(LowBatteryPersistence.shouldRestore(emptySet(), now, now).isEmpty())
        assertTrue(LowBatteryPersistence.shouldRestore(setOf(1), 0L, now).isEmpty())
    }

    @Test fun clockSkewDoesNotInstantlyDropMemory() {
        assertEquals(setOf(1), LowBatteryPersistence.shouldRestore(setOf(1), now + 30_000L, now))
    }

    @Test fun legacyMemoryAtSixHoursRestoresAtTwentyPercent() {
        val stored = LowBatteryPersistence.decode("0")
        val restored = LowBatteryPersistence.shouldRestore(stored, now - 6L * 60 * 60 * 1000, now)
        assertEquals(mapOf(LowBatteryAlert.LEFT to 20),
            LowBatteryPersistence.decodeThresholds(null, restored))
    }

    @Test fun oneMinuteSkewKeepsOnlyTheNotifiedBudsTier() {
        val stored = LowBatteryPersistence.decode("1")
        val restored = LowBatteryPersistence.shouldRestore(stored, now + 60_000L, now)
        assertEquals(mapOf(LowBatteryAlert.RIGHT to 5),
            LowBatteryPersistence.decodeThresholds("0:10,1:5", restored))
    }

    @Test fun oneMillisecondBeyondClockToleranceDropsMemory() {
        assertEquals(emptySet<Int>(),
            LowBatteryPersistence.shouldRestore(setOf(0, 1), now + 60_001L, now))
    }

    @Test fun largeRollbackCannotCarryOverAnOldReminder() {
        assertEquals(emptySet<Int>(),
            LowBatteryPersistence.shouldRestore(setOf(LowBatteryAlert.RIGHT), now + 86_400_000L, now))
    }

    @Test fun encodeDecodeRoundTrips() {
        assertEquals(setOf(0, 1), LowBatteryPersistence.decode(LowBatteryPersistence.encode(setOf(1, 0))))
        assertTrue(LowBatteryPersistence.decode(null).isEmpty())
        assertTrue(LowBatteryPersistence.decode("x,,").isEmpty())
    }

    @Test fun thresholdsRoundTripAndLegacyMemoryStartsAtTwentyPercent() {
        val notified = setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT)
        val thresholds = mapOf(LowBatteryAlert.LEFT to 10, LowBatteryAlert.RIGHT to 5)
        assertEquals(thresholds, LowBatteryPersistence.decodeThresholds(
            LowBatteryPersistence.encodeThresholds(thresholds), notified))
        assertEquals(mapOf(LowBatteryAlert.LEFT to 20),
            LowBatteryPersistence.decodeThresholds(null, setOf(LowBatteryAlert.LEFT)))
        assertEquals(mapOf(LowBatteryAlert.LEFT to 20, LowBatteryAlert.RIGHT to 5),
            LowBatteryPersistence.decodeThresholds("0:99,1:5,bad", notified))
    }
}
