package me.hyperpods.bridge.service

import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.SharedModeOperation

/** Published atomically under the intent registry; readers never combine different requests. */
internal data class ServiceModeState(
    val operation: SharedModeOperation = SharedModeOperation(),
    val status: String? = null,
    val failureUntilMs: Long = 0L
) {
    fun forSnapshot(snapshot: ControlUiSnapshot): ServiceModeState =
        if (snapshot.connected && snapshot.sessionId == operation.sessionId &&
            snapshot.deviceAddress.equals(operation.address, true)) this
        else ServiceModeState(operation = SharedModeOperation(revision = operation.revision,
            sessionId = snapshot.sessionId, address = snapshot.deviceAddress))
}
