package me.hyperpods.bridge.head.voice

import org.junit.Assert.*
import org.junit.Test

class HeadAsrLifecycleTest {
    @Test fun cancelledCaptureRejectsLateFinal() {
        val state = HeadAsrLifecycle("old")
        assertTrue(state.cancel())
        assertFalse(state.finish("old", true))
        assertFalse(state.endCapture())
    }
    @Test fun stopCaptureDoesNotDiscardPendingFinal() {
        val state = HeadAsrLifecycle("reply")
        assertTrue(state.endCapture())
        assertFalse(state.endCapture())
        assertFalse(state.capturing())
        assertTrue(state.live())
        assertTrue(state.finish("reply", true))
        assertFalse(state.finish("reply", true))
    }
    @Test fun foreignAndPartialResultsCannotFinish() {
        val state = HeadAsrLifecycle("reply")
        assertFalse(state.finish("other", true))
        assertFalse(state.finish("reply", false))
        assertTrue(state.capturing())
        assertTrue(state.finish("reply", true))
    }
    @Test fun oldFinalCannotAffectReplacement() {
        val old = HeadAsrLifecycle("old")
        val next = HeadAsrLifecycle("next")
        old.cancel()
        assertFalse(next.finish("old", true))
        assertTrue(next.finish("next", true))
    }
}
