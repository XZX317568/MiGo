package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** L5：连接循环崩溃要有界重启，连续崩溃要如实停下，不能无限重启。 */
class ConnectionWatchdogPolicyTest {

    @Test fun aStoppedSessionIsNotRestarted() {
        assertNull(ConnectionWatchdogPolicy.next(desiredRunning = false, restartsDone = 0))
    }

    @Test fun restartsAreNumberedAndBounded() {
        assertEquals(ConnectionWatchdogPolicy.Decision.Restart(1), ConnectionWatchdogPolicy.next(true, 0))
        assertEquals(ConnectionWatchdogPolicy.Decision.Restart(3), ConnectionWatchdogPolicy.next(true, 2))
    }

    @Test fun repeatedCrashesGiveUpInsteadOfLoopingForever() {
        assertEquals(ConnectionWatchdogPolicy.Decision.GiveUp, ConnectionWatchdogPolicy.next(true, 3))
        assertEquals(ConnectionWatchdogPolicy.Decision.GiveUp, ConnectionWatchdogPolicy.next(true, 99))
    }

    @Test fun theDelayIsLongEnoughNotToSpin() {
        assertTrue(ConnectionWatchdogPolicy.RESTART_DELAY_MS >= 3_000L)
    }
}