package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

/** Exercises the production ordering helpers; no Android boundary or copied policy. */
class RuntimeObservationOrderTest {
    @Test fun anObservationMustBePositiveAndStrictlyNewer() {
        val order = RuntimeObservationOrder()
        assertFalse(order.accept(0))
        assertFalse(order.accept(-1))
        assertTrue(order.accept(2))
        assertFalse(order.accept(2))
        assertFalse(order.accept(1))
        assertTrue(order.accept(4))
        assertFalse(order.accept(3))
        assertTrue(order.accept(5))
    }

    @Test fun eachNewWatchStartsItsOwnObservationSequence() {
        val old = RuntimeObservationOrder()
        assertTrue(old.accept(100))
        val replacement = RuntimeObservationOrder()
        assertTrue(replacement.accept(1))
        assertFalse(old.accept(1))
    }
}
