package me.hyperpods.bridge.protocol

/**
 * Which AirPods model is attached, and what it can actually do.
 *
 * The legacy LibrePods table is extended and corrected against Apple's identification/spec pages
 * (docs/model-support.md, checked 2026-10-31). These capabilities let the settings screen
 * hide rows the connected buds would ignore — sending 0x30 (heart rate) to an AirPods 3 does
 * nothing, and showing it anyway just makes the whole page look untrustworthy.
 *
 * Unknown / blank model → [AirPodsModel.UNKNOWN] with **no** capability. 用户口径是「只展示真实可用
 * 的能力」：没有证据（型号还没到，或从没见过的号）就一律收起，等型号到了再露出来 —— 猜一个能力
 * 出来比少显示一行更糟。已知型号则用下面那份手抄集合，**不多推一个能力**。
 */

enum class Capability {
    LISTENING_MODE,
    CONVERSATION_AWARENESS,
    STEM_CONFIG,
    HEAD_GESTURES,
    LOUD_SOUND_REDUCTION,
    /** Personal Protective Equipment (hearing protection) — Pro 3 only. */
    PPE,
    SLEEP_DETECTION,
    HEARING_AID,
    ADAPTIVE_AUDIO,
    ADAPTIVE_VOLUME,
    /** Swipe the stem to change volume (including AirPods 5 wireless-case variant). */
    SWIPE_FOR_VOLUME,
    /** Heart-rate monitoring — Pro 3 only. */
    HRM,
    /** AACP 0x1C; Max only, never a Pro stem gesture. */
    CROWN,
    ONE_BUD_ANC,
    CASE_SPEAKER,
    MIC_SELECTION,
    PRESS_SPEED,
    HEARING_ASSIST,
    OPTIMIZED_CHARGING,
    /** Pro 2/3 can disable Off listening mode via 0x34. Other ANC models always have Off. */
    OFF_MODE_PERMISSION
}

data class AirPodsModel(
    val modelNumbers: List<String>,
    val name: String,
    val capabilities: Set<Capability>,
    val overEar: Boolean = false,
    /** Beats use the shared transport, not the complete AirPods control set. */
    val beats: Boolean = false,
    val singleBattery: Boolean = overEar,
    val hasCaseBattery: Boolean = !singleBattery,
    /** Studio3 has ANC and Off, but no transparency. Other existing mode profiles retain it. */
    val transparency: Boolean = true
) {
    fun supports(capability: Capability): Boolean = capability in capabilities

    fun supportsNoiseMode(mode: Int): Boolean = supports(Capability.LISTENING_MODE) && when (mode) {
        0, 1 -> true
        2 -> transparency
        3 -> supports(Capability.ADAPTIVE_AUDIO)
        else -> false
    }

    fun listeningModeMask(): Int = (0..3).fold(0) { mask, mode ->
        if (supportsNoiseMode(mode)) mask or (1 shl mode) else mask
    }

    companion object {
        /** 型号还不知道 → 一个能力都不放开（见类注释）。 */
        val UNKNOWN = AirPodsModel(emptyList(), "AirPods", emptySet())
    }
}

object AirPodsModels {

