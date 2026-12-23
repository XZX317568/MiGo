package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.FeatureCatalog

/**
 * App 侧用到的「选项类」行的值列表。
 *
 * 阶段 3 起这里存**资源 key**（不是字面文案），渲染时由 MainActivity 解析 ——
 * 通用值列表来自纯 Kotlin [FeatureCatalog]，本表只选择 App 的成员与顺序。
 * 具名编辑流程仍由本界面维护；协议原始取值不属于显示表。
 */
internal object AppChoiceTable {

    /** choice:<id> → 选项资源 key。顺序即 AIDL 的 index。 */
    private val GENERIC: Map<String, List<String>> = listOf(
        "volume_swipe_interval", "double_click_interval", "click_hold_interval"
    ).associateWith { FeatureCatalog.genericChoices.getValue(it) }

    /** 具名选项：名字 → 选项文案（Siri / 聆听模式等跨界面固定词，直接字面量）。 */
    private val NAMED: Map<String, List<String>> = linkedMapOf(
        "mic_mode" to listOf("mic_auto", "mic_always_right", "mic_always_left"),
        "press_hold_left" to listOf("mode_listening", "Siri"),
        "press_hold_right" to listOf("mode_listening", "Siri"),
        "stem_single" to listOf("act_play_pause", "act_next", "act_previous", "Siri", "mode_listening"),
        "stem_double" to listOf("act_play_pause", "act_next", "act_previous", "Siri", "mode_listening"),
        "stem_triple" to listOf("act_play_pause", "act_next", "act_previous", "Siri", "mode_listening")
    )

    /** 通用选择行的值列表 key；id 不认识返回 null（渲染成不可点的静态行）。 */
    fun generic(id: String): List<String>? = GENERIC[id]

    /** 具名选项的值列表 key；名字不认识返回 null。 */
    fun named(name: String): List<String>? = NAMED[name]

    /** 给测试用：两份表的全貌。 */
    fun allGeneric(): Map<String, List<String>> = GENERIC
    fun allNamed(): Map<String, List<String>> = NAMED
}
