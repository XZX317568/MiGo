package me.hyperpods.bridge.backend

/** Saved ear preference and the host's actual free media capability remain separate facts. */
internal object EarPlaybackUi {
    fun needsSetup(snapshot: ControlUiSnapshot?, sdkInt: Int): Boolean =
        sdkInt >= 33 && SharedSettingUi.from(snapshot, "ear_detection").booleanValue() == true &&
            snapshot?.intValues?.get("runtime_ear_playback_state") !=
                me.hyperpods.bridge.protocol.RuntimeAvailability.AVAILABLE.code

    fun detail(snapshot: ControlUiSnapshot?, sdkInt: Int): String? = when {
        SharedSettingUi.from(snapshot, "ear_detection").booleanValue() == null -> null
        // A reload cannot add the addressed-session observer this platform lacks.
        // Keep the saved switch usable; it also travels with the headphones.
        sdkInt < 33 -> "ear_playback_platform_unsupported"
        needsSetup(snapshot, sdkInt) -> "ear_playback_setup_detail"
        else -> null
    }
}
