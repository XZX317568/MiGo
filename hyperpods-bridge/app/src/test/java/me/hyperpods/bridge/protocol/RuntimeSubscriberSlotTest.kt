package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class RuntimeSubscriberSlotTest {
    @Test fun aNewWatchReplacesTheOnlyReceiverAndStartsItsSequence() {
        val slot = RuntimeSubscriberSlot<Any>()
        val oldReceiver = Any()
        val nextReceiver = Any()
        assertTrue(slot.subscribe("old", 10, oldReceiver))
        assertEquals(1L, slot.nextSequence())
        assertEquals(2L, slot.nextSequence())
        assertTrue(slot.subscribe("next", 20, nextReceiver))
        assertEquals("next", slot.current?.token)
        assertEquals(20L, slot.current!!.registeredAt)
        assertSame(nextReceiver, slot.current?.receiver)
        assertEquals(1L, slot.nextSequence())
    }

    @Test fun retryingTheSameWatchKeepsItsSequenceAndUpdatesTheReceiver() {
        val slot = RuntimeSubscriberSlot<Any>()
        val replacementReceiver = Any()
        assertTrue(slot.subscribe("watch", 10, Any()))
        assertEquals(1L, slot.nextSequence())
        assertEquals(2L, slot.nextSequence())
        assertTrue(slot.subscribe("watch", 20, replacementReceiver))
        assertSame(replacementReceiver, slot.current?.receiver)
        assertEquals(3L, slot.nextSequence())
        assertFalse(slot.subscribe("watch", 20, Any()))
        assertEquals(4L, slot.nextSequence())
    }

    @Test fun delayedSubscribeCannotReplaceANewerWatch() {
        val slot = RuntimeSubscriberSlot<Any>()
        val current = Any()
        assertTrue(slot.subscribe("current", 30, current))
        assertFalse(slot.subscribe("old", 10, Any()))
        assertFalse(slot.subscribe("old", 30, Any()))
        assertSame(current, slot.current?.receiver)
        assertEquals(1L, slot.nextSequence())
    }

    @Test fun delayedUnsubscribeCannotCancelANewerSubscription() {
        val slot = RuntimeSubscriberSlot<Any>()
        val current = Any()
        assertTrue(slot.subscribe("watch", 10, Any()))
        assertTrue(slot.subscribe("watch", 30, current))
        slot.unsubscribe("watch", 20)
        slot.unsubscribe("watch", 30)
        assertSame(current, slot.current?.receiver)
        slot.unsubscribe("watch", 40)
        assertNull(slot.current)
    }

    @Test fun closingAnOlderWatchCannotRemoveItsReplacement() {
        val slot = RuntimeSubscriberSlot<Any>()
        val replacement = Any()
        assertTrue(slot.subscribe("old", 10, Any()))
        assertTrue(slot.subscribe("new", 20, replacement))
        slot.unsubscribe("old", 30)
        assertEquals("new", slot.current?.token)
        assertSame(replacement, slot.current?.receiver)
        assertTrue(slot.subscribe("new", 40, replacement))
        assertSame(replacement, slot.current?.receiver)
    }

    @Test fun cancellationArrivingBeforeSubscribePreventsResurrection() {
        val slot = RuntimeSubscriberSlot<Any>()
        slot.unsubscribe("cancelled", 20)
        assertFalse(slot.subscribe("cancelled", 10, Any()))
        assertFalse(slot.subscribe("cancelled", 20, Any()))
        assertNull(slot.current)
        assertTrue(slot.subscribe("fresh", 30, Any()))
        assertEquals("fresh", slot.current?.token)
        assertEquals(1L, slot.nextSequence())
    }

    @Test fun anInvalidSubscribeDoesNotConsumeTheOrderingWatermark() {
        val slot = RuntimeSubscriberSlot<Any>()
        assertFalse(slot.subscribe(" ", 100, Any()))
        assertFalse(slot.subscribe("watch", -1, Any()))
        assertTrue(slot.subscribe("watch", 10, Any()))
        assertEquals("watch", slot.current?.token)
    }
}
