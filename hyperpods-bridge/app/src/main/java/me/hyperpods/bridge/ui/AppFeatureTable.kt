package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.FeatureCatalog

/**
 * 「这一行依赖哪个能力」——App 侧的纯数据表。
 *
 * 本表只保留 App 的成员清单与顺序；能力事实由纯 Kotlin [FeatureCatalog] 提供，
 * 不加载注入器。显示资格仍由 [AppRowVisibility] 判断，不等同于允许发送命令。
 *
 * 键是 feature 名：通用开关/选项用服务端的 id，具名通道用通道名。
 * 值是 [me.hyperpods.bridge.protocol.Capability] 的枚举名；null/缺席 = 这行**没有**能力映射，
 * 其可见性交给 [AppRowVisibility]（型号未知时不再 default show）。
 */
internal object AppFeatureTable {

    private val CAPABILITY: Map<String, String> = listOf(
        "one_bud_anc", "volume_swipe", "sleep_detection", "hrm", "ppe",
        "volume_swipe_interval", "double_click_interval", "click_hold_interval",
        "hearing_assist", "dynamic_end_of_charge", "in_case_tone", "mic_mode",
        "press_hold_left", "press_hold_right", "stem_single", "stem_double", "stem_triple",
        "adaptive_volume", "conversation", "adaptive_strength", "hearing_aid", "hps_gain_swipe"
    ).associateWith { FeatureCatalog.requirements.getValue(it).name }

    /** feature 名 → 依赖的能力名；null = 没有映射，可见性交给 [AppRowVisibility]。 */
    fun capabilityOf(feature: String): String? = CAPABILITY[feature]

    /**
     * 只有一个设备功能的详情页，入口必须与里面的控件使用同一道能力门控。
     * PPE 是 Pro 3 的媒体音量保护开关，不代表 Pro 2 的降低高音量 ATT 控制已接通。
     */
    fun pageCapabilityOf(page: String?): String? = when (page) {
        "hpp" -> capabilityOf("ppe")
        "hha" -> capabilityOf("hearing_aid")
        else -> null
    }

    /** The local battery reminder remains available for unknown devices; display has its own page. */
    @Suppress("UNUSED_PARAMETER")
    fun batteryPageSupported(
        modelKnown: Boolean,
        modelNumber: String?,
        supportsCapability: (String) -> Boolean
    ): Boolean = true

    /** 给测试看全貌。 */
    fun all(): Map<String, String> = CAPABILITY
}

/**
 * 「这一行到底该不该显示」—— [AppFeatureTable] 里没有能力映射的那些**通用行**的显示策略（纯函数，可单测）。
 *
 * 为什么要有：以前没有映射的行是 `gate == null → 显示`，于是在**型号还没到 / 断连 / 从没见过的号**
 * 时，软件静音、自动接听这类高级设置也会一起露出来 —— 与用户「只展示真实可用的能力」相悖。
 *
 * 规则：
 *   · 有能力映射的行 → 完全按能力判（型号未知 → 能力判 false → 收起）；
 *   · 没有能力映射的通用行 →
 *       - **型号认得**（哪怕能力为空，如 AirPods 1）→ 照旧显示（它有确定的身份，不是"未知"）；
 *       - **型号未知**（空 / 没见过）→ 只留基线行：基础页导航(NAV) / 真实信息(INFO、STATUS) /
 *         系统媒体音量(VOLUME) / 基线动作(reconnect、system_settings、takeover、find_pods)，其余收起。
 *         （find_pods 不依赖型号：目标地址 / route 在运行时实时确认，收掉它会让"查找"页变空白；
 *          它断连时本来就点不动 —— 可见 ≠ 可点，置灰交给 DeviceConfigGate。）
 *
 * 判据只看「型号认不认得」而**不是**「能力集空不空」—— 后者会把已知的 AirPods 1 误当成未知。
 */
internal object AppRowVisibility {

    /**
     * 型号未知时也保留的动作行：
     *   · reconnect / system_settings / takeover —— 连接 / 链路动作；
     *   · find_pods —— 查找耳机**不依赖型号**（目标地址与 route 运行时实时确认），
     *     收掉它会让"查找"页变空白；它断连时本来就被 DeviceConfigGate 置灰，不用靠隐藏；
     *   · patch_widget —— 动的是**本机**（给官方桌面 MAML 打补丁），
     *     跟耳机型号无关；而且"小组件是空的"正是断连时用户最想点它们的时候（2026-10-22 真机踩到）。
     */
    private val BASELINE_ACTIONS = setOf(
        "reconnect", "system_settings", "takeover", "find_pods",
        // 「连接与排障」的三个系统页入口：它们正是"为什么今天不灵"时要点的，
        // 断连/型号未知时收起来等于把用户锁在门外。
        "background_unrestricted", "autostart", "notifications",
        // 官方组件修复和选择已配对设备入口在未确认型号时也可用。
        "patch_widget", "choose_paired_airpods", "compatibility", "diagnostic_report",
        "assistant_root_test", "preference_transfer",
        "support_developer", "check_updates", "open_github"
    )

    /**
     * @param capabilityName 这行的能力映射；null = 没有映射（通用行）
     * @param modelKnown     [me.hyperpods.bridge.protocol.AirPodsModels.isKnown] 的结果
     * @param capabilitySupported 有能力映射时：型号是否支持该能力
     */
    fun visible(
        kindName: String,
        featureName: String?,
        capabilityName: String?,
        modelKnown: Boolean,
        capabilitySupported: Boolean,
        modelNumber: String? = null
    ): Boolean = when {
        featureName == "transparency_tuning" -> modelNumber == "A3049"
        featureName in setOf("heart_rate_sensor", "wired_audio", "crown_rotation") -> false
        featureName == "case_low_battery_alert" -> !modelKnown ||
            AirPodsModels.of(modelNumber.orEmpty()).hasCaseBattery
        capabilityName != null -> capabilitySupported
        modelKnown -> true
        else -> isBaselineRow(kindName, featureName)
    }

    /** 型号未知时还留着的行：导航 / 真实信息 / 系统媒体音量 / 基线动作 / 本地设置开关。 */
    private fun isBaselineRow(kindName: String, featureName: String?): Boolean = when (kindName) {
        "NAV", "INFO", "STATUS", "VOLUME" -> true
        // 本机偏好在型号未知时仍可修改；只有已知且没有充电盒电池的型号才收起提醒。
        "SWITCH" -> featureName in AppFeature.LOCAL_SWITCHES
        "ACTION" -> featureName in BASELINE_ACTIONS
        else -> false
    }
}
