package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class ListeningModeReadbackTest {
    @Test fun identicalPacketsStillAdvanceThePhysicalSequence() {
        val tracker = ListeningModeReadbackTracker()
        val first = tracker.record(3, 4, 100)
        val second = tracker.record(3, 4, 140)
        assertEquals(3, second.mode)
        assertEquals(4, second.rawValue)
        assertEquals(140L, second.observedAtMs)
        assertEquals(first.sequence + 1, second.sequence)
        assertTrue(second.isNewerThan(first))
    }

    @Test fun newSessionMasksPreviousStateWithoutReusingItsSequence() {
        val tracker = ListeningModeReadbackTracker()
        val previous = tracker.record(1, 3, 10)
        val reconnected = tracker.snapshot(2)
        assertEquals(-1, reconnected.mode)
        assertEquals(-1, reconnected.rawValue)
        assertEquals(0L, reconnected.observedAtMs)
        val next = tracker.record(2, 4, 100)
        assertTrue(next.isNewerThan(reconnected))
        assertFalse(next.isNewerThan(previous))
    }

    @Test fun snapshotsAndInvalidPacketsCannotManufactureAReadback() {
        val tracker = ListeningModeReadbackTracker()
        val initial = tracker.snapshot(1)
        repeat(20) { assertEquals(initial, tracker.snapshot(1)) }
        assertTrue(runCatching { tracker.record(1, 0, 10) }.isFailure)
        assertEquals(initial, tracker.snapshot(1))
    }
}
