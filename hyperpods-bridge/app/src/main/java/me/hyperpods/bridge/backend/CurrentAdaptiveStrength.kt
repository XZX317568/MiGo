package me.hyperpods.bridge.backend

/** Current-session presentation shared by App, injected controls and notification state. */
internal data class CurrentAdaptiveStrength(
    val value: Int?,
    val confirmed: Int?,
    val requested: Boolean,
    val failed: Boolean
) {
    companion object {
        /** null identifies the legacy contract; known metadata with no live value stays unknown. */
        fun from(snapshot: ControlUiSnapshot?): CurrentAdaptiveStrength? {
            if (snapshot?.textValues?.containsKey("setting_adaptive_strength_state") != true) return null
            val setting = SharedSettingUi.from(snapshot, "adaptive_strength")
            val current = setting.phase == SharedSettingUi.Phase.CONFIRMED ||
                setting.phase == SharedSettingUi.Phase.REQUESTED || setting.phase == SharedSettingUi.Phase.FAILED
            return CurrentAdaptiveStrength(
                setting.intValue()?.takeIf { current && it in 0..100 },
                setting.confirmedInt()?.takeIf { current && it in 0..100 },
                setting.phase == SharedSettingUi.Phase.REQUESTED,
                setting.phase == SharedSettingUi.Phase.FAILED)
        }

        /** Connected interactive slider value: live session value, else remembered/saved value, else 50%. */
        fun editorValue(snapshot: ControlUiSnapshot?): Int? {
            if (snapshot == null || !snapshot.connected || snapshot.sessionId <= 0 ||
                snapshot.deviceAddress.isBlank()) return null
            from(snapshot)?.value?.let { return it }
            SharedSettingUi.from(snapshot, "adaptive_strength").intValue()
                ?.takeIf { it in 0..100 }?.let { return it }
            snapshot.intValues["adaptive_strength"]?.takeIf { it in 0..100 }?.let { return it }
            snapshot.intValues["strength_value"]?.takeIf { it in 0..100 }?.let { return it }
            return 50
        }
    }
}
