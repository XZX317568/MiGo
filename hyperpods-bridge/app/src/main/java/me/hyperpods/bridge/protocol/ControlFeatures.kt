/*
 * HyperPods control feature definitions.
 * Connection / control patterns derived from LibrePods AirPodsService + AACPManager (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 */
package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.bluetooth.AACPManager

/**
 * One of the many single-byte AACP on/off settings.
 *
 * Every one of them has the same wire format (`0x01` on, `0x02` off) and the same
 * explicit-write, headset-owned lifecycle, so they live in one table instead of a dozen near-identical
 * getters/setters. Adding the next LibrePods toggle is one line here.
 *
 * @param id       stable string id, what the AIDL clients speak
 * @param prefKey  SharedPreferences key
 * @param cmd      AACP control command identifier
 * @param defaultOn legacy display fallback; never evidence of a current-session report
 * @param readbackOwned shared headset settings that are read on reconnect rather than restored
 *   from a host's potentially stale preference. Only an explicit toggle writes these settings.
 */
enum class BoolFeature(
    val id: String,
    val prefKey: String,
    val cmd: AACPManager.Companion.ControlCommandIdentifiers,
    val defaultOn: Boolean,
    val readbackOwned: Boolean = true
) {
    SOFTWARE_MUTE("software_mute", "software_mute", AACPManager.Companion.ControlCommandIdentifiers.SOFTWARE_MUTE_CONFIG, false),
    SLEEP_DETECTION("sleep_detection", "sleep_detection", AACPManager.Companion.ControlCommandIdentifiers.SLEEP_DETECTION_CONFIG, false),
    AUTO_ANSWER("auto_answer", "auto_answer", AACPManager.Companion.ControlCommandIdentifiers.AUTO_ANSWER_MODE, false),
    ONE_BUD_ANC("one_bud_anc", "one_bud_anc", AACPManager.Companion.ControlCommandIdentifiers.ONE_BUD_ANC_MODE, true, readbackOwned = true),
    SIRI_MULTITONE("siri_multitone", "siri_multitone", AACPManager.Companion.ControlCommandIdentifiers.SIRI_MULTITONE_CONFIG, true),
    HEARING_ASSIST("hearing_assist", "hearing_assist", AACPManager.Companion.ControlCommandIdentifiers.HEARING_ASSIST_CONFIG, false, readbackOwned = true),
    VOLUME_SWIPE("volume_swipe", "volume_swipe", AACPManager.Companion.ControlCommandIdentifiers.VOLUME_SWIPE_MODE, true),
    HRM("hrm", "hrm", AACPManager.Companion.ControlCommandIdentifiers.HRM_STATE, false),
    PPE("ppe", "ppe", AACPManager.Companion.ControlCommandIdentifiers.PPE_TOGGLE_CONFIG, false),
    /**
     * Lets 关闭 join the listening modes. Used to be hard-coded on for every reconnect,
     * which quietly overrode whatever the user picked elsewhere; now it is theirs.
     */
    ALLOW_OFF("allow_off", "allow_off", AACPManager.Companion.ControlCommandIdentifiers.ALLOW_OFF_OPTION, true, readbackOwned = true),

    /**
     * Dynamic End of Charge — Apple's 「优化电池充电」: holds the buds at 80% to slow ageing
     * (support.apple.com/zh-cn/119912: "缩短…处于满电状态的时间，从而减缓电池老化").
     * It is **on by default** on the AirPods themselves. Readback supplies the current value;
     * reconnect never restores a saved phone value.
     * LibrePods sends it as a plain Boolean, i.e. 0x01 on / 0x02 off.
     */
    DYNAMIC_END_OF_CHARGE(
        "dynamic_end_of_charge",
        "dynamic_end_of_charge",
        AACPManager.Companion.ControlCommandIdentifiers.DYNAMIC_END_OF_CHARGE,
        true
    ),

    /**
     * Swipe the stem to adjust amplification (LibrePods calls it HPS Gain Swipe).
     * No public implementation exists for this one — it is an enum entry only — so the value
     * follows the convention every other on/off command uses (0x01 / 0x02) and it is **not**
     * pushed unless the user flips it. Worst case it does nothing.
     */
    HPS_GAIN_SWIPE(
        "hps_gain_swipe",
        "hps_gain_swipe",
        AACPManager.Companion.ControlCommandIdentifiers.HPS_GAIN_SWIPE,
        false
    ),

    /** System Siri message — pairs with the existing 语音助手多音 switch. Same reasoning. */
    SYSTEM_SIRI_MESSAGE(
        "system_siri_message",
        "system_siri_message",
        AACPManager.Companion.ControlCommandIdentifiers.SYSTEM_SIRI_MESSAGE_CONFIG,
        false
    );

    companion object {
        fun byId(id: String): BoolFeature? = entries.firstOrNull { it.id == id }
    }
}

