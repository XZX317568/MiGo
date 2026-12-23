package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class FastConnectStateSyncTest {
    private class Host : FastConnectStateSync.Host {
        var registered = false
        var address: String? = "pods"
        var profileState: Int? = 1
        val received = mutableListOf<Triple<String, Int, String>>()
        override fun hasClient() = registered
        override fun currentAddress() = address
        override fun state(address: String) = profileState
        override fun model(address: String) = "native-model"
        override fun notifyState(address: String, state: Int, model: String) {
            received += Triple(address, state, model)
        }
    }

    @Test fun connectedProfileDoesNotDependOnBatteryOrControlSocket() {
        assertEquals(2, FastConnectStateSync.connectionState(2, false))
        assertEquals(2, FastConnectStateSync.connectionState(0, true))
        assertEquals(2, FastConnectStateSync.connectionState(1, true))
        assertEquals(2, FastConnectStateSync.connectionState(3, true))
    }
    @Test fun connectingAndDisconnectedAreNotReportedAsConnected() {
        assertEquals(1, FastConnectStateSync.connectionState(1, false))
        assertEquals(0, FastConnectStateSync.connectionState(0, false))
        assertEquals(0, FastConnectStateSync.connectionState(3, false))
    }
    @Test fun lateClientGetsCurrentConnectedStateWithoutBatteryPacket() {
        val host = Host()
        FastConnectStateSync.replay(host)
        assertTrue(host.received.isEmpty())
        host.profileState = 2
        host.registered = true
        FastConnectStateSync.replay(host)
        assertEquals(listOf(Triple("pods", 2, "native-model")), host.received)
    }
    @Test fun queuedReplayReadsCurrentTargetAndNeverPublishesAnIdleDevice() {
        val host = Host().apply { registered = true; address = "new-pods"; profileState = 2 }
        FastConnectStateSync.replay(host)
        assertEquals(Triple("new-pods", 2, "native-model"), host.received.single())
        // A sheet reads "not connected" as a failed connect, so a replay must not send it.
        host.received.clear()
        host.profileState = 0
        FastConnectStateSync.replay(host)
        assertTrue(host.received.isEmpty())
    }
    @Test fun noClientOrUnrecognizedTargetOrUnknownProfilesDoNotEmit() {
        val host = Host()
        FastConnectStateSync.replay(host)
        host.registered = true
        host.address = null
        FastConnectStateSync.replay(host)
        host.address = "pods"
        host.profileState = null
        FastConnectStateSync.replay(host)
        assertTrue(host.received.isEmpty())
    }
    @Test fun promoteOnlyUnlockedPairedConnectingHintWithNoExistingDialog() {
        fun promote(s: Int = 1, b: Boolean = true, i: Boolean = true, u: Boolean = true,
                    d: Boolean = false, c: Boolean = false) =
            FastConnectStateSync.shouldPromoteConnectingHint(s, b, i, u, d, c)
        assertTrue(promote())
        for (state in listOf(0, 2, 3)) assertFalse(promote(s = state))
        assertFalse(promote(b = false))
        assertFalse(promote(i = false))
        assertFalse(promote(u = false))
        assertFalse(promote(d = true))
        assertFalse(promote(c = true))
    }
}
