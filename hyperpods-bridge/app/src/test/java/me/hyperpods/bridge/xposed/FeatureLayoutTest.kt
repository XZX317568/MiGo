package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 布局表（分区 + 行序）的一致性校验。
 *
 * 为什么值得测：`ROW_LAYOUT` 是"哪一行落在哪张卡、第几位"的唯一事实来源，但它只是数据表 ——
 * 写错一个 id、新加开关忘了落位、两张卡共用一个 order，**编译都不报错**，
 * 只会在真机上表现成"某一行不见了 / 顺序乱"，而那要装机才看得见。
 * 改布局时先跑这一组，比装一次机快得多。
 *
 * 2026-10-11：布局改成**逐段照 Apple 官方 iPad 截图**（docs/apple-ref/ipad-01…10）。
 * 2026-10-19 layout2（用户口径「收纳进去的功能排布不够优雅美观」）：
 *   · 「更多设置」折叠段取消 —— 通话 / 连接 各占主页目录一行（见 [PAGE_CONTENTS]）；
 *   · 「音量控制」从「音频与路径」段拆成同页第二张卡（[SEC_TONE_VOL]）。
 * 2026-10-29 a11ycards1（用户选「无障碍页分两张卡」）：
 *   · 「听力健康」三行从「无障碍」段拆成同页第二张卡（`hearing`），无障碍卡回到 ≤5 行。
 *
 * 注意 JUnit4 的断言是「消息在前」（assertTrue(msg, cond)），别按 kotlin.test 的顺序写。
 */
class FeatureLayoutTest {

    private val sections = GROUP_TITLES.keys.toList()
    private val layout = ROW_LAYOUT

    /**
     * 不要求"至少 2 行"的分区：
     *  · device —— 只有名称行（重命名由原生那一行接管时连这行都不建）；
     *  · listen —— 官方那段里其余项要么 AIDL 跑不通、要么用户明确不做，只剩 hub 一行
     *    （理由写在 [FeatureUiInjector.ROW_LAYOUT]）。
     */
    private val rowless = listOf("device", "listen") // strength lives inside the mode icon
    // 充电保留一个独立项目；健康实验有三行，不能再使用单行分区例外。
    private val oneRowOfficialSections = setOf("case")

    /**
     * 官方**整页镜像**段：官方把这一整页的行放在一页里（ipad-03/04「音频与路径」），
     * 结构就要求这张卡长 —— 所以不套用"≤5 行"的紧凑规则，改成钉住行数。
     */
    private val officialPageRowCounts = emptyMap<String, Int>()

    /** 段内按键序取出（真实渲染顺序）。 */
    private fun sectionKeys(section: String): List<String> =
        layout.entries.filter { it.value.first == section }
            .sortedBy { it.value.second }
            .map { it.key }

    @Test
    fun everyTableRowHasASlot() {
        for (item in BOOL_TOGGLE_UI) {
            val key = toggleKey(item.id)
            assertTrue("开关 ${item.id} 没有落位（漏进 ROW_LAYOUT）", layout.containsKey(key))
        }
        for (item in CHOICE_UI) {
            val key = choiceKey(item.id)
            assertTrue("选项 ${item.id} 没有落位（漏进 ROW_LAYOUT）", layout.containsKey(key))
        }
    }

    /**
     * 反向断言（只读审查 M4）：只验"表里的开关都落了位"是**单向**的 ——
     * 把某行的 key 拼错（`hyperpods_toggle_on_bud_anc`）或把某个 id 从 BOOL_TOGGLE_UI 里删掉而表里留着，
     * 段内编号仍然连续，测试照样绿，可那一行永远不会出现在设置页里。
     */
    @Test
    fun layoutTableMatchesCodeExactly() {
        val expected = (
            BOOL_TOGGLE_UI.map { toggleKey(it.id) } +
                CHOICE_UI.map { choiceKey(it.id) } +
                FIXED_ROW_KEYS
            ).sorted()
        assertEquals(
            "ROW_LAYOUT 必须与代码真正会建的行一一对应（多 = 幽灵行；少 = 某行永远不出现）",
            expected,
            layout.keys.sorted()
        )
        assertEquals("FIXED_ROW_KEYS 自身不能重复", FIXED_ROW_KEYS.size, FIXED_ROW_KEYS.distinct().size)
        assertFalse("Max 的旋钮分区不能重新进入目录", "crown" in GROUP_TITLES || "crown" in SECTION_APPLE_SOURCE)
        assertFalse("退役旋钮行不能继续生成", layout.keys.any { "crown" in it } || CHOICE_UI.any { it.id == "crown_rotation" })
        assertEquals("头部动作与按压映射同卡，保持两行顺序",
            listOf("hyperpods_stem_actions", "hyperpods_head_gestures"), sectionKeys("stem"))
    }

