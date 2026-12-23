package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LidConnectRequestTest {
    @Test fun deliversOnceForTheSheetThatAsked() {
        val request = LidConnectRequest(windowMs = 15_000)
        request.remember("02:AC:ED:00:00:01", now = 1_000)
        assertEquals("02:AC:ED:00:00:01", request.take(now = 12_000))
        assertNull(request.take(now = 12_001))
    }
    @Test fun expiredRequestIsDroppedInsteadOfOpeningASheetLate() {
        val request = LidConnectRequest(windowMs = 15_000)
        request.remember("pods", now = 1_000)
        assertNull(request.take(now = 16_001))
        assertNull(request.take(now = 16_002))
    }
    @Test fun aNewOpeningReplacesTheOneStillWaiting() {
        val request = LidConnectRequest(windowMs = 15_000)
        request.remember("old", now = 1_000)
        request.remember("new", now = 9_000)
        assertEquals("new", request.take(now = 9_500))
    }
    @Test fun nothingIsDeliveredWithoutAnOpening() {
        val request = LidConnectRequest(windowMs = 15_000)
        assertNull(request.take(now = 1_000))
    }
}
