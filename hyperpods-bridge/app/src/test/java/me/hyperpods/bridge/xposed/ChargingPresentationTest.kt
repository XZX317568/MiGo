package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.ChargingSignalFreshness
import org.junit.Assert.*
import org.junit.Test

class ChargingPresentationTest {
    private val owner = DeviceSupportRegistry.Lease("00:11:22:33:44:55", "A3049", 1, 7)
    private fun ChargingPresentation.read(sequence: Long = 1, readingAt: Long = 1_000,
        now: Long = readingAt, left: Boolean = true, fresh: Boolean = true, sent: Long? = null) =
        accept(owner, sequence, readingAt, fresh, left, false, false, now, sent)

    @Test fun cachedPollsCannotRenewTheThirtyFiveSecondWindow() {
        val state = ChargingPresentation()
        assertTrue(state.read())
        assertFalse(state.read(now = 31_000))
        assertEquals(5_001L, state.remainingMs(31_000))
        assertEquals(0L, state.remainingMs(36_001))
        assertFalse(state.read(now = 36_001))
        assertTrue(state.read(sequence = 2, readingAt = 36_001))
        assertTrue(state.left)
    }

    @Test fun thirtySecondPublicationsRenewOnlyTheSignalClock() {
        val state = ChargingPresentation()
        assertTrue(state.read())
        for (sent in listOf(31_000L, 61_000L, 91_000L)) {
            assertTrue(state.read(now = sent, sent = sent))
            assertEquals(sent, state.at)
            assertEquals(ChargingSignalFreshness.MAX_AGE_MS + 1, state.remainingMs(sent))
        }
        assertFalse(state.read(now = 91_001, sent = 91_000))
        assertEquals(0L, state.remainingMs(126_001))
    }

    @Test fun aKeepaliveCannotOutliveTheOriginalBatteryReading() {
        val state = ChargingPresentation()
        val deadline = 1_000 + BatteryFreshness.STALE_AFTER_MS
        assertTrue(state.read())
        assertTrue(state.read(now = deadline, sent = deadline))
        assertEquals(1L, state.remainingMs(deadline))
        assertEquals(0L, state.remainingMs(deadline + 1))
        assertTrue(state.read(now = deadline + 1, sent = deadline + 1))
        assertFalse(state.left)
        assertEquals(0L, state.at)
    }

    @Test fun missingFutureAndExpiredPublicationStampsNeverPoisonTheAcceptedState() {
        val state = ChargingPresentation()
        assertTrue(state.read())
        for (stamp in listOf(0L, 1_002L, 1L)) {
            assertFalse(state.read(sequence = 99, readingAt = 1_001, now = 40_000, sent = stamp))
        }
        assertFalse(state.read(sequence = 99, readingAt = 1_001, now = 1_001, sent = 1_002))
        assertFalse(state.read(sequence = 99, readingAt = 0, now = 1_001))
        assertFalse(state.read(sequence = 99, readingAt = 1_002, now = 1_001))
        assertEquals(1_000L, state.at)
        assertTrue(state.read(sequence = 2, readingAt = 1_001))
        assertEquals(1_001L, state.at)
    }

    @Test fun sameMillisecondFalseObservationIsAcceptedByItsNewSequence() {
        val state = ChargingPresentation()
        assertTrue(state.read(sent = 1_000))
        assertTrue(state.read(sequence = 2, left = false, sent = 1_000))
        assertFalse(state.left)
        assertFalse(state.read(sequence = 1, sent = 1_000))
        assertFalse(state.left)
    }

    @Test fun neitherSequenceNorReadingClockMayRegressEvenWithANewerPublication() {
        val state = ChargingPresentation()
        assertTrue(state.read(sequence = 4, readingAt = 2_000))
        assertFalse(state.read(sequence = 3, readingAt = 2_001, sent = 2_001))
        assertFalse(state.read(sequence = 5, readingAt = 1_999, now = 2_001, sent = 2_001))
        assertEquals(2_000L, state.at)
        assertTrue(state.left)
    }

    @Test fun withdrawalRejectsCachedReadingAndPublicationButAllowsNewEvidence() {
        val state = ChargingPresentation()
        assertTrue(state.read(sent = 1_000))
        state.withdraw(1_001)
        assertFalse(state.read(now = 1_001))
        assertFalse(state.read(now = 1_001, sent = 1_001))
        assertFalse(state.left)
        assertTrue(state.read(sequence = 2, readingAt = 1_001, now = 1_001))
        assertTrue(state.left)
        state.withdraw(1_002)
        assertTrue(state.read(sequence = 2, readingAt = 1_001, now = 1_003, sent = 1_003))
        assertTrue(state.left)
    }

    @Test fun resetAndNewSessionDoNotInheritObservationFences() {
        val state = ChargingPresentation()
        assertTrue(state.read(sequence = 100))
        state.withdraw(2_000)
        assertTrue(state.accept(owner.copy(session = 8), 1, 2_000, true,
            false, true, false, 2_000))
        assertFalse(state.left)
        assertTrue(state.right)
        state.reset()
        assertEquals(0L, state.remainingMs(2_000))
        assertTrue(state.read())
    }
}
