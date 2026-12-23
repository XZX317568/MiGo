package me.hyperpods.bridge.protocol

/** Frozen protocol/wire facts, with current supported UI subsets; never computed from production. */
internal object FeatureBaselineContract {
    val requirements = linkedMapOf(
        "one_bud_anc" to "ONE_BUD_ANC",
        "volume_swipe" to "SWIPE_FOR_VOLUME",
        "volume_swipe_interval" to "SWIPE_FOR_VOLUME",
        "sleep_detection" to "SLEEP_DETECTION",
        "hrm" to "HRM",
        "ppe" to "PPE",
        "double_click_interval" to "PRESS_SPEED",
        "click_hold_interval" to "PRESS_SPEED",
        "crown_rotation" to "CROWN",
        "adaptive_volume" to "ADAPTIVE_VOLUME",
        "conversation" to "CONVERSATION_AWARENESS",
        "adaptive_strength" to "ADAPTIVE_AUDIO",
        "hearing_aid" to "HEARING_AID",
        "hearing_assist" to "HEARING_ASSIST",
        "hps_gain_swipe" to "HEARING_AID",
        "in_case_tone" to "CASE_SPEAKER",
        "in_case_tone_volume" to "CASE_SPEAKER",
        "mic_mode" to "MIC_SELECTION",
        "press_hold_left" to "STEM_CONFIG",
        "press_hold_right" to "STEM_CONFIG",
        "stem_single" to "STEM_CONFIG",
        "stem_double" to "STEM_CONFIG",
        "stem_triple" to "STEM_CONFIG",
        "dynamic_end_of_charge" to "OPTIMIZED_CHARGING",
        "allow_off" to "OFF_MODE_PERMISSION"
    )

    val appIds = listOf("one_bud_anc", "volume_swipe", "sleep_detection", "hrm", "ppe",
        "volume_swipe_interval", "double_click_interval", "click_hold_interval",
        "hearing_assist", "dynamic_end_of_charge", "in_case_tone", "mic_mode", "press_hold_left",
        "press_hold_right", "stem_single", "stem_double", "stem_triple", "adaptive_volume",
        "conversation", "adaptive_strength", "hearing_aid", "hps_gain_swipe")
    val appRequirements = appIds.associateWith { requirements.getValue(it) }

    val nativeToggleIds = listOf("one_bud_anc", "hearing_assist", "volume_swipe", "software_mute",
        "sleep_detection", "auto_answer", "siri_multitone", "hrm", "ppe", "dynamic_end_of_charge",
        "hps_gain_swipe", "system_siri_message")
    val nativeNamedIds = listOf("adaptive_volume", "conversation", "adaptive_strength", "in_case_tone",
        "mic_mode", "press_hold_left", "press_hold_right", "stem_single", "stem_double", "stem_triple")

    val genericChoices = linkedMapOf(
        "volume_swipe_interval" to listOf("choice_default", "choice_longer", "choice_longest"),
        "double_click_interval" to listOf("choice_default", "choice_slower", "choice_slowest"),
        "click_hold_interval" to listOf("choice_default", "choice_shorter", "choice_shortest"),
        "crown_rotation" to listOf("choice_crown_default", "choice_crown_reversed")
    )
    // Retired controls keep their protocol identity but have no App or native editor.
    val visibleGenericChoiceIds = listOf("volume_swipe_interval", "double_click_interval", "click_hold_interval")
    val visibleGenericChoices = visibleGenericChoiceIds.associateWith { genericChoices.getValue(it) }

    data class BoolWire(val member: String, val id: String, val command: Int,
        val defaultOn: Boolean, val readbackOwned: Boolean = true)
    val boolWire = listOf(
        BoolWire("SOFTWARE_MUTE", "software_mute", 0x27, false),
        BoolWire("SLEEP_DETECTION", "sleep_detection", 0x35, false),
        BoolWire("AUTO_ANSWER", "auto_answer", 0x1E, false),
        BoolWire("ONE_BUD_ANC", "one_bud_anc", 0x1B, true, true),
        BoolWire("SIRI_MULTITONE", "siri_multitone", 0x32, true),
        BoolWire("HEARING_ASSIST", "hearing_assist", 0x33, false, true),
        BoolWire("VOLUME_SWIPE", "volume_swipe", 0x25, true),
        BoolWire("HRM", "hrm", 0x30, false),
        BoolWire("PPE", "ppe", 0x37, false),
        BoolWire("ALLOW_OFF", "allow_off", 0x34, true, true),
        BoolWire("DYNAMIC_END_OF_CHARGE", "dynamic_end_of_charge", 0x3B, true),
        BoolWire("HPS_GAIN_SWIPE", "hps_gain_swipe", 0x2F, false),
        BoolWire("SYSTEM_SIRI_MESSAGE", "system_siri_message", 0x3C, false)
    )
    data class ChoiceWire(val member: String, val id: String, val command: Int, val raw: List<Int>)
    val choiceWire = listOf(
        ChoiceWire("DOUBLE_CLICK_INTERVAL", "double_click_interval", 0x17, listOf(0, 1, 2)),
        ChoiceWire("CLICK_HOLD_INTERVAL", "click_hold_interval", 0x18, listOf(0, 1, 2)),
        ChoiceWire("VOLUME_SWIPE_INTERVAL", "volume_swipe_interval", 0x23, listOf(0, 1, 2)),
        ChoiceWire("CROWN_ROTATION", "crown_rotation", 0x1C, listOf(2, 1))
    )
}
