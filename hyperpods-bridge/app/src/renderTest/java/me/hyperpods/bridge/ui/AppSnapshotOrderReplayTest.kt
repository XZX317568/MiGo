package me.hyperpods.bridge.ui

import android.app.Application
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlSnapshotVersion
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AppSnapshotOrderReplayTest {
    @Test fun oldSnapshotCannotEraseNewModeAndStrengthAndRebindingResetsTheVersion() {
        val address = "AA:BB:CC:DD:EE:FF"
        fun snapshot(sequence: Long, mode: Int, strength: Int, owner: String = "one") =
            ControlUiSnapshot(17, 123, address, true, 0,
                mapOf("model_number" to "A3049", "setting_adaptive_strength_state" to "confirmed",
                    "setting_adaptive_strength_confirmed" to strength.toString(),
                    "mode_operation_phase" to "idle", "mode_operation_revision" to "0",
                    "mode_operation_session" to "17", "mode_operation_address" to address),
                intValues = mapOf("confirmed_noise_mode" to mode, "noise_mode" to mode),
                version = ControlSnapshotVersion(owner, sequence))
        var current = snapshot(7, 1, 75)
        fun api() = object : IAirPodsControl.Default() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = address
            override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(current)
        }
        try {
            HpControlBus.attach(api())
            assertEquals(75, HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(1, HpControlBus.displayedNoiseMode())
            current = snapshot(6, 2, 25)
            HpControlBus.notifyChanged()
            assertEquals(75, HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(1, HpControlBus.displayedNoiseMode())
            current = snapshot(8, 3, 100)
            HpControlBus.notifyChanged()
            assertEquals(100, HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(3, HpControlBus.displayedNoiseMode())
            current = snapshot(1, 2, 50, "two")
            HpControlBus.attach(api())
            assertEquals(50, HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(2, HpControlBus.displayedNoiseMode())
        } finally { HpControlBus.attach(null) }
    }
}
