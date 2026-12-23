package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode

/** Called while the session owner holds its admission/write monitor. Never queues or reconnects. */
internal object ScopedAdaptiveStrengthControl {
    fun write(
        strength: Int,
        requestedSession: Long,
        requestedAddress: String,
        currentSession: Long,
        currentAddress: String,
        ready: Boolean,
        supported: Boolean,
        mode: ListeningModeReadback,
        requireAdaptiveMode: Boolean = true,
        send: (Int) -> Int,
    ): Int {
        if (strength !in 0..100) return AirPodsResult.ERR_INVALID_ARG
        if (!ready || requestedSession <= 0 || requestedSession != currentSession ||
            requestedAddress.isBlank() || !requestedAddress.equals(currentAddress, true)) {
            return AirPodsResult.ERR_NOT_READY
        }
        if (!supported) return AirPodsResult.ERR_UNSUPPORTED
        if (requireAdaptiveMode &&
            (mode.sessionId != currentSession || mode.sequence <= 0 || mode.mode != NoiseMode.ADAPTIVE)) {
            return AirPodsResult.ERR_NOT_READY
        }
        return send(strength)
    }
}
