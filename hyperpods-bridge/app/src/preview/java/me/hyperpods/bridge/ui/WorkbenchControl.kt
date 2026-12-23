package me.hyperpods.bridge.ui

import android.os.SystemClock
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.backend.ScopedStrengthEditCodec

internal class WorkbenchControl : IAirPodsControl.Default() {
    var connected = true
    var sessionId = 1L
    var mode = NoiseMode.TRANSPARENCY
    @Volatile var strength = 50
    @Volatile var strengthSequence = 1L
    @Volatile var observedAt = SystemClock.elapsedRealtime()
    var strengthWrites = 0
        private set
    var changed: () -> Unit = {}
    var event: (String, Map<String, Any>) -> Unit = { _, _ -> }
    val modes = PreviewModeSession(::baseSnapshot, { mode = it }, { changed() })

    fun snapshot() = modes.append(baseSnapshot())

    private fun baseSnapshot() = ControlUiSnapshot(sessionId, observedAt, ADDRESS,
        connected, 0, textValues = mapOf("model_number" to "A3049",
            "setting_adaptive_strength_state" to "confirmed",
            "setting_adaptive_strength_confirmed" to strength.toString()),
        intValues = mapOf("noise_mode" to mode, "adaptive_strength" to strength),
        toggles = mapOf("allow_off" to true))

    override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(snapshot())
    override fun isConnected() = connected
    override fun getConnectedDeviceAddress() = if (connected) ADDRESS else ""
    override fun getModelNumber() = "A3049"
    override fun getNoiseMode() = mode
    override fun getAdaptiveAncStrength() = strength
    override fun getToggle(id: String) = id == "allow_off"

    override fun setExtendedConfigJson(json: String): Int {
        val result = modes.submit(json)
        if (result != AirPodsResult.ERR_UNSUPPORTED) return result
        val edit = when (val decoded = ScopedStrengthEditCodec.decode(json)) {
            is ScopedStrengthEditCodec.Decoded.Edit -> decoded.value
            ScopedStrengthEditCodec.Decoded.Invalid -> return AirPodsResult.ERR_INVALID_ARG
            ScopedStrengthEditCodec.Decoded.Unsupported -> return AirPodsResult.ERR_UNSUPPORTED
        }
        if (!connected || edit.sessionId != sessionId || edit.address != ADDRESS)
            return AirPodsResult.ERR_NOT_READY
        strength = edit.target
        strengthSequence++
        observedAt = SystemClock.elapsedRealtime()
        strengthWrites++
        event("strength_write", mapOf("value" to strength, "sequence" to strengthSequence))
        changed()
        return AirPodsResult.OK
    }

    fun reset(initialMode: Int = NoiseMode.TRANSPARENCY) {
        connected = true
        sessionId++
        mode = initialMode
        strength = 50
        strengthSequence = 1
        strengthWrites = 0
        observedAt = SystemClock.elapsedRealtime()
        modes.confirmationDelayMs = 80
        modes.failWrites = false
        modes.reset(mode)
    }

    fun connection(value: Boolean) {
        connected = value
        sessionId++
        modes.reset(mode, resetCounters = false)
        changed()
    }

    companion object {
        const val ADDRESS = "00:00:00:00:00:01"
    }
}