    @Test
    fun sectionsExistAndRowOrdersAreUnique() {
        val bySection = layout.entries.groupBy({ it.value.first }, { it.value.second })
        for ((section, orders) in bySection) {
            val sorted = orders.sorted()
            assertEquals(
                "同一张卡（$section）里的行序不能重复，重复就会出现顺序随机（实测 $sorted）",
                sorted.size,
                sorted.distinct().size
            )
            // 每段一张卡：段内 100 起连续，肉眼可读，也方便加行
            assertEquals(
                "分区 $section 的行序应从 100 起连续（实测 $sorted）",
                (100 until 100 + sorted.size).toList(),
                sorted
            )
        }
    }

    @Test
    fun cardsStaySmallAndNoOrphanCard() {
        for (section in sections) {
            val n = layout.values.count { it.first == section }
            val cap = officialPageRowCounts[section] ?: 5
            assertTrue("分区 $section 有 $n 行 —— 超过 $cap 行就又是一坨了", n <= cap)
            if (section in rowless || section in oneRowOfficialSections) continue
            assertTrue("分区 $section 只有 $n 行，单独一张卡不好看，应并进相邻分区", n >= 2)
        }
        // 例外只对"官方段只剩 1 行"成立 —— 别让它变成万能豁免
        for (s in oneRowOfficialSections) {
            assertTrue("单行例外 $s 不在 GROUP_TITLES 里，例外已失效", s in GROUP_TITLES.keys)
            assertEquals(
                "单行例外 $s 只对【官方段只剩 1 行】成立，实测有 ${layout.values.count { it.first == s }} 行",
                1,
                layout.values.count { it.first == s }
            )
        }
    }

    /**
     * 分区顺序 = **Apple 官方 iPad 截图**上的动线（ipad-01/02 主页）：
     *   名称 → 聆听模式 → 音频与路径（+ 同页的音量控制）→ 控制与手势 → 无障碍（+ 同页的听力健康）
     *   → 电池 → 查找 → 关于，之后是我们自有的通话 / 连接。
     * 顺序改动必须有截图依据 —— 这条断言就是"改动要有明确理由"的落点。
     */
    @Test
    fun appleOrderIsPinned() {
        assertEquals(
            "分区顺序照官方 iPad 截图（ipad-01/02：电池在查找之前）；自有两段排在官方段之后",
            listOf(
                "device", "listen", "tone", "autoplay", "case", "control", "stem", "tonevol",
                "a11y", "hearing", "adv", "find", "connect", "call", "assistant", "presentation", "health", "about"
            ),
            sections
        )
    }

    /** 分区标题逐字照官方（官方没有标题的那张：device 是 null）。 */
    @Test
    fun officialSectionTitlesArePinned() {
        val official = listOf(
            "device", "listen", "tone", "autoplay", "case", "control", "tonevol", "a11y", "hearing", "adv", "find", "about"
        )
        assertEquals(
            mapOf(
                "device" to null,
                // 阶段 3：GROUP_TITLES 存资源 key（文案在资源里，中英由 LocalizationParityTest 守）
                "listen" to "sec_listening_modes",
                "tone" to "review_listening",
                "autoplay" to "section_playback_routing",
                "case" to "section_sound_prompts",
                "tonevol" to "review_swipe",
                "control" to "sec_press_hold",
                "a11y" to "sec_a11y",
                "hearing" to "sec_hearing_health",
                "adv" to "section_battery_care",
                "find" to "sec_find",
                "about" to "sec_about"
            ),
            official.associateWith { GROUP_TITLES[it] }
        )
        assertEquals("native_health_experimental_title", GROUP_TITLES["health"])
        assertEquals(
            "自有段标题（Apple 页里没有这两段；「手势」段在 nativeui30 已取消，其行各归其位）",
            listOf("review_calls", "sec_connectivity"),
            listOf(GROUP_TITLES["call"], GROUP_TITLES["connect"])
        )
        assertEquals(
            "SectionAppleSourceTest 之外再钉一次：这些段的出处必须标 Apple",
            official,
            SECTION_APPLE_SOURCE.filterValues { it.startsWith("Apple：") }.keys.toList()
        )
    }

