package me.hyperpods.bridge.ui

import me.hyperpods.bridge.ListeningModePresentation
import org.junit.Assert.*
import org.junit.Test

class ModeRequestFeedbackTest {
    @Test fun openingPageDoesNotShowAPreviousFailure() {
        val feedback = ModeRequestFeedback()
        feedback.observe(true, 2, ListeningModePresentation.UNCONFIRMED_STATUS)
        assertNull(feedback.takeFailure())
    }

    @Test fun acceptedRequestReportsAsynchronousFailureOnlyOnce() {
        val feedback = ModeRequestFeedback()
        feedback.requested(3, true)
        repeat(3) { feedback.observe(true, 2, ListeningModePresentation.SEND_FAILED_STATUS) }
        assertEquals(ModeRequestFeedback.Failure.SEND_FAILED, feedback.takeFailure())
        feedback.observe(true, 2, ListeningModePresentation.SEND_FAILED_STATUS)
        assertNull(feedback.takeFailure())
    }

    @Test fun provisionalTargetDoesNotHideALaterTimeout() {
        val feedback = ModeRequestFeedback()
        feedback.requested(3, true)
        feedback.observe(true, 3, "Changing noise mode: 3")
        feedback.observe(true, 2, ListeningModePresentation.UNCONFIRMED_STATUS)
        assertEquals(ModeRequestFeedback.Failure.UNCONFIRMED, feedback.takeFailure())
    }

    @Test fun confirmedRequestDoesNotClaimAnExternalFailureOrModeChange() {
        val feedback = ModeRequestFeedback()
        feedback.requested(3, true)
        feedback.observe(true, 3, "模式已同步：自适应")
        feedback.observe(true, 2, ListeningModePresentation.UNCONFIRMED_STATUS)
        assertNull(feedback.takeFailure())
    }

    @Test fun immediateErrorIsNotReportedTwice() {
        val feedback = ModeRequestFeedback()
        feedback.requested(3, false)
        feedback.observe(true, 2, ListeningModePresentation.SEND_FAILED_STATUS)
        assertNull(feedback.takeFailure())
    }

    @Test fun newerRequestReplacesOldFeedback() {
        val feedback = ModeRequestFeedback()
        feedback.requested(3, true)
        feedback.observe(true, 2, ListeningModePresentation.UNCONFIRMED_STATUS)
        feedback.requested(1, true)
        assertNull(feedback.takeFailure())
        feedback.observe(true, 1, "Changing noise mode: 1")
        feedback.observe(true, 2, ListeningModePresentation.SEND_FAILED_STATUS)
        assertEquals(ModeRequestFeedback.Failure.SEND_FAILED, feedback.takeFailure())
    }

    @Test fun backgroundOrDisconnectDropsPreviousRequest() {
        for (disconnect in listOf(true, false)) {
            val feedback = ModeRequestFeedback()
            feedback.requested(3, true)
            if (disconnect) feedback.observe(false, -1, null) else feedback.clear()
            feedback.observe(true, 2, ListeningModePresentation.UNCONFIRMED_STATUS)
            assertNull(feedback.takeFailure())
        }
    }
}
