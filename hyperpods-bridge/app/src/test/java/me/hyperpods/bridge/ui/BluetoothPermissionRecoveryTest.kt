package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothPermissionRecoveryTest {
    @Test fun firstRequestStillUsesTheSystemPermissionPrompt() {
        assertEquals(
            BluetoothPermissionRecovery.Destination.PERMISSION_PROMPT,
            destination(requestedBefore = false, "connect" to false)
        )
    }

    @Test fun aDeniedPermissionCanBeRequestedAgainWhileRationaleIsAvailable() {
        assertEquals(
            BluetoothPermissionRecovery.Destination.PERMISSION_PROMPT,
            destination(requestedBefore = true, "connect" to true, "scan" to true)
        )
    }

    @Test fun aPermissionWithoutRationaleGoesStraightToApplicationSettings() {
        assertEquals(
            BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS,
            destination(requestedBefore = true, "connect" to false)
        )
    }

    @Test fun oneBlockedPermissionSendsTheWholePermissionGroupToSettings() {
        assertEquals(
            BluetoothPermissionRecovery.Destination.APPLICATION_SETTINGS,
            destination(requestedBefore = true, "connect" to true, "scan" to false)
        )
    }

    private fun destination(requestedBefore: Boolean, vararg rationale: Pair<String, Boolean>) =
        BluetoothPermissionRecovery.destination(requestedBefore, rationale.map { it.first }) { permission ->
            rationale.first { it.first == permission }.second
        }
}
