package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.xposed.BOOL_TOGGLE_UI
import me.hyperpods.bridge.xposed.CHOICE_UI
import me.hyperpods.bridge.xposed.GROUP_TITLES
import me.hyperpods.bridge.xposed.KEY_HEARING_AID_CAPABILITY
import me.hyperpods.bridge.xposed.NAMED_CAPABILITY_UI
import me.hyperpods.bridge.protocol.FeatureBaselineContract
import me.hyperpods.bridge.xposed.SEC_TONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * App 界面（Apple 风格那一套）的资源与数据表校验。
 *
 * 为什么值得有这一组：App 的观感全压在两类东西上 —— **资源令牌**（dimens/colors/styles）
 * 与 **feature 名**（app:hpFeature）。这两类写错都**不会编译报错**：
 *   · 颜色漏了深色版     → 晚上白底黑字；
 *   · feature 名拼错     → 那一行永远是死的（点了没反应，也不报错）；
 *   · 页面接不进路由     → 页面文件躺着没人用；
 *   · PAGES 里有、PAGE_TITLES 里没有 → 点进去直接崩（getValue 抛 NoSuchElementException）。
 * 这些在真机上都要一步步点才看得出来，在这里一条命令就能挡住。
 *
 * 注意 JUnit4 的断言是「消息在前」（assertTrue(msg, cond)）。
 */
class AppUiResourceTest {

