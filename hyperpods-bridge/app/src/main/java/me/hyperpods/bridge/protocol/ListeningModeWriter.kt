package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode

/** One user intent, one listening-mode write. Configuration and media ownership are separate. */
internal class ListeningModeWriter(
    private val state: NoiseModeStateMachine,
    private val writeMode: (aacpValue: Int) -> Boolean
) {
    fun request(mode: Int, connected: Boolean, allowOff: Boolean?, nowMs: Long): Int {
        if (mode !in NoiseMode.OFF..NoiseMode.ADAPTIVE) return AirPodsResult.ERR_INVALID_ARG
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (mode == NoiseMode.OFF && allowOff == false) return AirPodsResult.ERR_UNSUPPORTED

        val previousMode = state.desiredMode
        val previousPending = state.pending
        val request = state.request(mode, nowMs)
        val sent = try { writeMode(mode + 1) } catch (_: Exception) { false }
        if (!sent) {
            state.rejectRequest(request.generation, previousMode, previousPending)
            return AirPodsResult.ERR_PROTOCOL
        }
        state.markSent(nowMs)
        return AirPodsResult.OK
    }
}
