package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class PageScrollStateTest {
    @Test fun captureKeepsTheLatestPagePosition() {
        val state = PageScrollState(40)
        state.capture(500)
        assertEquals(500, state.beginRestore().y)
    }

    @Test fun savingBeforeFirstLayoutRetainsThePendingPosition() {
        val state = PageScrollState(500)
        state.beginRestore()
        state.capture(0)
        assertEquals(500, state.y)
        assertEquals(500, state.beginRestore().y)
    }

    @Test fun completionRecordsThePositionClampedByTheNewViewport() {
        val state = PageScrollState(500)
        val restore = state.beginRestore()
        assertTrue(state.complete(restore, 300))
        assertEquals(300, state.y)
        state.capture(250)
        assertEquals(250, state.y)
    }

    @Test fun anOldViewCannotCompleteANewerRestoration() {
        val state = PageScrollState(500)
        val old = state.beginRestore()
        val current = state.beginRestore()
        assertFalse(state.isCurrent(old))
        assertFalse(state.complete(old, 0))
        state.capture(0)
        assertEquals(500, state.y)
        assertTrue(state.complete(current, 500))
    }

    @Test fun duplicateCompletionCannotOverwriteUserScrolling() {
        val state = PageScrollState(500)
        val restore = state.beginRestore()
        state.complete(restore, 500)
        state.capture(700)
        assertFalse(state.complete(restore, 500))
        assertEquals(700, state.y)
    }

    @Test fun positionsRemainNonnegative() {
        val state = PageScrollState(-10)
        assertEquals(0, state.y)
        state.capture(-20)
        assertEquals(0, state.y)
        state.complete(state.beginRestore(), -30)
        assertEquals(0, state.y)
    }
}
