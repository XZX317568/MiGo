package me.hyperpods.bridge.protocol

/**
 * Shared feature facts for UI visibility and protocol policy. Pure Kotlin: loading this catalog
 * must not initialise an Android service or an Xposed injector. Each surface still owns its row
 * membership/order; model-specific, local-setting and connection rules belong to their callers.
 * Wire values/defaults remain in [BoolFeature] and [ChoiceFeature], not in display metadata.
 */
object FeatureCatalog {
    val requirements: Map<String, Capability> = linkedMapOf(
        "one_bud_anc" to Capability.ONE_BUD_ANC,
        "volume_swipe" to Capability.SWIPE_FOR_VOLUME,
        "volume_swipe_interval" to Capability.SWIPE_FOR_VOLUME,
        "sleep_detection" to Capability.SLEEP_DETECTION,
        "hrm" to Capability.HRM,
        "ppe" to Capability.PPE,
        "double_click_interval" to Capability.PRESS_SPEED,
        "click_hold_interval" to Capability.PRESS_SPEED,
        "crown_rotation" to Capability.CROWN,
        "adaptive_volume" to Capability.ADAPTIVE_VOLUME,
        "conversation" to Capability.CONVERSATION_AWARENESS,
        "adaptive_strength" to Capability.ADAPTIVE_AUDIO,
        "hearing_aid" to Capability.HEARING_AID,
        "hearing_assist" to Capability.HEARING_ASSIST,
        "hps_gain_swipe" to Capability.HEARING_AID,
        "in_case_tone" to Capability.CASE_SPEAKER,
        "in_case_tone_volume" to Capability.CASE_SPEAKER,
        "mic_mode" to Capability.MIC_SELECTION,
        "press_hold_left" to Capability.STEM_CONFIG,
        "press_hold_right" to Capability.STEM_CONFIG,
        "stem_single" to Capability.STEM_CONFIG,
        "stem_double" to Capability.STEM_CONFIG,
        "stem_triple" to Capability.STEM_CONFIG,
        "dynamic_end_of_charge" to Capability.OPTIMIZED_CHARGING,
        "allow_off" to Capability.OFF_MODE_PERMISSION
    )

    /** Resource keys, in AIDL index order. No translated labels or raw protocol bytes here. */
    val genericChoices: Map<String, List<String>> = linkedMapOf(
        "volume_swipe_interval" to listOf("choice_default", "choice_longer", "choice_longest"),
        "double_click_interval" to listOf("choice_default", "choice_slower", "choice_slowest"),
        "click_hold_interval" to listOf("choice_default", "choice_shorter", "choice_shortest"),
        "crown_rotation" to listOf("choice_crown_default", "choice_crown_reversed")
    )

    fun capabilityOf(feature: String): Capability? = requirements[feature]
}