    /**
     * 「音频与路径」段的行序 = 官方 108764 那一页（ipad-03/04）：
     * 个性化音量 → 对话感知 → 均衡器 → 自动人耳检测 → 麦克风 → 入睡时暂停媒体 → 启用充电盒声音。
     * 官方这段里的"降低高音量 / 空间音频"跑不通，一律不建。
     * 2026-10-19 layout2：末尾的「音量控制」两项拆到同页第二张卡（见下面的 tonevol 测试）。
     */
    @Test
    fun audioRoutingSectionFollowsTheOfficialPage() {
        assertEquals(
            listOf(
                "hyperpods_adaptive_volume",
                "hyperpods_conversation",
                "hyperpods_equalizer"
            ),
            sectionKeys("tone")
        )
        assertEquals(listOf("hyperpods_ear_detection", "hyperpods_mic_mode", "hyperpods_toggle_sleep_detection"), sectionKeys("autoplay"))
    }

    /**
     * 「音量轻扫」保留开关与等待时间两行，和按住耳机、按压与头部动作一起归入「控制与手势」。
     * [PAGE_CONTENTS] 必须保持这三张卡的顺序，音量轻扫不再挂到音频页。
     */
    @Test
    fun volumeControlIsItsOwnCardInTheSamePage() {
        assertEquals(
            listOf("hyperpods_toggle_volume_swipe", "hyperpods_choice_volume_swipe_interval"),
            sectionKeys("tonevol")
        )
        assertEquals(
            "review-01：音量轻扫只属于控制与手势",
            listOf("control", "stem", "tonevol"),
            PAGE_CONTENTS["control"]
        )
        assertTrue("tonevol 不该出现在别的页里", PAGE_CONTENTS.filterValues { "tonevol" in it }.size == 1)
    }

    /**
     * 「无障碍」段的行序 = 官方 ipad-09/10：按下速度 → 按住时长 → 一只 AirPod 入耳时使用降噪
     * → 提示声音量（官方另三项：关闭降低高音量 / 音频无障碍设置 / 跟随 iPad，均不做），
     * 末尾补一行「对话增强」（102663 归在耳机调节 = 辅助功能，Apple 放在系统"音频与视觉"）。
     * 听力健康三行 2026-10-29 起在同页第二张卡里（见下一条）。
     */
    @Test
    fun accessibilitySectionFollowsTheOfficialPage() {
        assertEquals(
            listOf(
                "hyperpods_choice_double_click_interval",
                "hyperpods_choice_click_hold_interval",
                "hyperpods_toggle_one_bud_anc",
                "hyperpods_chime_volume"
            ),
            sectionKeys("a11y")
        )
    }

    /** Ordinary conversation boost and volume protection stay in Accessibility.
     * Incomplete hearing-aid and sensor workflows have a separate experimental entry.
     */
    @Test
    fun ordinaryHearingSettingsKeepTheirAccessibilityCard() {
        assertEquals(
            listOf("hyperpods_toggle_hearing_assist", "hyperpods_toggle_ppe"),
            sectionKeys("hearing")
        )
        assertEquals(
            "hearing 必须挂在「无障碍」这一页里（同页第二张卡），无障碍卡在前",
            listOf("a11y", "hearing"),
            PAGE_CONTENTS["a11y"]
        )
        assertTrue("hearing 不该出现在别的页里", PAGE_CONTENTS.filterValues { "hearing" in it }.size == 1)
        assertTrue("听力健康不许变回独立页（用户 2026-10-15 口径）", "hearing" !in PAGE_CONTENTS.keys)
    }

