package me.hyperpods.bridge.service

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlSnapshotVersion
import me.hyperpods.bridge.backend.ControlUiSnapshot

/** One backend observation for a complete publication, with service-only presentation added once. */
internal class ServiceStateCapture(
    private val modeState: () -> ServiceModeState
) {
    data class Frame(val device: ControlUiSnapshot, val ui: ControlUiSnapshot, val mode: ServiceModeState)
    private val owner = UUID.randomUUID().toString()
    private val sequence = AtomicLong()

    fun capture(backend: AirPodsBackend): Frame {
        // Allocate before the potentially blocking read. A late earlier capture must not
        // acquire a newer version than an observation already consumed by a client.
        val version = ControlSnapshotVersion(owner, sequence.incrementAndGet())
        val device = backend.uiSnapshot().copy(version = version)
        val mode = modeState().forSnapshot(device)
        val message = mode.status ?: device.textValues[ControlUiSnapshot.STATUS].orEmpty()
        val ui = mode.operation.append(device).withValues(textValues = mapOf(ControlUiSnapshot.STATUS to message))
        return Frame(device, ui, mode)
    }
}
