package me.hyperpods.bridge.protocol

import android.bluetooth.BluetoothDevice
import org.junit.Assert.*
import org.junit.Test

class ConnectionIdentityTest {
    @Test fun discoveryAndBlockedConnectRemainBoundToCapturedSessionAndTarget() {
        val attempt = ConnectionAttempt(7L, "AA:BB:CC:DD:EE:FF")
        assertTrue(attempt.matches(7L, "", emptySet()))
        assertTrue(attempt.matches(7L, "aa:bb:cc:dd:ee:ff", emptySet()))
        assertFalse(attempt.matches(8L, attempt.address, emptySet()))
        assertFalse(attempt.matches(7L, "11:22:33:44:55:66", emptySet()))
        assertFalse(attempt.matches(7L, attempt.address, setOf(attempt.address)))
    }

    @Test fun pairingCompletionIsAHintAndOnlyANewStartOrUnpairResetsRejection() {
        val none = BluetoothDevice.BOND_NONE
        val bonding = BluetoothDevice.BOND_BONDING
        val bonded = BluetoothDevice.BOND_BONDED
        val reset = setOf(none to bonding, bonding to none, bonded to none)
        val hints = reset + (bonding to bonded)
        for (previous in listOf(-1, none, bonding, bonded)) {
            for (current in listOf(-1, none, bonding, bonded)) {
                assertEquals("$previous -> $current", (previous to current) in reset,
                    PairingChange.resetsRejection(previous, current))
                assertEquals("$previous -> $current", (previous to current) in hints,
                    PairingChange.isRelevant(previous, current))
            }
        }
    }
}
