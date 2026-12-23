package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.backend.ControlUiSnapshot

/** Test transports opt into physical readback. Missing/-1 values remain unknown. */
internal fun sharedReadbackFixture(snapshot: ControlUiSnapshot): ControlUiSnapshot {
    val fields = snapshot.textValues.toMutableMap()
    fun reported(id: String, value: Any) {
        fields["setting_${id}_state"] = "confirmed"
        fields["setting_${id}_confirmed"] = value.toString()
    }
    snapshot.booleanValues.filterKeys { it in setOf("ear_detection", "conversation", "adaptive_volume",
        "in_case_tone", "hearing_aid", "eq_enabled") }.forEach { (id, value) -> reported(id, value) }
    snapshot.intValues.filterKeys { it in setOf("mic_mode", "press_hold_left", "press_hold_right",
        "chime_volume", "in_case_tone_volume", "eq_low", "eq_mid", "eq_high") }
        .filterValues { it >= 0 }.forEach { (id, value) -> reported(id, value) }
    snapshot.toggles.forEach { (id, value) -> reported(id, value) }
    snapshot.choices.filterValues { it >= 0 }.forEach { (id, value) -> reported(id, value) }
    return snapshot.copy(textValues = fields)
}
