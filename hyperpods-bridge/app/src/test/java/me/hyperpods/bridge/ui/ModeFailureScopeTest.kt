package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.SharedModeOperation
import org.junit.Assert.*
import org.junit.Test

class ModeFailureScopeTest {
    private val snapshot = ControlUiSnapshot(7, 1, "02:11:22:33:44:55", true, 0)
    private fun failed(phase: String = "expired_no_new_report") =
        SharedModeOperation(2, "accepted-request", 1, phase, 7, snapshot.deviceAddress).append(snapshot)

    @Test fun oldFailureCannotBeDeliveredAfterNewerConfirmationOrAnotherSession() {
        val confirmed = SharedModeOperation(3, "replacement", 2, "confirmed", 7, snapshot.deviceAddress).append(snapshot)
        for (replacement in listOf(confirmed, snapshot.copy(sessionId = 8), snapshot.copy(connected = false))) {
            val feedback = ModeOperationFeedback()
            feedback.begin(snapshot, "accepted-request", 1, 100)
            feedback.observe(failed(), 101)
            feedback.observe(replacement, 102)
            assertNull("Stale failure for $replacement", feedback.takeFailure())
        }
    }

    @Test fun repeatedFailureIsDeliveredOnlyOnceAndSurvivesAnIdenticalRefresh() {
        val feedback = ModeOperationFeedback()
        feedback.begin(snapshot, "accepted-request", 1, 100)
        feedback.observe(failed(), 101)
        feedback.observe(failed(), 102)
        assertEquals(ModeRequestFeedback.Failure.UNCONFIRMED, feedback.takeFailure())
        feedback.observe(failed(), 103)
        assertNull(feedback.takeFailure())
    }

    @Test fun anUnpublishedRequestCannotResurfaceAfterTheGracePeriod() {
        val feedback = ModeOperationFeedback()
        val baseline = SharedModeOperation(revision = 1).append(snapshot)
        feedback.begin(baseline, "accepted-request", 1, 100)
        val deadline = 100 + me.hyperpods.bridge.ListeningModePresentation.GRACE_MS
        assertTrue(feedback.observe(baseline, deadline - 1)!!.pending)
        assertFalse(feedback.observe(baseline, deadline)!!.pending)
        feedback.observe(failed(), deadline + 1)
        assertNull(feedback.takeFailure())
    }

    @Test fun onlyKnownCurrentFailuresArePresented() {
        assertEquals(ModeRequestFeedback.Failure.UNCONFIRMED, ModeOperationFeedback.currentFailure(failed()))
        assertEquals(ModeRequestFeedback.Failure.SEND_FAILED,
            ModeOperationFeedback.currentFailure(failed("send_failed")))
        for (phase in listOf("sent", "confirmed", "rejected", "idle", "future_failure"))
            assertNull(ModeOperationFeedback.currentFailure(failed(phase)))
    }

    @Test fun disconnectedChangedSessionAndChangedAddressCannotInheritFailure() {
        val old = failed()
        assertNull(ModeOperationFeedback.currentFailure(old.copy(connected = false)))
        assertNull(ModeOperationFeedback.currentFailure(old.copy(sessionId = 8)))
        assertNull(ModeOperationFeedback.currentFailure(old.copy(deviceAddress = "02:11:22:33:44:66")))
        assertNull(ModeOperationFeedback.currentFailure(snapshot))
    }
}
