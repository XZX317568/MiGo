package me.hyperpods.bridge.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** T1：服务侧通知相位派生的优先级（写反了以前没有任何测试会红）。 */
class NotificationPhaseTest {

    private fun phase(
        systemOnly: Boolean = false,
        connected: Boolean = false,
        now: Long = 10_000L,
        connectingUntil: Long = 0L,
        modeFailedUntil: Long = 0L,
        pending: Int? = null
) = NotificationPresentation.phaseOf(systemOnly, connected, now, connectingUntil, modeFailedUntil, pending)

    @Test fun systemOnlyWinsAfterTheConnectingWindow() {
        assertEquals(NotificationPhase.SYSTEM_ONLY, phase(systemOnly = true, now = 10_000L, connectingUntil = 9_000L))
    }

    @Test fun systemOnlyDoesNotPreemptAnActiveConnectingWindow() {
        assertEquals(NotificationPhase.CONNECTING, phase(systemOnly = true, now = 5_000L, connectingUntil = 9_000L))
    }

    @Test fun failureWindowOutranksPending() {
        assertEquals(
            NotificationPhase.MODE_FAILED,
            phase(connected = true, now = 5_000L, modeFailedUntil = 9_000L, pending = 1)
        )
    }

    @Test fun pendingOnlyWhileConnected() {
        assertEquals(NotificationPhase.MODE_PENDING, phase(connected = true, pending = 3))
        assertEquals(NotificationPhase.IDLE, phase(connected = false, pending = 3))
    }

    @Test fun disconnectedWithoutAWindowIsIdle() {
        assertEquals(NotificationPhase.IDLE, phase(connected = false))
    }
}