    val all: List<AirPodsModel> = listOf(
        AirPodsModel(listOf("A1523", "A1722"), "AirPods 1", setOf(Capability.MIC_SELECTION)),
        AirPodsModel(listOf("A2032", "A2031"), "AirPods 2", setOf(Capability.MIC_SELECTION)),
        AirPodsModel(
            listOf("A2565", "A2564"), "AirPods 3",
            setOf(Capability.MIC_SELECTION, Capability.PRESS_SPEED, Capability.OPTIMIZED_CHARGING)
        ),
        AirPodsModel(
            listOf("A3053", "A3050", "A3054"), "AirPods 4",
            setOf(
                Capability.HEAD_GESTURES,
                Capability.SLEEP_DETECTION,
                Capability.MIC_SELECTION,
                Capability.PRESS_SPEED, Capability.OPTIMIZED_CHARGING
            )
        ),
        AirPodsModel(
            listOf("A3056", "A3055", "A3057"), "AirPods 4 (降噪)",
            setOf(
                Capability.LISTENING_MODE,
                Capability.CONVERSATION_AWARENESS,
                Capability.HEAD_GESTURES,
                Capability.ADAPTIVE_AUDIO,
                Capability.SLEEP_DETECTION,
                Capability.ADAPTIVE_VOLUME,
                Capability.STEM_CONFIG,
                Capability.MIC_SELECTION,
                Capability.PRESS_SPEED,
                Capability.CASE_SPEAKER, Capability.ONE_BUD_ANC, Capability.OPTIMIZED_CHARGING
            )
        ),
        AirPodsModel(
            listOf("A2084", "A2083"), "AirPods Pro",
            setOf(Capability.LISTENING_MODE, Capability.ONE_BUD_ANC, Capability.MIC_SELECTION,
                Capability.PRESS_SPEED, Capability.HEARING_ASSIST, Capability.OPTIMIZED_CHARGING)
        ),
        AirPodsModel(
            listOf("A2931", "A2699", "A2698", "A3047", "A3048", "A3049"),
            "AirPods Pro 2",
            setOf(
                Capability.LISTENING_MODE,
                Capability.CONVERSATION_AWARENESS,
                Capability.STEM_CONFIG,
                Capability.LOUD_SOUND_REDUCTION,
                Capability.SLEEP_DETECTION,
                Capability.HEARING_AID,
                Capability.ADAPTIVE_AUDIO,
                Capability.ADAPTIVE_VOLUME,
                Capability.SWIPE_FOR_VOLUME,
                Capability.HEAD_GESTURES,
                Capability.ONE_BUD_ANC, Capability.CASE_SPEAKER, Capability.MIC_SELECTION,
                Capability.PRESS_SPEED, Capability.HEARING_ASSIST, Capability.OPTIMIZED_CHARGING,
                Capability.OFF_MODE_PERMISSION
            )
        ),
        AirPodsModel(
            listOf("A3063", "A3064", "A3065"), "AirPods Pro 3",
            setOf(
                Capability.LISTENING_MODE,
                Capability.CONVERSATION_AWARENESS,
                Capability.HEAD_GESTURES,
                Capability.STEM_CONFIG,
                Capability.LOUD_SOUND_REDUCTION,
                Capability.PPE,
                Capability.SLEEP_DETECTION,
                Capability.HEARING_AID,
                Capability.ADAPTIVE_AUDIO,
                Capability.ADAPTIVE_VOLUME,
                Capability.SWIPE_FOR_VOLUME,
                Capability.HRM,
                Capability.ONE_BUD_ANC, Capability.CASE_SPEAKER, Capability.MIC_SELECTION,
                Capability.PRESS_SPEED, Capability.HEARING_ASSIST, Capability.OPTIMIZED_CHARGING,
                Capability.OFF_MODE_PERMISSION
            )
        ),
        // Apple identification/specification pages, checked 2026-10-31. See docs/model-support.md.
        // The two AirPods 5 variants both have ANC; only the wireless-case model has volume swipe.
        AirPodsModel(listOf("A3531", "A3532", "A3533"), "AirPods 5",
            setOf(Capability.LISTENING_MODE, Capability.ADAPTIVE_AUDIO,
                Capability.CONVERSATION_AWARENESS, Capability.ADAPTIVE_VOLUME,
                Capability.HEAD_GESTURES, Capability.STEM_CONFIG, Capability.MIC_SELECTION,
                Capability.PRESS_SPEED, Capability.ONE_BUD_ANC, Capability.OPTIMIZED_CHARGING)),
        AirPodsModel(listOf("A3439", "A3440", "A3441"), "AirPods 5 (无线充电盒)",
            setOf(Capability.LISTENING_MODE, Capability.ADAPTIVE_AUDIO,
                Capability.CONVERSATION_AWARENESS, Capability.ADAPTIVE_VOLUME,
                Capability.HEAD_GESTURES, Capability.STEM_CONFIG, Capability.MIC_SELECTION,
                Capability.PRESS_SPEED, Capability.SWIPE_FOR_VOLUME, Capability.CASE_SPEAKER,
                Capability.ONE_BUD_ANC, Capability.OPTIMIZED_CHARGING))
    )

    /** Every model number is claimed by at most one entry. */
    fun of(modelNumber: String): AirPodsModel {
        // Firmware can hand this over with stray whitespace or lower case; without normalising a
        // **known** model would silently degrade to UNKNOWN (now: nothing shown) and the whole page
        // would go blank even though we do know the model.
        val key = modelNumber.trim().uppercase()
        if (key.isEmpty()) return AirPodsModel.UNKNOWN
        return all.firstOrNull { key in it.modelNumbers.map { m -> m.uppercase() } }
            ?: AirPodsModel.UNKNOWN
    }

    fun supports(modelNumber: String, capability: Capability): Boolean =
        of(modelNumber).supports(capability)

    /**
     * 这个型号号是不是我们**认得**的。
     *
     * 注意「认得但能力为空」（AirPods 1 / 2）**算认得** —— 它有确定的身份，不能和「型号还没到 /
     * 从没见过」混为一谈：后者我们才需要把通用行也一起收起（见 AppRowVisibility）。
     */
    fun isKnown(modelNumber: String): Boolean = of(modelNumber) !== AirPodsModel.UNKNOWN
}
