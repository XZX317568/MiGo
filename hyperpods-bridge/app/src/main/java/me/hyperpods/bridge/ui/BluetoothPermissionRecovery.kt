package me.hyperpods.bridge.ui

internal object BluetoothPermissionRecovery {
    enum class Destination { PERMISSION_PROMPT, APPLICATION_SETTINGS }

    fun destination(
        requestedBefore: Boolean,
        missingPermissions: List<String>,
        shouldShowRationale: (String) -> Boolean
    ): Destination = if (requestedBefore && missingPermissions.any { !shouldShowRationale(it) }) {
        Destination.APPLICATION_SETTINGS
    } else {
        Destination.PERMISSION_PROMPT
    }
}