    // ── 找文件：单测的工作目录是模块目录（app/），仍向上找一层以防万一 ─────────────

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=${System.getProperty("user.dir")}）")
    }

    private fun resDir(name: String) = File(moduleDir(), "src/main/res/$name")

    private fun valuesFile(name: String) = File(resDir("values"), name)

    private fun layoutFiles(): List<File> =
        (resDir("layout").listFiles { f -> f.name.endsWith(".xml") } ?: emptyArray())
            .sortedBy { it.name }

    private fun pageLayoutFiles() = layoutFiles().filter { it.name.startsWith("page_") }

    private fun namesIn(file: File, tag: String): Set<String> =
        Regex("""<$tag name="([^"]+)""").findAll(file.readText()).map { it.groupValues[1] }.toSet()

    // ── 1. feature 名必须都认得，通用开关/选项还要在服务端表里 ───────────────────

    @Test
    fun everyFeatureInLayoutsIsUnderstood() {
        val toggleIds = BOOL_TOGGLE_UI.map { it.id }.toSet()
        val choiceIds = CHOICE_UI.map { it.id }.toSet()
        var seen = 0

        for (file in layoutFiles()) {
            for (m in Regex("""app:hpFeature="([^"]+)""").findAll(file.readText())) {
                val raw = m.groupValues[1]
                seen++
                val parsed = AppFeature.parse(raw)
                assertNotNull("布局 ${file.name} 里的 feature 写法不认识：$raw", parsed)
                when (val p = parsed) {
                    is AppFeature.Toggle -> assertTrue(
                        "$raw 用了服务端 BoolFeature 表里没有的 id（这一行会永远没反应）",
                        p.id in toggleIds
                    )
                    is AppFeature.Choice -> assertTrue(
                        "$raw 用了服务端 ChoiceFeature 表里没有的 id（这一行会永远没反应）",
                        p.id in choiceIds
                    )
                    else -> Unit
                }
            }
        }
        assertTrue("一个 feature 都没扫到，多半是正则或目录找错了", seen > 0)
    }

    /**
     * 每个选项行都必须能拿到值列表 —— 选项从"弹窗"改成"单选页"之后，
     * 值列表为空的表现从"弹窗里什么都没有"变成"进去一个空页面"，更难发现，所以单独钉一条。
     */
    @Test
    fun everyChoiceRowHasOptionLabels() {
        val empty = mutableListOf<String>()
        for (file in layoutFiles()) {
            for (m in Regex("""app:hpFeature="choice:([a-z0-9_]+)"""").findAll(file.readText())) {
                val id = m.groupValues[1]
                val labels = AppChoiceTable.generic(id) ?: AppChoiceTable.named(id)
                if (labels.isNullOrEmpty()) empty += "@@{file.name} 的 choice:@@id"
            }
        }
        assertTrue(
            "这些选项行没有值列表，点进去会是空页：\n" + empty.joinToString("\n"),
            empty.isEmpty()
        )
    }

    // ── 2. 布局里不许写死用户可见文案 ───────────────────────────────────────────

    @Test
    fun layoutsHaveNoHardCodedUserText() {
        val regex = Regex("""android:(text|hint|contentDescription)="([^"]*)""")
        val offenders = mutableListOf<String>()
        for (file in layoutFiles()) {
            for (m in regex.findAll(file.readText())) {
                val value = m.groupValues[2]
                if (value.isNotBlank() && !value.startsWith("@")) {
                    offenders += "${file.name}: android:${m.groupValues[1]}=${value}"
                }
            }
        }
        assertTrue(
            "布局里写死了用户可见文案，必须改成 @string（否则改文案要翻布局、也没法翻译）：\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    // ── 3. 布局引用到的 @string / @dimen 必须真的存在 ────────────────────────────

    @Test
    fun everyStringAndDimenReferenceExists() {
        val strings = resDir("values").listFiles { file -> file.extension == "xml" }
            .orEmpty().flatMap { namesIn(it, "string") }.toSet()
        val dimens = namesIn(valuesFile("dimens.xml"), "dimen")

        val missingStrings = mutableListOf<String>()
        val missingDimens = mutableListOf<String>()
        for (file in layoutFiles()) {
            val text = file.readText()
            for (m in Regex("""@string/([A-Za-z0-9_]+)""").findAll(text)) {
                if (m.groupValues[1] !in strings) missingStrings += "${file.name}: @string/${m.groupValues[1]}"
            }
            for (m in Regex("""@dimen/([A-Za-z0-9_]+)""").findAll(text)) {
                if (m.groupValues[1] !in dimens) missingDimens += "${file.name}: @dimen/${m.groupValues[1]}"
            }
        }
        assertTrue("布局引用了不存在的字符串：\n" + missingStrings.joinToString("\n"), missingStrings.isEmpty())
        assertTrue("布局引用了不存在的度量令牌：\n" + missingDimens.joinToString("\n"), missingDimens.isEmpty())
    }

    /** 轻扫设置只归控制与手势页；依赖同时守住显示和写入，实际状态回放见 UiStatePolishRenderTest。 */
    @Test
    fun swipeControlsHaveOneHomeWithATypedDependency() {
        for (page in listOf("page_sounds.xml", "page_a11y.xml")) {
            assertFalse("$page 不再重复轻扫设置", File(resDir("layout"), page).readText().contains("volume_swipe"))
        }
        val gestures = File(resDir("layout"), "page_gestures.xml").readText()
        assertEquals(1, Regex("app:hpFeature=\"toggle:volume_swipe\"").findAll(gestures).count())
        assertEquals(1, Regex("app:hpFeature=\"choice:volume_swipe_interval\"").findAll(gestures).count())
        assertTrue(gestures.contains("app:hpEnabledBy=\"toggle:volume_swipe\""))
        val row = File(moduleDir(), "src/main/java/me/hyperpods/bridge/ui/IosRow.kt").readText()
        assertEquals("刷新和写入共用依赖判定", 2,
            Regex(Regex.escape("enabledBy?.let(::dependencyEnabled)")).findAll(row).count())
    }

    // ── 4. Apple 度量令牌：这几个值一动，整体观感就走样 ─────────────────────────

    @Test
    fun iosMetricsStayAtAppleValues() {
        val dimens = Regex("""<dimen name="([^"]+)">([^<]+)</dimen>""")
            .findAll(valuesFile("dimens.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2].trim() }

        fun expect(name: String, value: String) =
            assertEquals("Apple 度量令牌 $name 被动过（真机观感会整体走样）", value, dimens[name])

        expect("hp_switch_width", "56dp")          // UISwitch 51x31
        expect("hp_switch_height", "28dp")
        expect("hp_switch_thumb_width", "34dp")
        expect("hp_switch_thumb_height", "24dp")
        expect("hp_pill_radius", "26dp")
        expect("hp_switch_thumb_inset", "2dp")
        // 2026-10-10 按 Apple 官方截图（support.apple.com 108764 那张 iPhone 17 Pro 截图，402pt 宽、
        // 1.455px/pt）实测量出来的：纯标题行 52.6pt、卡片圆角 ≈23pt。
        // 旧值（HIG 的 44pt / 10pt）属于 iOS 18 时代，改回来只需动这两行。
        expect("hp_row_min_height", "52dp")
        expect("hp_card_radius", "24dp")
        expect("hp_segment_height", "32dp")        // UISegmentedControl
        expect("hp_segment_radius", "26dp")
        expect("hp_segment_item_radius", "23dp")
        expect("hp_slider_track", "4dp")           // UISlider
        expect("hp_slider_thumb", "28dp")
        expect("hp_battery_track_width", "24dp")
        expect("hp_battery_track_height", "12dp")
        expect("hp_separator_height", "0.33dp")
        expect("hp_row_subtitle_gap", "3dp")
        // 实测：卡片底→表头字 31pt、表头字→下一张卡 13pt（含 13sp 的 leading，扣除后即这两个值）
        expect("hp_header_top_gap", "24dp")
        expect("hp_header_bottom_gap", "8dp")
        expect("hp_text_body", "17sp")
        expect("hp_text_footnote", "13sp")
        expect("hp_text_section_header", "13sp")
        // 头图上的电量图形与 Ⓛ/Ⓡ 徽章（2026-10-11 按官方截图实测）：
        //   官方 iPhone 头图的电量外框含凸头 36×15pt（apple-main-screen.png，内部绿条 29×10）——
        //   比列表里那枚 24×12 大一档，所以头图单独一套；徽章 = 官方 iPad 截图上的 17px ÷ 1.4389 px/pt ≈ 12pt 圆。
        expect("hp_hero_battery_width", "30dp")
        expect("hp_hero_battery_height", "30dp")
        expect("hp_hero_badge_size", "12dp")
        // 一只耳机那一列的宽：要放得下「Ⓛ 100%」（徽章 12 + 间距 5 + 17sp 的 100% ≈38 ≈ 55），取 58
        expect("hp_hero_bud_col_width", "58dp")
        assertTrue("度量令牌命名必须统一 hp_ 前缀", dimens.keys.all { it.startsWith("hp_") })
    }

    // ── 5. 每个语义色都要有深色版（漏一个就是晚上白底黑字）──────────────────────

    @Test
    fun everyColorTokenHasADarkCounterpart() {
        val light = namesIn(valuesFile("colors.xml"), "color")
        val dark = namesIn(File(resDir("values-night"), "colors.xml"), "color")
        assertTrue("这些颜色只在浅色里定义：${light - dark}", (light - dark).isEmpty())
        assertTrue("这些颜色只在深色里定义：${dark - light}", (dark - light).isEmpty())
    }

    // ── 6. 页面：文件、路由、标题三者必须一一对上 ───────────────────────────────

    @Test
    fun everyPageLayoutIsRoutedAndTitled() {
        val src = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val pagesBlock = blockOf(src, "PAGES: Map<String, Int> = linkedMapOf")
        val titlesBlock = blockOf(src, "PAGE_TITLES: Map<String, Int> = mapOf")
        val consts = Regex("""const val ([A-Z_]+) = "([^"]+)""").findAll(src)
            .associate { it.groupValues[1] to it.groupValues[2] }

        fun resolve(raw: String): String {
            val token = raw.trim().trim('"')
            return consts[token] ?: token
        }

        val pageIds = Regex("""([A-Za-z_][A-Za-z0-9_]*|"[a-z0-9_]+")\s+to\s+R\.layout\.(page_[a-z0-9_]+)""")
            .findAll(pagesBlock).map { resolve(it.groupValues[1]) to it.groupValues[2] }.toList()
        val titleIds = Regex("""([A-Za-z_][A-Za-z0-9_]*|"[a-z0-9_]+")\s+to\s+R\.string\.""")
            .findAll(titlesBlock).map { resolve(it.groupValues[1]) }.toSet()

        val layoutNames = pageLayoutFiles().map { it.name.removeSuffix(".xml") }.toSet()
        assertEquals(
            "页面布局与 PAGES 必须一一对应（少了=死页面，多了=路由指向不存在的布局）",
            layoutNames,
            pageIds.map { it.second }.toSet()
        )
        // 上面那条集合相等已经能拦住本轮这两处改动，这里再点名一次，报错时一眼看出是哪一轮的约定：
        assertTrue(
            "PAGES 里必须有 version（2026-10-11 主页「关于」段的「版本 ›」要能点进去）",
            pageIds.any { it.second == "page_version" }
        )
        assertTrue(
            "PAGES must route extension settings to More",
            pageIds.any { it.first == "more" && it.second == "page_more" }
        )
        assertTrue(
            "「版本」页必须有导航栏标题，否则点进去 titleRes 为 null 会被直接 return（白屏）",
            "version" in titleIds
        )

        val home = consts["PAGE_HOME"]
        assertEquals(
            "PAGE_TITLES 必须覆盖除主页外的每个页面（缺一个就是运行时 NoSuchElementException）",
            pageIds.map { it.first }.toSet() - home,
            titleIds
        )

        val declared = pageIds.map { it.first }.toSet()
        for (layout in layoutNames) {
            val text = File(resDir("layout"), "$layout.xml").readText()
            for (m in Regex("""app:hpPage="([^"]+)""").findAll(text)) {
                assertTrue("布局 $layout 指向了不存在的页面：${m.groupValues[1]}", m.groupValues[1] in declared)
            }
        }
    }

    /** 取 `header(...)` 那对最外层括号之间的文本。 */
    private fun blockOf(src: String, header: String): String {
        val start = src.indexOf(header)
        assertTrue("MainActivity 里找不到 $header", start >= 0)
        val open = src.indexOf('(', start)
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return src.substring(open + 1, i)
                }
            }
        }
        throw AssertionError("$header 的括号不配对")
    }

    // ── 7a. 能力表：哪些行会因为"型号不支持"而消失 ─────────────────────────────

    /**
     * 两端分别符合冻结基线；不能只比较共同来源的两个投影，否则公共目录写错也会通过。
     */
    @Test
    fun capabilityTablesMatchFrozenContract() {
        val injected = linkedMapOf<String, String>()
        for (item in BOOL_TOGGLE_UI) item.capability?.let { injected[item.id] = it }
        for (item in CHOICE_UI) item.capability?.let { injected[item.id] = it }
        injected["hearing_aid"] = KEY_HEARING_AID_CAPABILITY
        // 没有服务端 id 的具名行（个性化音量 / 对话感知 / 自适应音频强度）：注入侧单独一张表，
        // 合进来一起比，才拦得住"两边各漏一条"。
        injected.putAll(NAMED_CAPABILITY_UI)
        assertEquals("注入侧成员和能力保持", FeatureBaselineContract.appRequirements, injected)
        assertEquals("App 成员和能力保持", FeatureBaselineContract.appRequirements, AppFeatureTable.all())
    }

    /**
     * 没有服务端 id 的通用行（adaptive_volume / conversation / adaptive_strength）以前 App 侧
     * **没有能力映射** —— 于是在不支持它们的型号上也照样显示。补齐后逐个钉住，并把键存在性也钉住。
     */
    @Test
    fun namedRowsNowCarryTheirCapability() {
        assertEquals("ADAPTIVE_VOLUME", AppFeatureTable.capabilityOf("adaptive_volume"))
        assertEquals("CONVERSATION_AWARENESS", AppFeatureTable.capabilityOf("conversation"))
        assertEquals("ADAPTIVE_AUDIO", AppFeatureTable.capabilityOf("adaptive_strength"))
        for (key in listOf("adaptive_volume", "conversation", "adaptive_strength")) {
            assertTrue("能力表里的键 $key 不是真实 feature 名", key in AppFeature.NAMED)
        }
    }

    @Test
    fun capabilityNamesAndKeysAreReal() {
        val knownCapabilities = Capability.entries.map { it.name }.toSet()
        val knownFeatures = BOOL_TOGGLE_UI.map { it.id } + CHOICE_UI.map { it.id } + AppFeature.NAMED
        for ((feature, capability) in AppFeatureTable.all()) {
            assertTrue(
                "能力表里的 $capability 不是 Capability 枚举成员（会被当成「支持」，永远挡不住）",
                capability in knownCapabilities
            )
            assertTrue(
                "能力表里的键 $feature 不对应任何 feature（这一行永远不会被藏）",
                feature in knownFeatures
            )
        }
        // 兜底规则：型号未知 / 空白 → 不支持任何能力（只展示真实可用的能力，不再 default show）
        assertFalse("型号未知时必须收起", AirPodsModels.of("").supports(Capability.HRM))
        assertFalse("型号空白时也必须收起", AirPodsModels.of("   ").supports(Capability.HRM))
        assertTrue("AirPods Pro 2 有聆听模式", AirPodsModels.of("A3049").supports(Capability.LISTENING_MODE))
        assertFalse("AirPods Pro 2 不该有心率监测", AirPodsModels.of("A3049").supports(Capability.HRM))
        assertTrue("AirPods Pro 3 应该有心率监测", AirPodsModels.of("A3063").supports(Capability.HRM))
    }

    // ── 7g. 无障碍页的官方术语与位置（Apple 使用手册）─────────────────────────

    /**
     * 出处：Apple 自己的手册
     *   · iPhone 使用手册「调整 AirPods 设置」（guide/iphone/adjust-airpods-settings-iph345efe861）：
     *     Press Speed / Press and Hold Duration / Noise Cancellation with One AirPod / Tone Volume
     *   · AirPods 手册（guide/airpods/dev68116dd52）：同样是「设置 > 辅助功能 > AirPods」下的这几项
     * 所以：三个行名要用官方的中文叫法；「单耳降噪」属于无障碍页，不属于主页的噪声控制。
     */
    @Test
    fun accessibilityTermsAndPlacementMatchAppleGuides() {
        assertEquals("Press Speed", "按下速度", stringValue("row_double_click_interval"))
        assertEquals("Press and Hold Duration", "按住时长", stringValue("row_click_hold_interval"))
        // 2026-10-11：官方 iPad 截图（ipad-10）的分区标题逐字是「提示声音量」（旧写法「提示音音量」已废）
        assertEquals("Tone Volume", "提示声音量", stringValue("row_chime_volume"))
        val a11y = File(moduleDir(), "src/main/res/layout/page_a11y.xml").readText()
        val home = File(moduleDir(), "src/main/res/layout/page_home.xml").readText()
        assertTrue("「单耳降噪」应在无障碍页（官方手册列在 设置 > 辅助功能 > AirPods）", a11y.contains("toggle:one_bud_anc"))
        assertTrue("它不该留在主页的噪声控制里", !home.contains("toggle:one_bud_anc"))
    }

    // ── 7f. 对话增强的位置（官方截图 + 102663）───────────────────────────────

    /**
     * Apple 官方听力健康截图（docs/apple-ref/apple-hearing-health.png）里只有
     * 听力保护 / 听力辅助 / 听力测试；「对话增强」不在这儿 —— 官方 102663 把它归在「耳机调节」，
     * 那是辅助功能那一套。放错位置不会编译报错，只会让这一页与官方结构不符。
     */
    @Test
    fun onlyIncompleteHealthWorkflowsMoveIntoExperiments() {
        val a11y = File(moduleDir(), "src/main/res/layout/page_a11y.xml").readText()
        val experiments = File(moduleDir(), "src/main/res/layout/page_experiments.xml").readText()
        assertTrue("对话增强保留普通设置入口", a11y.contains("toggle:hearing_assist"))
        assertTrue("已有听力保护设置保留无障碍入口", a11y.contains("""app:hpPage="hpp""""))
        assertFalse(a11y.contains("""app:hpPage="hha""""))
        assertFalse(experiments.contains("toggle:hearing_assist"))
        assertFalse(experiments.contains("""app:hpPage="hpp""""))
        assertTrue(experiments.contains("toggle:hrm"))
        assertTrue("听力辅助实验仍可进入", experiments.contains("""app:hpPage="hha""""))
        assertTrue("局限与用途在同组说明", experiments.contains("@string/experimental_health_detail"))
    }

    @Test
    fun hearingPageGateMatchesItsActualControl() {
        // page_hha 现在有两个控件：助听器开关 + 轻扫调节环境声放大（nativeui30 从「手势」页搬来）。
        // 两者都必须与详情页的门控（HEARING_AID）一致 —— 少一条就是"页面上留了个够不着的开关"。
        for ((page, features) in mapOf(
            "hpp" to listOf("ppe"),
            "hha" to listOf("hearing_aid", "hps_gain_swipe")
        )) {
            val layout = File(resDir("layout"), "page_$page.xml").readText()
            val control = Regex("""app:hpFeature="(?:toggle|switch):([^"]+)"""")
                .findAll(layout).map { it.groupValues[1] }.toList()
            assertEquals("详情页门控必须跟随实际控件，不能留下空入口", features, control)
            for (feature in features) {
                assertEquals(
                    "「$feature」的能力必须与详情页门控（$page）一致",
                    AppFeatureTable.capabilityOf(feature),
                    AppFeatureTable.pageCapabilityOf(page)
                )
            }
        }
        assertEquals("基础导航不受听力功能门控影响", null, AppFeatureTable.pageCapabilityOf("more"))
    }

    // ── 7e. 均衡器页照官方改成曲线图 ─────────────────────────────────────────

    /**
     * apple.com 官方图（docs/apple-ref/apple-eq-official.jpg）里的均衡器是**一条曲线 + 三个可拖节点**，
     * 不是三个横滑杆。结构退化（又变回滑杆）不会编译报错，只会让这一页悄悄不像官方 —— 所以钉住。
     */
    @Test
    fun equalizerPageUsesTheOfficialCurveGraph() {
        val layout = File(moduleDir(), "src/main/res/layout/page_eq.xml").readText()
        assertTrue("均衡器页要用 IosEqGraph（官方是曲线图）", layout.contains("IosEqGraph"))
        assertTrue("不该再有三个滑杆行", !layout.contains("slider:eq_"))
        // 官方英文原文："AirPods are designed and engineered by Apple…" —— 中文逐字是「设计并研发」，
        // 此前写成「设计制造」；这里只钉开头，后半句由 AppleIpadRefTest 逐字钉全。
        assertTrue("官方那句说明要在页面上", stringValue("eq_official_note")!!.startsWith("AirPods 由 Apple 设计并研发"))
    }

    // ── 7d. 噪声控制四段的顺序与文案（照官方主页截图）─────────────────────────

    /**
     * Apple 官方主页截图上，噪声控制从左到右是 Off / Transparency / Adaptive / Noise Cancellation。
     * 顺序错了不会编译报错，但"以假乱真"就没了 —— 而且 mode 值本身没错，只是排列，最容易被人无意改回去。
     */
    @Test
    fun noiseControlOrderAndLabelsMatchApple() {
        val src = File(moduleDir(), "src/main/java/me/hyperpods/bridge/ui/IosSegmented.kt").readText()
        val calls = Regex("""addSegment\(NoiseMode\.(\w+), R\.drawable\.(\w+), R\.string\.(\w+)\)""")
            .findAll(src).map { it.groupValues[1] to it.groupValues[3] }.toList()
        assertEquals(
            "噪声控制四段的顺序必须照官方截图：关闭 → 通透模式 → 自适应 → 降噪",
            listOf("OFF" to "mode_off", "TRANSPARENCY" to "mode_transparency", "ADAPTIVE" to "mode_adaptive", "NOISE_CANCELLATION" to "mode_anc"),
            calls
        )
        assertEquals("Apple 用长名「通透模式」", "通透模式", stringValue("mode_transparency"))
        assertEquals("关", "关闭", stringValue("mode_off"))
        assertEquals("降噪", "降噪", stringValue("mode_anc"))
        assertEquals("自适应", "自适应", stringValue("mode_adaptive"))
    }

    @Test
    fun homeDoesNotDuplicateTheInlineAdaptiveStrengthEditor() {
        val home = File(resDir("layout"), "page_home.xml").readText()
        assertFalse(home.contains("rowAdaptiveStrength"))
        assertFalse(home.contains("slider:adaptive_strength"))
        // Mounted editor ownership, known/unknown visibility and adaptive selection are
        // executed against the actual shared control in SettingsUiSnapshotReplayTest.
    }

    // ── 7c. 官方文案：抄自 Apple 支持文档/截图，钉住防漂 ─────────────────────────

    private fun stringValue(name: String): String? =
        Regex("""<string name="${name}">([\s\S]*?)</string>""")
            .find(valuesFile("strings.xml").readText())?.groupValues?.get(1)

    /**
     * 这些串是**从 Apple 官方材料里抄来的**（存在 docs/apple-ref/README.md 里，带出处）：
     *   · 支持页 108764（截图 + 文档）：小节叫「音频与路径」，按住页的选项是「聆听模式 / Siri」，
     *     三种模式的副标题与那句脚注都是原文。
     * 抄错/被改掉都不会编译报错，只会让"一比一"悄悄失真，所以在这里钉住。
     */
    @Test
    fun officialAppleWordingIsPinned() {
        // 阶段 3：GROUP_TITLES 存资源 key —— 官方叫法钉在资源值上，注入侧钉"指向哪条资源"
        assertEquals("review-01：声音页第一组是聆听体验", "review_listening", GROUP_TITLES[SEC_TONE])
        assertEquals("用户 2026-11-17 录屏：官方目录名", "音频与路径", stringValue("sec_sounds"))
        assertEquals(
            "苹果的语音助手就叫 Siri（官方文档原文：选择「Siri」）",
            listOf("mode_listening", "Siri"),
            AppChoiceTable.named("press_hold_left")
        )
        assertEquals("三种模式的副标题是官方截图上的原文", "允许外部声音", stringValue("mode_transparency_ios_sub"))
        assertEquals("三种模式的副标题是官方截图上的原文", "动态调整外部噪声", stringValue("mode_adaptive_ios_sub"))
        assertEquals("三种模式的副标题是官方截图上的原文", "阻隔外部声音", stringValue("mode_anc_ios_sub"))
        assertEquals("脚注也是官方截图上的原文", "按住耳机柄可在所选的聆听模式之间切换。", stringValue("footer_controls_gestures"))
        assertEquals("按住页的小节标题", "聆听模式", stringValue("sec_listening_modes"))
        // 104979（将自适应音频功能与 AirPods 搭配使用）正文里的三个官方叫法
        assertEquals("官方叫「个性化音量」（104979）", "个性化音量", stringValue("row_adaptive_volume"))
        assertEquals("官方叫「对话感知」（104979）", "对话感知", stringValue("row_conversation"))
        assertEquals("官方叫「自适应音频」（104979，强度是我们给滑杆加的描述词）", "自适应音频强度", stringValue("row_adaptive_strength"))

        // 2026-10-15 nativeui30 删掉了「数码旋钮方向」那一行（AirPods Max 独有，Max 不在型号表里），
        // 所以这里不再钉它的文案 —— 协议命令 0x1C 与 Capability.CROWN 都还在，只是没有 UI 消费者。
        // 取而代之钉住这一轮新命名的那一行：协议 0x2F 从「手势」页搬进听力辅助页时的标题。
        assertEquals("0x2F 的标题（去掉与实验页名重复的后缀）", "轻扫调节环境声放大", stringValue("row_hps_gain_swipe"))

        // 跨面一致性：同一个设置，App 资源与注入侧的表必须同名（两处各写一份文案是有意的设计，
        // 但"名字分家"就是 bug —— 2026-10-10 自查发现「单耳降噪」曾经两边不一样）。
        for ((appRes, injectedId) in listOf("row_one_bud_anc" to "one_bud_anc", "row_hearing_assist" to "hearing_assist")) {
            assertEquals(
                "App 的 $appRes 与注入侧 $injectedId 的名字必须一致",
                BOOL_TOGGLE_UI.first { it.id == injectedId }.title,
                appRes
            )
        }
        assertEquals("模式列表标题用官方长/短写法：通透模式", "通透模式", stringValue("mode_transparency_ios"))
        assertEquals("模式列表标题：自适应", "自适应", stringValue("mode_adaptive_ios"))
        assertEquals("模式列表标题：降噪", "降噪", stringValue("mode_anc_ios"))
        // 120850（听力保护）与 108764（自动人耳检测）正文里的官方叫法
        assertEquals("官方叫「听力保护」（120850）", "听力保护", stringValue("row_ppe"))
        assertEquals("官方叫「自动人耳检测」，且明确属于「音频与路径」页（108764）", "自动人耳检测", stringValue("row_ear_detection"))
        // 102663「使用 AirPods Pro 上的『对话增强』」；120992 的功能名（zh-tw 标题）是「助听器」功能
        assertEquals("官方叫「对话增强」（102663）", "对话增强", stringValue("row_hearing_assist"))
        assertEquals("官方截图里这一行叫 Hearing Assistance（听力辅助），副标题是状态", "听力辅助", stringValue("row_hearing_aid"))
        assertEquals("准确描述现有开关能力，不承诺完整验配", "听力辅助开关", stringValue("row_hearing_aid_switch"))
        assertEquals(
            "同一个设置在注入侧也必须同名（两处各写一份文案，靠这条断言不让它们分家）",
            "row_hearing_assist",
            BOOL_TOGGLE_UI.first { it.id == "hearing_assist" }.title
        )
    }

    // ── 7b. 按住切换的聆听模式位掩码 ────────────────────────────────────────────

    /**
     * 位值写错不会编译报错，只会让"按住"在真机上少切一种模式 —— 所以钉住位值与"至少两个"的规则。
     * 位值来源：AIDL `getLongPressNoiseModes` 的注释（bit0=关闭 0x01、bit1=降噪 0x02、bit2=通透 0x04、bit3=自适应 0x08）。
     */
    @Test
    fun listeningModeMaskBitsAreTheDocumentedOnes() {
        assertEquals(0x01, ListeningModeMask.OFF)
        assertEquals(0x02, ListeningModeMask.ANC)
        assertEquals(0x04, ListeningModeMask.TRANSPARENCY)
        assertEquals(0x08, ListeningModeMask.ADAPTIVE)

        val mask = ListeningModeMask.TRANSPARENCY or ListeningModeMask.ANC
        assertTrue("通透+降噪 应当是 2 个", ListeningModeMask.count(mask) == 2)
        assertTrue("通透已选", ListeningModeMask.has(mask, ListeningModeMask.TRANSPARENCY))
        assertTrue("自适应未选", !ListeningModeMask.has(mask, ListeningModeMask.ADAPTIVE))

        assertTrue("两个里再取消一个就会只剩一个 → 必须拒绝", !ListeningModeMask.canDisable(mask, ListeningModeMask.ANC))
        val three = mask or ListeningModeMask.ADAPTIVE
        assertTrue("三个里取消一个仍然合法", ListeningModeMask.canDisable(three, ListeningModeMask.ANC))
        assertEquals("取消后应该真的少一位", 2, ListeningModeMask.count(ListeningModeMask.with(three, ListeningModeMask.ANC, false)))
        assertEquals("置位一位就是多一位", 1, ListeningModeMask.count(ListeningModeMask.with(0, ListeningModeMask.ANC, true)))
        assertEquals(
            "四种全选就是 4 位",
            4,
            ListeningModeMask.count(
                ListeningModeMask.OFF or ListeningModeMask.ANC or
                    ListeningModeMask.TRANSPARENCY or ListeningModeMask.ADAPTIVE
            )
        )
    }

    // ── 7. App 侧的选项表必须与注入侧逐字一致（含顺序）──────────────────────────

    // ── 7h. 内联单选的行序与选项（官方 iPad 截图逐字；标题在 AppChoiceTable，不在这几行 XML 里）──

    /**
     * 无障碍 / 音频与路径 三组内联单选（`IosOptionRow`，XML 里**只有 id、没有标题**）的选项文案。
     *
     * 官方图（ipad-09/10 与 ipad-04）逐字：
     *   · 按下速度 → 默认 / 较慢 / 最慢
     *   · 按住时长 → 默认 / **较短 / 最短**（此前误抄成「较慢/最慢」，本轮改正）
     *   · 轻扫等待时间 → 默认 / 较长 / 最长
     * 顺序即 AIDL 的 index，乱了会把「最短」写成别的值 —— 所以顺序也钉。
     */
    @Test
    fun inlineChoiceOptionsMatchTheOfficialIpadScreenshots() {
        assertEquals(
            "按下速度的选项（ipad-09）——阶段 3 起表里存资源 key",
            listOf("choice_default", "choice_slower", "choice_slowest"),
            AppChoiceTable.generic("double_click_interval")
        )
        assertEquals(
            "按住时长的选项（ipad-09，本轮从「较慢/最慢」改成「较短/最短」）",
            listOf("choice_default", "choice_shorter", "choice_shortest"),
            AppChoiceTable.generic("click_hold_interval")
        )
        assertEquals(
            "轻扫等待时间的选项（ipad-10）",
            listOf("choice_default", "choice_longer", "choice_longest"),
            AppChoiceTable.generic("volume_swipe_interval")
        )
        // 与注入侧逐字同源（两处各写一份文案是有意的设计，但名字/顺序不许分家）
        for (id in listOf("double_click_interval", "click_hold_interval", "volume_swipe_interval")) {
            assertEquals(
                "App 的 $id 选项必须与注入侧 CHOICE_UI 逐字同序",
                CHOICE_UI.first { it.id == id }.options,
                AppChoiceTable.generic(id)
            )
        }
        // 4 组内联行在布局里只有 id：宿主按这些 id 去找行，id 拼错就是"点了没反应"
        val inlineIds = mapOf(
            "page_a11y.xml" to listOf(
                "a11yOptPress0", "a11yOptPress1", "a11yOptPress2",
                "a11yOptHold0", "a11yOptHold1", "a11yOptHold2"
            )
        )
        for ((file, ids) in inlineIds) {
            val text = File(moduleDir(), "src/main/res/layout/$file").readText()
            val missing = ids.filter { !text.contains("@+id/$it") }
            assertTrue("$file 里缺这些内联单选行的 id（宿主要靠它们找行）：$missing", missing.isEmpty())
        }
    }

    @Test
    fun choiceTablesMatchFrozenContract() {
        val injected = CHOICE_UI.associate { it.id to it.options }
        val app = AppChoiceTable.allGeneric()
        val expected = FeatureBaselineContract.visibleGenericChoices
        assertEquals("App 选项固定契约", expected, app)
        assertEquals("注入侧选项固定契约", expected, injected)
        assertEquals("App 成员顺序", expected.keys.toList(), app.keys.toList())
        assertEquals("注入侧成员顺序", expected.keys.toList(), injected.keys.toList())
        assertTrue(
            "App 侧多出来的具名选项没有对应实现：${AppChoiceTable.allNamed().keys}",
            AppChoiceTable.allNamed().keys.all { it in AppFeature.CHOICES }
        )
    }
}
