package me.hyperpods.bridge.head.voice

import org.junit.Assert.*
import org.junit.Test

class HeadVoiceRequestGateTest {
    private fun gate() = HeadVoiceRequestGate().apply { connect("link") }

    @Test fun cancelBeforeMainQueueDrainsPreventsNativeStart() {
        val gate = gate()
        val queued = gate.offer("link", "announcement", 1)!!
        assertSame(queued, gate.cancel("link", "announcement", 1))
        assertFalse(gate.matches(queued))
        assertNull(gate.offer("link", "announcement", 1))
    }

    @Test fun cancelCanArriveBeforeStartAndStillLeavesATombstone() {
        val gate = gate()
        assertNull(gate.cancel("link", "old", 8))
        assertNull(gate.offer("link", "old", 8))
        assertNotNull(gate.offer("link", "next", 9))
    }

    @Test fun oldCancelAndOutOfOrderStartCannotInvalidateTheNewRequest() {
        val gate = gate()
        val first = gate.offer("link", "same", 1)!!
        val next = gate.offer("link", "same", 2)!!
        assertNull(gate.cancel("link", "same", 1))
        assertNull(gate.offer("link", "late", 1))
        assertFalse(gate.matches(first))
        assertTrue(gate.matches(next))
    }

    @Test fun externalAssistantRevokesPendingAndActiveRequests() {
        val gate = gate()
        val queued = gate.offer("link", "readback", 1)!!
        assertSame(queued, gate.revoke())
        assertFalse(gate.matches(queued))
        assertNull(gate.offer("link", "readback", 1))
    }

    @Test fun reconnectDoesNotReuseNativeIdentityOrAcceptOldConnectionCommands() {
        val gate = gate()
        val old = gate.offer("link", "head-1", 1)!!
        gate.connect("new-link")
        val next = gate.offer("new-link", "head-1", 1)!!
        assertNotEquals(old.nativeId, next.nativeId)
        assertNull(gate.cancel("link", "head-1", 1))
        assertNull(gate.offer("link", "head-2", 2))
        assertNull(gate.disconnect("link"))
        assertFalse(gate.matches(old))
        assertTrue(gate.matches(next))
    }

    @Test fun disconnectedQueueCannotStartEvenWithTheOldToken() {
        val gate = gate()
        val old = gate.offer("link", "dictation", 1)!!
        assertSame(old, gate.disconnect("link"))
        assertFalse(gate.matches(old))
        assertNull(gate.offer("link", "dictation", 2))
    }

    @Test fun higherRevokeThroughCancelsAnOlderSessionAndTombstonesDelayedIngress() {
        val gate = gate()
        val older = gate.offer("link", "older", 4)!!
        assertSame(older, gate.cancel("link", "latest", 8))
        assertFalse(gate.matches(older))
        assertNull(gate.offer("link", "late", 8))
        val newer = gate.offer("link", "fresh", 9)!!
        assertNull(gate.cancel("link", "old-watermark", 8))
        assertTrue(gate.matches(newer))
    }

    @Test fun oldTokenCannotRaiseTheNewConnectionsRevokeWatermark() {
        val gate = gate()
        gate.connect("fresh")
        val active = gate.offer("fresh", "current", 1)!!
        assertNull(gate.cancel("link", "old", Long.MAX_VALUE))
        assertTrue(gate.matches(active))
        assertNotNull(gate.offer("fresh", "next", 2))
    }
}
