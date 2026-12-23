package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeScrollPositionTest {
    @Test fun firstEntryStartsAtTop() = assertEquals(0, NativeScrollPosition.restore(0, null, 331))
    @Test fun coordinateInsetPreservesVisibleContent() =
        assertEquals(783, NativeScrollPosition.restore(452, 0, 331))
    @Test fun stableInsetKeepsSavedScroll() =
        assertEquals(1272, NativeScrollPosition.restore(1272, 0, 0))
    @Test fun smallerInsetClampsToStart() =
        assertEquals(0, NativeScrollPosition.restore(12, 331, 0))

    @Test fun unownedPageResetsPastTheTitleBar() =
        assertEquals(true, NativeScrollPosition.correctionAllowed(
            drift = 900, barHeight = 331, userOwnedPosition = false, force = false, userTouched = false
        ))

    @Test fun touchStopsCorrection() =
        assertEquals(false, NativeScrollPosition.correctionAllowed(
            drift = 900, barHeight = 331, userOwnedPosition = false, force = true, userTouched = true
        ))

    @Test fun ownedPageDoesNotJumpOutsideTheForceWindow() =
        assertEquals(false, NativeScrollPosition.correctionAllowed(
            drift = 900, barHeight = 331, userOwnedPosition = true, force = false, userTouched = false
        ))

    @Test fun ownedPageAcceptsATitleBarDrift() =
        assertEquals(true, NativeScrollPosition.correctionAllowed(
            drift = 200, barHeight = 331, userOwnedPosition = true, force = false, userTouched = false
        ))

    @Test fun homeAlwaysKeepsItsScroll() =
        assertEquals(true, NativeScrollPosition.shouldPersistScroll(isHome = true, userScrolled = false))

    @Test fun directoryPageKeepsScrollOnlyAfterAGesture() {
        assertEquals(false, NativeScrollPosition.shouldPersistScroll(isHome = false, userScrolled = false))
        assertEquals(true, NativeScrollPosition.shouldPersistScroll(isHome = false, userScrolled = true))
    }
}
