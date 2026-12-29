package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class ConnectionRecoveryTest {
    @Test fun selectedDeviceKeepsTheFullTransportAndIdentificationBudget() {
        val request = ConnectionRecovery()
        assertTrue(request.request(100, 20_000))
        assertFalse(request.expire(15_100))
        assertEquals(5_000L, request.remainingMs(15_100))
        assertFalse(request.expire(20_099))
        assertTrue(request.expire(20_100))
        assertTrue(request.request(20_200))
        assertEquals("A later automatic retry retains its existing budget", 15_000L, request.remainingMs(20_200))
    }

    @Test fun aRequestSurvivesBindingButDispatchesOnlyOnce() {
        val request = ConnectionRecovery()
        assertTrue(request.request(100))
        assertFalse(request.request(101))
        assertEquals(ConnectionRecovery.State.CONNECTING, request.state(false, true, false, 2))
        assertTrue(request.takeForDispatch())
        assertFalse(request.takeForDispatch())
        assertFalse(request.request(102))
    }

    @Test fun timeoutOffersRetryWithoutClaimingTheHeadsetRejectedTheRequest() {
        val request = ConnectionRecovery()
        request.request(100)
        assertFalse(request.expire(15_099))
        assertTrue(request.expire(15_100))
        assertFalse(request.takeForDispatch())
        assertEquals(ConnectionRecovery.State.RETRY, request.state(false, true, true, 2))
        assertTrue(request.request(15_101))
        assertTrue(request.takeForDispatch())
    }

    @Test fun aConfirmedConnectionAlwaysRemovesTheRecoverySurface() {
        val request = ConnectionRecovery()
        request.request(0)
        request.takeForDispatch()
        assertEquals(ConnectionRecovery.State.HIDDEN, request.state(true, true, true, 0))
        assertFalse(request.pending)
        assertFalse(request.expire(15_000))
        assertEquals(ConnectionRecovery.State.STANDBY, request.state(false, true, true, 1))
    }

    @Test fun permissionsAndStandbyHaveDifferentActionsFromARealDisconnect() {
        val request = ConnectionRecovery()
        assertEquals(ConnectionRecovery.State.PERMISSION, request.state(false, false, false, 2))
        assertEquals(ConnectionRecovery.State.SERVICE, request.state(false, true, false, 2))
        assertEquals(ConnectionRecovery.State.STANDBY, request.state(false, true, true, 1))
        assertEquals(ConnectionRecovery.State.DISCONNECTED, request.state(false, true, true, 2))
        assertEquals(ConnectionRecovery.State.UNKNOWN,
            request.state(false, true, true, LinkStateReadPolicy.UNKNOWN))
        assertEquals(ConnectionRecovery.State.UNKNOWN, request.state(false, true, true, 99))
    }

    @Test fun cancellationAndClockReversalDoNotSendALateRequest() {
        val request = ConnectionRecovery()
        request.request(100)
        assertEquals(ConnectionRecovery.TIMEOUT_MS, request.remainingMs(50))
        request.clear()
        assertNull(request.remainingMs(200))
        assertFalse(request.takeForDispatch())
        assertFalse(request.expire(Long.MAX_VALUE))
    }

    @Test fun aRejectedRequestDoesNotLeaveTheSpinnerRunning() {
        val request = ConnectionRecovery()
        request.request(100)
        request.takeForDispatch()
        request.failed()
        assertFalse(request.pending)
        assertFalse(request.takeForDispatch())
        assertEquals(ConnectionRecovery.State.RETRY, request.state(false, true, true, 2))
        assertTrue(request.request(200))
    }
}
