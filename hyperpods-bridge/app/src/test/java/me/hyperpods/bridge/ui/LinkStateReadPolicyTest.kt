package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.LinkState
import org.junit.Assert.assertEquals
import org.junit.Test

/** L4: unavailable or malformed observations are UNKNOWN, never a physical disconnect. */
class LinkStateReadPolicyTest {

    @Test fun aStartedBridgeUsesTheFreshRead() {
        assertEquals(LinkState.SYSTEM_ONLY.code(), LinkStateReadPolicy.resolve(true, 1))
    }

    @Test fun aMissingObservationIsUnknown() {
        assertEquals(
            LinkStateReadPolicy.UNKNOWN,
            LinkStateReadPolicy.resolve(bridgeStarted = true, readState = null)
        )
    }

    @Test fun aTransientBinderErrorDoesNotReuseAStaleState() {
        assertEquals(LinkStateReadPolicy.UNKNOWN, LinkStateReadPolicy.resolve(true, null))
    }

    @Test fun unknownWireCodesAreUnknownAtTheUiBoundary() {
        for (code in listOf(-100, -1, 3, 99)) {
            assertEquals("code=$code", LinkStateReadPolicy.UNKNOWN, LinkStateReadPolicy.resolve(true, code))
        }
    }

    @Test fun aStoppedBridgeIsNotReportedAsConnected() {
        assertEquals(LinkState.CONTROL_READY.code(), LinkStateReadPolicy.resolve(false, null))
    }

    @Test fun contradictoryControlAndEveryUnrecognizedCodeRemainUnknown() {
        for (code in listOf(0, -1, -100, 3, Int.MAX_VALUE)) {
            assertEquals(R.string.app_status_unknown, AppStatusCopy.statusRes(false, true, code))
            assertEquals(ConnectionRecovery.State.UNKNOWN, ConnectionRecovery().state(false, true, true, code))
        }
        assertEquals(R.string.app_status_disconnected, AppStatusCopy.statusRes(false, true, 2))
        assertEquals(R.string.app_status_system_only, AppStatusCopy.statusRes(false, true, 1))
    }

    @Test fun unknownStatusCopySaysItCannotConfirmTheLink() {
        assertEquals(R.string.app_status_unknown,
            AppStatusCopy.statusRes(connected = false, bridgeStarted = true,
                linkStateCode = LinkStateReadPolicy.UNKNOWN))
    }
}
