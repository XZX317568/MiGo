package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class EqPresentationTest {
    private val session = 3L to "pods-a"
    private val before = EqUiSnapshot(custom = true, low = 30, mid = 60, high = 75)
    private val attempted = before.copy(mid = 90)

    @Test fun ordinaryServiceStateRemainsTheDisplaySource() {
        val presentation = EqPresentation()
        assertEquals(before, presentation.show(before, session))
        assertEquals(attempted, presentation.show(attempted, session))
    }

    @Test fun failureAfterServiceMutationRestoresPreSubmitDisplay() {
        val presentation = EqPresentation()
        var service = before
        val priorDisplay = presentation.show(service, session)
        // The real service changes its fields before the packet can fail.
        service = attempted
        presentation.reject(priorDisplay, service, session)
        assertEquals(before, presentation.show(service, session))
        assertEquals(attempted, service)
    }

    @Test fun repeatedFailedValueCallbacksCannotUndoRollback() {
        val presentation = EqPresentation()
        presentation.reject(before, attempted, session)
        repeat(5) {
            assertEquals(before, presentation.show(attempted, session))
        }
    }

    @Test fun aDifferentServiceStateReleasesTheRejectedValue() {
        val presentation = EqPresentation()
        presentation.reject(before, attempted, session)
        val changed = attempted.copy(high = 40)
        assertEquals(changed, presentation.show(changed, session))
        assertEquals(attempted, presentation.show(attempted, session))
    }

    @Test fun aNewSessionOrDeviceReleasesRollback() {
        for (nextSession in listOf(4L to "pods-a", 3L to "pods-b")) {
            val presentation = EqPresentation()
            presentation.reject(before, attempted, session)
            assertEquals(attempted, presentation.show(attempted, nextSession))
            assertEquals(attempted, presentation.show(attempted, session))
        }
    }

    @Test fun successfulRetryReleasesEvenTheSameServiceValue() {
        val presentation = EqPresentation()
        presentation.reject(before, attempted, session)
        presentation.accept()
        assertEquals(attempted, presentation.show(attempted, session))
    }

    @Test fun aSecondRejectedAttemptKeepsTheCurrentRollbackDisplay() {
        val presentation = EqPresentation()
        presentation.reject(before, attempted, session)
        val priorDisplay = presentation.show(attempted, session)
        val nextAttempt = attempted.copy(low = 95)
        presentation.reject(priorDisplay, nextAttempt, session)
        assertEquals(before, presentation.show(nextAttempt, session))
    }

    @Test fun modeFailureAndPartialResetRestoreTheWholeSnapshot() {
        val presentation = EqPresentation()
        val recommended = before.copy(custom = false)
        presentation.reject(recommended, before, session)
        assertEquals(recommended, presentation.show(before, session))

        // Reset's band write can succeed before disabling custom mode fails.
        val failedReset = EqUiSnapshot(custom = false)
        presentation.reject(before, failedReset, session)
        assertEquals(before, presentation.show(failedReset, session))
    }

    @Test fun failureWithoutMutationDoesNotHoldLaterServiceChanges() {
        val presentation = EqPresentation()
        presentation.reject(before, before, session)
        assertEquals(before, presentation.show(before, session))
        assertEquals(attempted, presentation.show(attempted, session))
    }

    @Test fun everyDisplayedSnapshotKeepsTheZeroToHundredContract() {
        val presentation = EqPresentation()
        val invalid = EqUiSnapshot(custom = true, low = -5, mid = 50, high = 110)
        val clamped = EqUiSnapshot(custom = true, low = 0, mid = 50, high = 100)
        assertEquals(clamped, presentation.show(invalid, session))
        presentation.reject(invalid, attempted, session)
        assertEquals(clamped, presentation.show(attempted, session))
    }
}
