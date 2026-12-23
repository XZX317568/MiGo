package me.hyperpods.bridge

import org.junit.Assert.*
import org.junit.Test

class ListeningModePresentationTest {
    @Test fun adaptiveSelectionAndInlineControlShareThePendingMode() {
        assertEquals(NoiseMode.ADAPTIVE, ListeningModePresentation.display(true, 2, 3, 100, 101))
    }
    @Test fun deadlineRestoresReadbackWithoutAnotherPacket() {
        assertEquals(2, ListeningModePresentation.display(true, 2, 3, 100, 100 + ListeningModePresentation.GRACE_MS))
    }
    @Test fun disconnectedAndUnknownRemainNeutral() {
        assertNull(ListeningModePresentation.display(false, 2, 3, 100, 101))
        assertNull(ListeningModePresentation.display(true, -1, null, 0, 100))
    }
    @Test fun invalidAndFuturePendingSelectionsAreIgnored() {
        assertEquals(2, ListeningModePresentation.display(true, 2, 4, 100, 101))
        assertEquals(2, ListeningModePresentation.display(true, 2, 3, 100, 99))
    }
    @Test fun lastExplicitTapWinsInsideItsOwnWindow() {
        assertEquals(1, ListeningModePresentation.display(true, 3, 1, 200, 300))
    }
    @Test fun terminalStatusIsSharedWithoutTreatingSentAsConfirmation() {
        assertTrue(ListeningModePresentation.requestFailed(ListeningModePresentation.SEND_FAILED_STATUS))
        assertTrue(ListeningModePresentation.requestFailed(ListeningModePresentation.UNCONFIRMED_STATUS))
        assertFalse(ListeningModePresentation.requestFailed("Set mode=4 (sent)"))
        assertFalse(ListeningModePresentation.requestFailed("Changing noise mode: 3"))
        assertFalse(ListeningModePresentation.requestFailed(null))
    }
}
