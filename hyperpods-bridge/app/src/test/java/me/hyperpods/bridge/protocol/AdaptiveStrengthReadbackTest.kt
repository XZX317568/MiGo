package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class AdaptiveStrengthReadbackTest {
    @Test fun noObservationIsNotTheDefaultOrLastSubmittedValue() {
        val report = AdaptiveStrengthReadbackTracker().snapshot(7)
        assertEquals(7L, report.sessionId)
        assertEquals(-1, report.strength)
        assertEquals(0L, report.observedAtMs)
    }

    /** 2026-10-15：raw 与界面值同向（0 = 最多环境声，100 = 更强降噪），不再取反。 */
    @Test fun physicalReadbackUsesTheSameScaleAsTheUiIncludingBothEnds() {
        val tracker = AdaptiveStrengthReadbackTracker()
        for (raw in listOf(0, 30, 50, 100)) {
            val report = tracker.record(7, raw, 1000L + raw)
            assertEquals(raw, report.strength)
            assertEquals(raw, report.rawValue)
            assertEquals(1000L + raw, report.observedAtMs)
        }
    }

    @Test fun equalValueIsStillAFreshObservation() {
        val tracker = AdaptiveStrengthReadbackTracker()
        val first = tracker.record(7, 50, 1000)
        val second = tracker.record(7, 50, 2000)
        assertEquals(first.sequence + 1, second.sequence)
        assertEquals(2000L, second.observedAtMs)
    }

    @Test fun reconnectCannotConfirmWithThePreviousSession() {
        val tracker = AdaptiveStrengthReadbackTracker()
        val previous = tracker.record(7, 30, 1000)
        val current = tracker.snapshot(8)
        assertEquals(-1, current.strength)
        assertEquals(previous.sequence, current.sequence)
        assertEquals(8L, current.sessionId)
        assertEquals(50, tracker.record(8, 50, 2000).strength)
    }

    @Test fun malformedValuesDoNotReplaceTheLastReport() {
        val tracker = AdaptiveStrengthReadbackTracker()
        val valid = tracker.record(7, 50, 1000)
        for (raw in listOf(-1, 101, 255)) {
            assertTrue(runCatching { tracker.record(7, raw, 2000) }.isFailure)
            assertEquals(valid, tracker.snapshot(7))
        }
    }

    @Test fun choiceReadbackDecodesOnlySupportedWireValues() {
        for (choice in ChoiceFeature.entries) {
            choice.values.forEachIndexed { index, raw ->
                assertEquals(index, choice.indexOfRaw(raw))
            }
            assertNull(choice.indexOfRaw(-1))
            assertNull(choice.indexOfRaw(255))
        }
        // Crown order is deliberately 0x02, 0x01 rather than its numeric index.
        assertEquals(0, ChoiceFeature.CROWN_ROTATION.indexOfRaw(2))
        assertEquals(1, ChoiceFeature.CROWN_ROTATION.indexOfRaw(1))
    }
}