    /** 官方页底那张「关于」是 型号名称 / 型号 / 序列号 / 版本（ipad-02），不是固件版本打头。 */
    @Test
    fun aboutSectionFollowsTheOfficialCard() {
        assertEquals(
            listOf(
                "hyperpods_about_name",
                "hyperpods_about_model",
                "hyperpods_about_serial",
                "hyperpods_about_firmware"
            ),
            sectionKeys("about")
        )
    }

    @Test
    fun rowKeysAreOurs() {
        for (key in layout.keys) {
            assertTrue("行 key $key 少了 hyperpods_ 前缀", key.startsWith("hyperpods_"))
        }
    }

    /**
     * 2026-10-19 layout2：**「更多设置」折叠段已整卡取消**。
     *
     * 用户口径：「收纳进去的功能排布还是不够优雅美观 —— 常用的埋太深、卡片太多太空」。
     * 所以先把"复古"路径钉死：`more` 不再是一个分区、也不再有折叠摘要函数；
     * 通话 / 连接必须作为**目录行**出现在 [PAGE_CONTENTS] 里（见 NavigationDirectoryTest）。
     */
    @Test
    fun moreEntryCardIsGone() {
        assertTrue("more 不该再是 GROUP_TITLES 里的分区", "more" !in GROUP_TITLES.keys)
        assertTrue("more 不该再出现在任何页面里", PAGE_CONTENTS.values.none { "more" in it })
        assertTrue("通话必须作为独立页面出现", "call" in PAGE_CONTENTS)
        assertTrue("连接必须作为独立页面出现", "connect" in PAGE_CONTENTS)
        // 这两段的行数没变，只是从"折叠页里 6 行"变成"目录里各 1 行入口"
        assertEquals(listOf("hyperpods_toggle_auto_answer", "hyperpods_toggle_software_mute"), sectionKeys("call"))
        assertEquals(listOf("hyperpods_toggle_siri_multitone", "hyperpods_toggle_system_siri_message"), sectionKeys("assistant"))
        assertEquals(2, layout.values.count { it.first == "connect" })
    }

    @Test
    fun batteryPageKeepsCaseAlertsAndExperimentalHealthHasItsOwnEntry() {
        assertEquals(listOf("adv"), PAGE_CONTENTS["adv"])
        assertEquals(listOf("health"), PAGE_CONTENTS["experiments"])
        assertEquals("native_experiments_title", NAV_TITLE["experiments"])
        assertEquals(listOf("hyperpods_toggle_dynamic_end_of_charge", "hyperpods_toggle_case_low_battery_alert"), sectionKeys("adv"))
        assertEquals(listOf("hyperpods_in_case_tone"), sectionKeys("case"))
        assertEquals(listOf("presentation"), PAGE_CONTENTS["presentation"])
        assertEquals(listOf("hyperpods_toggle_lid_popup_enabled", "hyperpods_toggle_lid_island_enabled"), sectionKeys("presentation"))
        assertEquals(listOf("hyperpods_hearing_aid", "hyperpods_toggle_hps_gain_swipe", "hyperpods_toggle_hrm"), sectionKeys("health"))
        assertEquals("native_experimental_hrm_detail", BOOL_TOGGLE_UI.first { it.id == "hrm" }.summary)
    }

    /**
     * 目录页的顺序 = **使用频率**（2026-10-19 用户口径「常用的埋太深、少用的占前排」）：
     * 官方三段在前，我们自有的通话 / 连接紧随其后，电池与查找按官方压尾。
     */
    @Test
    fun directoryOrderIsFrequencyFirst() {
        assertEquals(
            listOf("tone", "control", "a11y", "adv", "find", "connect", "call", "presentation", "experiments"),
            PAGE_CONTENTS.keys.toList()
        )
        // 通话 / 连接原先要 2 层（更多设置 → 页），现在必须是 1 层可达
        assertEquals("核心、设备维护、命名扩展各自成卡，且每页恰好一次", PAGE_CONTENTS.keys.toList(),
            NAV_DIRECTORY_GROUPS.values.flatten())
        assertEquals(listOf("tone", "control", "a11y"), NAV_DIRECTORY_GROUPS["core"])
        assertEquals(listOf("adv", "find"), NAV_DIRECTORY_GROUPS["care"])
        assertEquals(listOf("connect", "call", "presentation", "experiments"), NAV_DIRECTORY_GROUPS["extensions"])
    }
}