/**
 * One of the single-byte settings that take a small fixed set of values instead of on/off.
 *
 * The value ranges come from LibrePods' control_commands.md (extracted from an iOS 19.1 beta
 * Bluetooth stack); only the index is persisted, so a later firmware range change stays contained.
 *
 * @param values protocol values in the order the UI shows them
 */
enum class ChoiceFeature(
    val id: String,
    val prefKey: String,
    val cmd: AACPManager.Companion.ControlCommandIdentifiers,
    val values: IntArray,
    val defaultIndex: Int
) {
    DOUBLE_CLICK_INTERVAL(
        "double_click_interval",
        "double_click_interval",
        AACPManager.Companion.ControlCommandIdentifiers.DOUBLE_CLICK_INTERVAL,
        intArrayOf(0x00, 0x01, 0x02),
        0
    ),
    CLICK_HOLD_INTERVAL(
        "click_hold_interval",
        "click_hold_interval",
        AACPManager.Companion.ControlCommandIdentifiers.CLICK_HOLD_INTERVAL,
        intArrayOf(0x00, 0x01, 0x02),
        0
    ),
    VOLUME_SWIPE_INTERVAL(
        "volume_swipe_interval",
        "volume_swipe_interval",
        AACPManager.Companion.ControlCommandIdentifiers.VOLUME_SWIPE_INTERVAL,
        intArrayOf(0x00, 0x01, 0x02),
        0
    ),
    /**
     * Crown/dial rotation direction. Not a "0x01 on / 0x02 off" flag but a choice.
     *
     * Max-only UI and send guards share ModelFeaturePolicy. Index 0 sends default (2),
     * index 1 sends reversed (1), matching upstream control_commands.md.
     */
    CROWN_ROTATION(
        "crown_rotation",
        "crown_rotation",
        AACPManager.Companion.ControlCommandIdentifiers.CROWN_ROTATION_DIRECTION,
        intArrayOf(0x02, 0x01),
        0
    );

    fun valueAt(index: Int): Int? = values.getOrNull(index)

    fun indexOfRaw(raw: Int): Int? = values.indexOf(raw).takeIf { it >= 0 }

    companion object {
        fun byId(id: String): ChoiceFeature? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Shared AACP settings that some firmware accepts writes for but never reports back.
 * UI may show [BoolFeature.defaultOn] for the matching write-only toggles instead of a
 * permanent "未读取" placeholder; readback-capable settings stay honest when unknown.
 */
internal val writeOnlySettings: Set<String> = setOf(
    "mic_mode", "press_hold_left", "press_hold_right", "long_press_modes",
    "auto_answer", "software_mute", "in_case_tone", "siri_multitone", "allow_off", "ppe",
    "hrm", "system_siri_message", "in_case_tone_volume", "dynamic_end_of_charge", "hps_gain_swipe",
    "eq_enabled", "eq_low", "eq_mid", "eq_high"
)

