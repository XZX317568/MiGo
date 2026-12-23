package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 主页「目录卡」的契约（2026-10-19 layout2 新增）。
 *
 * 用户口径：「收纳进去的功能排布还是不够优雅美观 —— 常用的埋太深、少用的占前排、
 * 卡片太多太空（半页都是只有 1~2 行的卡）」。
 *
 * 落地成两条结构性事实，这一组测试就是它们的守门员：
 *  1. **一页一行**：除 device（宿主名称行）/ listen（内联 hub）/ about（主页页底四行）之外，
 *     每个分区必须恰好出现在 [PAGE_CONTENTS] 里一次 —— 否则那一页在主页上点不到；
 *  2. **顺序 = 使用频率**：`PAGE_CONTENTS` 的键顺序就是目录行的顺序，每行都带一行副标题
 *     （[NAV_SUMMARY]），否则又是一张"光秃秃的目录"。
 *
 * 另外钉住"折叠入口不许回潮"：`MORE_SECTIONS` / `moreSummary()` 这类符号若被加回来，测试红。
 */
class NavigationDirectoryTest {

    /** 不出现在目录里的分区：device=宿主名称行，listen=内联 hub，about=主页页底四行。 */
    private val nonPageSections = setOf("device", "listen", "about")

    private fun repoRoot(): File {
        var dir = File(".").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile ?: break
        return dir
    }

    private fun source(relative: String): String =
        File(repoRoot(), "app/src/main/java/me/hyperpods/bridge/xposed/$relative").readText()

    @Test
    fun everySectionButHomeOnlyOnesIsReachableFromExactlyOnePage() {
        val placed = PAGE_CONTENTS.values.flatten()
        for (section in GROUP_TITLES.keys) {
            if (section in nonPageSections) {
                assertTrue(
                    "分区 $section 只应留在主页/内联，不该再挂到二级页里",
                    section !in placed
                )
                continue
            }
            assertEquals(
                "分区 $section 必须恰好出现在目录的一页里（0 = 点不到，2 = 同一张卡被装两次）",
                1,
                placed.count { it == section }
            )
        }
        assertEquals(
            "目录里出现了 GROUP_TITLES 之外的分区（拼错？）",
            emptyList<String>(),
            placed.filter { it !in GROUP_TITLES.keys }
        )
    }

    @Test
    fun pageTitlesAreIndependentOfTheirPurposeGroups() {
        assertEquals(PAGE_CONTENTS.keys.toList(), NAV_TITLE.keys.toList())
        for ((page, sections) in PAGE_CONTENTS) {
            assertTrue("页面 $page 没有任何分区", sections.isNotEmpty())
            val title = NAV_TITLE[page]
            assertTrue("页面 $page 的标题（=第一个分区的标题）为空，ActionBar 会显示空标题", !title.isNullOrBlank())
        }
        assertEquals("主页目录的入口数 = 页面数", PAGE_CONTENTS.size, PAGE_CONTENTS.keys.count { it in NAV_SUMMARY })
    }

    @Test
    fun everyDirectoryRowCarriesAShortSubtitle() {
        // 阶段 3：NAV_SUMMARY 存资源 key —— 长度/省略号检查改在**资源值**上做
        val zhValues = File(repoRoot(), "app/src/main/res/values").listFiles { f ->
            f.name.startsWith("strings") && f.name.endsWith(".xml")
        }.orEmpty().flatMap { f ->
            Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
                .findAll(f.readText()).map { it.groupValues[1] to it.groupValues[2] }.toList()
        }.toMap()
        assertEquals(
            "NAV_SUMMARY 的键必须与 PAGE_CONTENTS 逐键同序（否则副标题会串行）",
            PAGE_CONTENTS.keys.toList(),
            NAV_SUMMARY.keys.toList()
        )
        for ((page, summary) in NAV_SUMMARY) {
            assertTrue("目录行 $page 的副标题为空（又是一行光秃秃的入口）", summary.isNotBlank())
            val text = zhValues[summary]
            assertTrue("目录行 $page 的副标题 key $summary 在中文资源里不存在", text != null)
            assertTrue(
                "目录行 $page 的副标题「$text」太长（${text?.length} 字，>14 会把行撑成三行）",
                (text?.length ?: 99) <= 14
            )
            assertFalse("目录行 $page 的副标题不能用省略号开头", text?.startsWith("·") == true)
        }
    }

    /** 音频页按顺序容纳聆听与自动播放两张卡；音量轻扫归入控制与手势页。 */
    @Test
    fun tonePageHostsBothCards() {
        assertEquals(listOf("tone", "autoplay", "case"), PAGE_CONTENTS["tone"])
        // 阶段 3：GROUP_TITLES 存资源 key；文案本身由资源守卫（LocalizationParityTest）盯
        assertEquals("review_listening", GROUP_TITLES[PAGE_CONTENTS.getValue("tone").first()])
        assertEquals("section_playback_routing", GROUP_TITLES["autoplay"])
        assertEquals(listOf("control", "stem", "tonevol"), PAGE_CONTENTS["control"])
        assertFalse("Max 的旋钮卡不属于任何支持页面", PAGE_CONTENTS.values.any { "crown" in it })
        assertEquals("row_audio_routing", NAV_TITLE["tone"])
    }

    /**
     * 折叠入口不许回潮：符号层面就把它按住（`MORE_SECTIONS` / `moreSummary()` / `MORE_ENTRY_OFFSET`）。
     * 这三个符号一旦被加回来，"通话/连接 又要点两层"的退化就会静默发生。
     */
    @Test
    fun collapsedEntryDoesNotComeBack() {
        val injector = source("FeatureUiInjector.kt")
        for (symbol in listOf("MORE_SECTIONS", "moreSummary(", "MORE_ENTRY_OFFSET")) {
            assertFalse("FeatureUiInjector 里又出现了 $symbol —— 折叠入口回潮了", injector.contains(symbol))
        }
        val nav = source("NativePreferenceNavigator.kt")
        assertFalse("导航里又建了「更多设置」页", nav.contains("Page(\"more\""))
        assertTrue(
            "升级清理必须保留：老用户页面上那张「更多设置」空卡要靠它摘掉",
            source("NativeFeaturePageSession.kt").contains("dropLegacyEmptyGroup(screen, KEY_MORE)")
        )
    }

    /**
     * 查找页合卡：宿主「铃声查找」「在「查找」中显示」两行并进查找卡 ——
     * 原先它们各自占一张 1 行卡（正是用户说的"半页都是 1~2 行的卡"）。
     * 这条是**源码级**断言：注入链无法离线跑，只能在源码里钉住"确实调了合卡函数"。
     */
    @Test
    fun findPageMergesHostRowsIntoOneCard() {
        val nav = source("NativePreferenceNavigator.kt")
        assertTrue("宿主的 RingFind 行没被合进查找卡", nav.contains("\"RingFind\")?.let { adoptHostRow("))
        assertTrue("宿主的 FindShow 行没被合进查找卡", nav.contains("\"FindShow\")?.let { adoptHostRow("))
        assertTrue(
            "合卡失败必须放回原处（否则那一行会从页面上消失）",
            nav.contains("host row merge failed")
        )
        assertTrue("搬空的宿主分区要隐藏，不能留一张空卡", nav.contains("hiddenHostGroups"))
    }
}
