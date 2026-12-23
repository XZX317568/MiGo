package me.hyperpods.bridge.service

import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.CurrentAdaptiveStrength
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.LinkState

/** All visible state and click identity, captured from one physical session. Equality is the
 * repaint key: charging, artwork/model, mode selection and destination all matter. */
internal data class NotificationCardState(
    val connected: Boolean = false,
    val systemConnected: Boolean = false,
    val sessionId: Long = 0,
    val address: String = "",
    val name: String = "",
    val modelNumber: String = "",
    val phase: NotificationPhase = NotificationPhase.NOT_STARTED,
    val currentMode: Int = -1,
    val pendingMode: Int? = null,
    val batteries: List<Battery> = emptyList(),
    val modes: List<Int> = emptyList(),
    val adaptiveStrength: Int = -1,
    val strengthSent: Boolean = false,
    val nativeCardAvailable: Boolean = false,
    val batteryApproximate: Boolean = false,
    val batteryObservedAtElapsedMs: Long = 0L,
    val caseObservedAtElapsedMs: Long = 0L,
    val caseHistorical: Boolean = false
) {
    enum class Part { LEFT, RIGHT, CASE, DEVICE }
    data class Battery(val part: Part, val level: Int, val charging: Boolean)
    val opensNativeCard: Boolean get() = nativeCardAvailable && (connected || systemConnected)
    val showsStrength: Boolean get() = connected && currentMode == NoiseMode.ADAPTIVE &&
        NoiseMode.ADAPTIVE in modes
    val canReconnect: Boolean get() = !connected && phase != NotificationPhase.NOT_STARTED

    companion object {
        fun from(snapshot: ControlUiSnapshot, phase: NotificationPhase, pending: Int?): NotificationCardState {
            val number = snapshot.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty().ifBlank {
                snapshot.textValues["display_model_number"].orEmpty()
            }
            val model = AirPodsModels.of(number)
            val display = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.from(snapshot)
            val sharedStrength = CurrentAdaptiveStrength.from(snapshot)
            fun battery(part: Part, key: String): Battery {
                val slot = when (key) { "left" -> display.left; "right" -> display.right; else -> display.case }
                return Battery(part, slot.level, slot.charging)
            }
            return NotificationCardState(snapshot.connected,
                snapshot.linkState == LinkState.SYSTEM_ONLY.code(), snapshot.sessionId, snapshot.deviceAddress,
                snapshot.textValues[ControlUiSnapshot.DEVICE_NAME].orEmpty().ifBlank {
                    snapshot.textValues["display_device_name"].orEmpty()
                }, number, phase,
                if (snapshot.connected) snapshot.intValues["confirmed_noise_mode"] ?: -1 else -1,
                pending.takeIf { snapshot.connected && phase == NotificationPhase.MODE_PENDING },
                if (!snapshot.connected && !display.approximate) emptyList() else buildList {
                    add(battery(if (model.singleBattery) Part.DEVICE else Part.LEFT, "left"))
                    if (!model.singleBattery) add(battery(Part.RIGHT, "right"))
                    if (model.hasCaseBattery || display.approximate) add(battery(Part.CASE, "case"))
                },
                if (!snapshot.connected) emptyList() else listOf(
                    NoiseMode.NOISE_CANCELLATION, NoiseMode.ADAPTIVE).filter(model::supportsNoiseMode),
                adaptiveStrength = if (!snapshot.connected) -1 else
                    (if (sharedStrength != null) sharedStrength.value else snapshot.intValues["strength_value"])
                        ?.takeIf { it in 0..100 } ?: -1,
                strengthSent = snapshot.connected && sharedStrength?.requested == true &&
                    sharedStrength.value != null,
                nativeCardAvailable = snapshot.intValues["runtime_native_hub_state"] == 1,
                batteryApproximate = display.approximate,
                batteryObservedAtElapsedMs = display.observedAtElapsedMs,
                caseObservedAtElapsedMs = display.caseObservedAtElapsedMs,
                caseHistorical = display.caseHistorical)
        }
    }
}
