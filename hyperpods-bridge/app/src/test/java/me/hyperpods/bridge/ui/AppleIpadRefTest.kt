package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * App 这一轮「1:1 还原 Apple」的**证据守卫**：逐行行序 + 分区标题 + 脚注逐字。
 *
 * 底稿是 `docs/apple-ref/ipad-ref.md`（10 张官方 iPad 设置页截图的逐页行表，1 px = 1 pt）。
 * 为什么需要它：行序 / 分区归属 / 脚注是**最容易悄悄走样**的东西 ——
 *   · 换两行顺序（按下速度 ↔ 按住时长）不会编译报错，只是"不像官方"；
 *   · 脚注抄错一个字（「设计制造」→「设计并研发」）同上是静默的；
 *   · 页脚注被塞进卡片里 / 分区标题被当成普通行，也都编译得过。
 * 这些在真机上要逐页放大截图才能看出来，在这里一条命令就能挡住。
 *
 * 平台差异：自动摘戴说明采用已实现的精确播放器暂停/恢复合同，配置入口接检测与修复；
 * 它们由4b单独钉住。官方表继续做「逐字一致 + 回查底稿」，不把平台说明冒充Apple原文。
 *
 * 两个实现要点（都是踩过的坑）：
 *   1. **按子节点出现顺序**解析（递归前序遍历 DOM），不靠 `getElementsByTagName` 的顺序假设；
 *   2. 内联单选卡（soundsOptSwipe* / a11yOptPress* / a11yOptHold* / a11yOptSwipe*）在 XML 里
 *      **只有 id、没有标题**（标题由 `ui/AppChoiceTable.kt` 在宿主里 bind）—— 所以这 4 组
 *      按元素各算 3 行，key 取 id；无标题无 id 的那条滑杆 key 取 `app:hpFeature`。
 *
 * 纪律：每条断言**先证明解析到了足够多的东西**（下界），再比对内容 ——
 * 解析失败（选错文件 / 正则不吃注释 / DOM 没走进去）必须表现为红，而不是"看起来通过"。
 */
class AppleIpadRefTest {

    // ── 找文件 ────────────────────────────────────────────────────────────────

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=${System.getProperty("user.dir")}）")
    }

    /** 仓库根 = app → 模块 → 仓库根（与 PreviewSpecMatchesSourcesTest 同一算法）。 */
    private fun repoRoot(): File = moduleDir().parentFile!!.parentFile!!

    private fun layout(fileName: String) = File(moduleDir(), "src/main/res/layout/$fileName")

    private fun officialRefDoc() = File(repoRoot(), "docs/apple-ref/ipad-ref.md")

    // ── 解析 ──────────────────────────────────────────────────────────────────

    private val strings: Map<String, String> by lazy {
        File(moduleDir(), "src/main/res/values").listFiles { file ->
            file.name.startsWith("strings") && file.extension == "xml"
        }.orEmpty().flatMap { file ->
            Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
                .findAll(file.readText()).map { it.groupValues[1] to unescapeXml(it.groupValues[2]) }.toList()
        }.toMap()
    }

    private fun unescapeXml(raw: String): String = raw
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    /** 一个页面解析出来的三种"顺序敏感"的东西。 */
    private data class PageContent(
        val rows: List<String>,          // 行的身份：@string 名 / android:id / app:hpFeature
        val headers: List<Pair<String, String>>,  // 分区标题：串名 → 文案
        val footers: List<Pair<String, String>>,  // 脚注：串名 → 文案
        val footersInsideCards: List<String>,     // 被塞进 IosCard 里的脚注（官方是卡外兄弟节点）
        val elements: Int
    )

    /** 递归前序收集元素 —— 保证 document order，且不依赖任何库的排序行为。 */
    private fun collect(element: Element, out: MutableList<Element>) {
        var child: Node? = element.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val e = child as Element
                out += e
                collect(e, out)
            }
            child = child.nextSibling
        }
    }

    private fun parsePage(fileName: String): PageContent {
        val file = layout(fileName)
        assertTrue("找不到布局 $fileName（${file.path}）", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
            .newDocumentBuilder().parse(file)
        val all = mutableListOf<Element>()
        collect(doc.documentElement, all)
        // 根标签对不上 = 解析到的不是我们要的那个布局（页面下界另见 rowLowerBounds）
        val isScrollRoot = doc.documentElement.tagName.endsWith("NestedScrollView")
        val isHomeFloatingRoot = fileName == "page_home.xml" &&
            doc.documentElement.tagName == "FrameLayout" &&
            all.any { it.tagName.endsWith("NestedScrollView") && it.getAttribute("android:id") == "@+id/pageScroll" }
        assertTrue(
            "$fileName 的根标签是 ${doc.documentElement.tagName}，不像一个页面布局 —— 解析多半走错了文件",
            isScrollRoot || isHomeFloatingRoot
        )
        assertTrue("$fileName 一个子元素都没解析到 —— DOM 解析失效", all.size >= 3)

        val rows = mutableListOf<String>()
        val headers = mutableListOf<Pair<String, String>>()
        val footers = mutableListOf<Pair<String, String>>()
        val footersInsideCards = mutableListOf<String>()

        for (e in all) {
            when (e.tagName.substringAfterLast('.')) {
                // 行（含只有 id 的内联单选行、分段控件、均衡器曲线）
                "IosRow", "IosOptionRow", "IosSegmented", "IosEqGraph" -> rows += rowKey(e)

                "TextView" -> {
                    val text = e.getAttribute("android:text")
                    val name = refName(text)
                    when {
                        e.getAttribute("android:tag") == "hp_header" ->
                            headers += name to (strings[name] ?: text)
                        e.getAttribute("style").contains("SectionFooter") -> {
                            footers += name to (strings[name] ?: text)
                            val parent = e.parentNode
                            if (parent is Element && parent.tagName.endsWith("IosCard")) {
                                footersInsideCards += name
                            }
                        }
                    }
                }
            }
        }
        return PageContent(rows, headers, footers, footersInsideCards, all.size)
    }

    /** `@string/foo` → `foo`；干脆是字面量 → `literal:…`（让"写死文案"也变成可读的失败信息）。 */
    private fun refName(raw: String): String = when {
        raw.startsWith("@string/") -> raw.removePrefix("@string/")
        raw.isEmpty() -> "<none>"
        else -> "literal:$raw"
    }

    /** 行的身份：优先 @string 标题名，其次 android:id，再次 app:hpFeature（无标题滑杆那条）。 */
    private fun rowKey(e: Element): String {
        val title = e.getAttribute("app:hpTitle")
        val id = e.getAttribute("android:id")
        val feature = e.getAttribute("app:hpFeature")
        return when {
            title.startsWith("@string/") -> title.removePrefix("@string/")
            title.isNotEmpty() -> "literal:$title"
            id.isNotEmpty() -> id.substringAfter('/')
            feature.isNotEmpty() -> feature
            else -> "anonymous:" + e.tagName.substringAfterLast('.')
        }
    }

    // ── 期望：官方行序（依据 docs/apple-ref/ipad-ref.md 的逐页行表）──────────────

    /**
     * 主页：名称 → 聆听模式（分段控件 + 自适应强度）→ 音量 → 音频与路径/控制与手势/无障碍
     * → 电池/查找 → 关于（型号名称/型号/序列号/版本）。
     * ⚠ 2026-10-15 用户口径：听力健康收进无障碍（官方听力健康页的 听力保护 / 听力辅助 / 脚注 / 蓝链
     *   都挪到 page_a11y），**主页不再重复这一段**，所以这里不再列 row_ppe / row_hearing_aid。
     * 依据 ipad-ref §2.1 + §2.2。
     */
    private val homeOfficial = listOf(
        "segNoise", "rowVolume",
        "row_audio_routing", "row_controls_gestures", "sec_a11y",
        "sec_battery", "sec_find"
    )

    /**
     * 阶段 2C：主页官方段**之前**的自有内容 —— 系统增强未解锁横幅（授权后运行时 GONE）。
     * 它是纯自有功能（Apple 没有），不进官方行序表，单独钉住防止有人把它挪进官方段。
     */
    private val homeSelfHead = emptyList<String>()

    /** 主页最底那段我们**自有**的功能（Apple 没有）：官方行序之外，单独钉，不混进上面那份。 */
    private val homeSelfTail = listOf(
        "product_connections_title", "row_call_enhancement", "system_display_title",
        "product_device_info", "help_settings_title"
    )

    /** 音频与路径：依据 ipad-ref §2.3 + §2.4（跳过我们协议跑不通的「降低高音量 / 空间音频」）。 */
    private val soundsOfficial = listOf(
        "row_adaptive_volume", "row_conversation", "row_equalizer",
        "row_ear_detection",
        // HyperPods-only recovery row, visible only when the free ear host needs setup.
        "ear_playback_setup_title", "row_mic", "row_sleep_detection", "row_in_case_tone"
    )

    /**
     * 控制与手势：依据 ipad-ref §2.5（官方该页其余项不做）。
     * nativeui30 起还有「按压操作」三行 —— Apple 界面里没有这一节（它的耳机柄按压是固定的），
     * 但那是我们真能控制的能力，按"按真实用途归类"落在这一页（见 nativeui30 记录）。
     * 仅保留非 Max AirPods 控件；未验收的头部手势入口在实验功能中保留。
     */
    private val gesturesOfficial = listOf(
        // productpolish1: head gestures remain reachable from Experiments until accepted.
        "row_side_left", "row_side_right",
        "row_stem_single", "row_stem_double", "row_stem_triple",
        "row_volume_swipe", "row_volume_swipe_interval"
    )

    /**
     * 无障碍：依据 ipad-ref §2.9 + §2.10。
     * 三组内联单选各按元素算 3 行（XML 里只有 id，标题在 AppChoiceTable）；
     * 提示声音量那条滑杆没有标题也没有 id，身份取 `app:hpFeature`。
     */
    private val a11yOfficial = listOf(
        "a11yOptPress0", "a11yOptPress1", "a11yOptPress2",
        "a11yOptHold0", "a11yOptHold1", "a11yOptHold2",
        "row_one_bud_anc", "slider:chime_volume",
        // Ordinary controls retain their readback path; the incomplete hearing-aid
        // workflow and sensor switches are reached through Experiments.
        "row_hearing_assist", "row_ppe"
    )

    /**
     * 听力辅助页（nativeui30 起有两行）：助听器开关 + 轻扫调节环境声放大。
     * 依据：官方听力健康截图（Hearing Assistance → 助听器）与 120992；第二行是协议 0x2F，
     * 2026-10-15 从「手势」页按真实用途搬来（见 docs/native-ui-evidence/nativeui30-reorg.md）。
     */
    private val hhaOfficial = listOf("row_hearing_aid_switch", "row_hps_gain_swipe")

    /** 均衡器：依据 ipad-ref §2.8（推荐 / 自定义 → 官方说明 → 曲线 → 还原）。 */
    private val eqOfficial = listOf("eqOptRecommended", "eqOptCustom", "eqGraph", "btn_reset")

    /** 版本页：依据 ipad-ref §2.2（官方 iPad 截图上这一页只有「固件版本」一行）。 */
    private val versionOfficial = listOf("row_firmware_version")

    private val officialRows: Map<String, List<String>> = linkedMapOf(
        "page_home.xml" to homeOfficial,
        "page_sounds.xml" to soundsOfficial,
        "page_gestures.xml" to gesturesOfficial,
        "page_a11y.xml" to a11yOfficial,
        "page_hha.xml" to hhaOfficial,
        "page_eq.xml" to eqOfficial,
        "page_version.xml" to versionOfficial
    )

    /** 解析下界：**先**用它们证明"真的解析到了东西"，再比对内容。 */
    private val rowLowerBounds: Map<String, Int> = mapOf(
        "page_home.xml" to 12,        // 官方段本身 16 行；低于 12 一定是解析失效
        "page_sounds.xml" to 6,
        "page_gestures.xml" to 2,
        "page_a11y.xml" to 8,
        "page_hha.xml" to 2,
        "page_eq.xml" to 3,
        "page_version.xml" to 1
    )

    // ── 1. 官方行序 ───────────────────────────────────────────────────────────

    @Test
    fun officialRowOrderMatchesTheIpadReference() {
        val problems = mutableListOf<String>()
        var parsedRows = 0

        for ((page, expected) in officialRows) {
            val content = parsePage(page)
            parsedRows += content.rows.size

            // ① 先证明解析没失效（下界），再比对 —— 否则"解析到 0 行"会伪装成通过
            val lower = maxOf(rowLowerBounds.getValue(page), expected.size)
            if (content.rows.size < lower) {
                problems += "$page 只解析出 ${content.rows.size} 行（下界 $lower）——解析多半失效，不是内容错"
                continue
            }

            // ② 官方那一段必须逐行同序
            val selfHead = if (page == "page_home.xml") homeSelfHead else emptyList()
            val actual = content.rows.drop(selfHead.size).take(expected.size)
            if (actual != expected) problems += "$page 官方行序不符：\n${diff(expected, actual)}"

            // ③ 主页：官方段前只有横幅、之后只有自有的那 4 行（防止自有页混进官方行序里而不被发现）
            if (page == "page_home.xml") {
                if (content.rows.take(selfHead.size) != selfHead) {
                    problems += "page_home.xml 官方段之前的自有行应为 $selfHead，实际 ${content.rows.take(selfHead.size)}"
                }
                val tail = content.rows.drop(selfHead.size + expected.size)
                if (tail != homeSelfTail) {
                    problems += "page_home.xml 官方段之后应当只剩自有 4 行：\n${diff(homeSelfTail, tail)}"
                }
            } else if (content.rows.size > expected.size) {
                problems += "$page 比官方行序多出 ${content.rows.drop(expected.size)}（官方之外的行要么删掉、要么写进期望并说明）"
            }
        }

        assertTrue("7 个设置页面一共只解析出 $parsedRows 行，守卫本身失效了", parsedRows >= 39)
        assertEquals("官方行序必须逐行一致（改坏了不会编译报错，只会悄悄不像官方）：", emptyList<String>(), problems)
    }

    @Test
    fun headGesturesRemainReachableFromExperiments() {
        assertFalse(parsePage("page_gestures.xml").rows.contains("head_title"))
        assertEquals(1, parsePage("page_experiments.xml").rows.count { it == "head_title" })
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(layout("page_experiments.xml"))
        val rows = document.getElementsByTagName("me.hyperpods.bridge.ui.IosRow")
        val head = (0 until rows.length).map { rows.item(it) as Element }
            .single { it.getAttribute("app:hpTitle") == "@string/head_title" }
        assertEquals("nav", head.getAttribute("app:hpKind"))
        assertEquals("head_gestures", head.getAttribute("app:hpPage"))
    }

    private fun diff(expected: List<String>, actual: List<String>): String {
        val sb = StringBuilder()
        sb.append("  期望(").append(expected.size).append("): ").append(expected).append('\n')
        sb.append("  实际(").append(actual.size).append("): ").append(actual).append('\n')
        for (i in 0 until maxOf(expected.size, actual.size)) {
            val e = expected.getOrNull(i) ?: "<缺>"
            val a = actual.getOrNull(i) ?: "<缺>"
            if (e != a) {
                sb.append("  第一个不同在第 ").append(i + 1).append(" 行：期望 ").append(e).append("，实际 ").append(a)
                break
            }
        }
        return sb.toString()
    }

    // ── 2. 分区标题名（逐字照官方截图）──────────────────────────────────────────

    @Test
    fun sectionHeaderNamesAreTheOfficialChineseOnes() {
        val expected = linkedMapOf(
            "sec_listening_modes" to "聆听模式",   // ipad-01 分段控件的分区标题
            "sec_press_speed" to "按下速度",       // ipad-09
            "sec_hold_duration" to "按住时长",     // ipad-09
            "sec_noise_control" to "噪声控制",     // ipad-10
            "sec_chime_volume" to "提示声音量",    // ipad-10（旧写法「提示音音量」已废）
            "sec_volume_control" to "音量控制",    // ipad-04 / ipad-10
            "sec_about" to "关于",                 // ipad-02
            "sec_press_hold" to "按住 AirPods",    // ipad-05
            // 2026-10-15：sec_health（独立「听力健康」页的标题）随该段并入无障碍页而删除；
            // 2026-10-29 a11ycards1：无障碍页里听力那张卡补回小标题，用新名字 sec_hearing_health
            // （apple-hearing-health.png 那一组的名字），不是把独立页加回来。
            "sec_hearing_health" to "听力健康"
        )
        val actual = expected.keys.associateWith { strings[it] ?: "<缺>" }
        assertEquals("分区标题必须逐字照官方中文：", expected, actual)
    }

    /** 每个页面上"哪些字符串被当作分区标题、按什么顺序出现"。 */
    private val officialHeaders: Map<String, List<String>> = linkedMapOf(
        // 2026-10-15：主页不再有「听力健康」标题（那段并进无障碍页）
        "page_home.xml" to listOf("聆听模式", "音量", "扩展功能"),
        "page_sounds.xml" to listOf("聆听体验", "播放与音频路径", "声音提示"),
        // 「按压操作」不是官方截图上的小节（Apple 的按压是固定的），但它现在就在这一页上，
        // 按顺序钉住 —— 免得它再被搬走或改名而没人发现。
        "page_gestures.xml" to listOf("按住 AirPods", "按压操作", "音量轻扫"),
        "page_hha.xml" to listOf("听力辅助"),
        "page_a11y.xml" to listOf("按下速度", "按住时长", "噪声控制", "提示声音量", "听力健康"),
        "page_eq.xml" to emptyList(),
        "page_version.xml" to emptyList()
    )

    @Test
    fun sectionHeadersAppearOnTheRightPagesInTheRightOrder() {
        val problems = mutableListOf<String>()
        for ((page, expected) in officialHeaders) {
            val content = parsePage(page)
            val actual = content.headers.map { it.second }
            if (actual != expected) problems += "$page 分区标题（tag=hp_header）不符：\n${diff(expected, actual)}"
        }
        assertEquals("分区标题的页归属与顺序：", emptyList<String>(), problems)
        val gestures = parsePage("page_gestures.xml")
        assertFalse("非 Max AirPods 页面不保留数码旋钮标题", gestures.headers.any { it.first == "review_crown" })
        assertFalse("退役旋钮设置不能留下无标题行", gestures.rows.any { "crown" in it })
    }

    // ── 3. 脚注：位置（哪个页、什么顺序）────────────────────────────────────────

    private val officialFooterOrder: Map<String, List<String>> = linkedMapOf(
        // 2026-10-15：听力健康那句官方脚注跟着段落进了无障碍页
        "page_home.xml" to emptyList(),
        "page_sounds.xml" to emptyList(),
        "page_gestures.xml" to emptyList(),
        "page_hha.xml" to listOf("footer_hearing_aid"),
        "page_a11y.xml" to listOf(
            "footer_press_speed", "footer_hold_duration", "footer_one_bud_anc",
            "footer_chime_volume"
        ),
        "page_eq.xml" to listOf("eq_official_note"),
        "page_version.xml" to emptyList()
    )

    @Test
    fun footersSitOnTheRightPagesInTheRightOrder() {
        val problems = mutableListOf<String>()
        var parsed = 0
        for ((page, expected) in officialFooterOrder) {
            val content = parsePage(page)
            parsed += content.footers.size
            val actual = content.footers.map { it.first }
            if (actual != expected) {
                problems += "$page 脚注（@style/HpText.SectionFooter）不符：\n${diff(expected, actual)}"
            }
            // 位置类不变量：脚注是 IosCard 的**兄弟**节点（卡片下方、页面底色上），不是卡内子 View。
            // 这条挡的是"顺手把脚注塞进卡片里"——那会让官方那种"卡下一行灰字"的节奏消失。
            for ((_, text) in content.footers) {
                assertTrue("$page 的脚注文案不该为空", text.isNotBlank())
            }
            assertTrue(
                "$page 这些脚注被塞进了 IosCard 内部；官方是卡**外**的灰字（兄弟节点）：" +
                    content.footersInsideCards,
                content.footersInsideCards.isEmpty()
            )
        }
        assertEquals("普通设置保留的卡外脚注清单不能漏项", 6, parsed)
        assertEquals("脚注的页归属与顺序：", emptyList<String>(), problems)
    }

    /**
     * 均衡器页的官方结构是：推荐 / 自定义（一张卡）→ **官方说明** → 曲线 → 还原。
     * 说明必须夹在两张卡之间（而不是被挪到页末），所以按原始文本的偏移量钉一次。
     * 依据 ipad-ref §2.8（脚注在单选卡下、曲线卡上）。
     */
    @Test
    fun eqNoteSitsBetweenTheChoiceCardAndTheCurveGraph() {
        val raw = layout("page_eq.xml").readText()
        val recommended = raw.indexOf("eqOptRecommended")
        val note = raw.indexOf("@string/eq_official_note")
        val graph = raw.indexOf("eqGraph")
        val reset = raw.indexOf("@string/btn_reset")
        assertTrue(
            "均衡器页的四个锚点必须都找得到（否则这条守卫在空转）：" +
                " recommended=$recommended note=$note graph=$graph reset=$reset",
            listOf(recommended, note, graph, reset).all { it >= 0 }
        )
        assertTrue("官方说明必须在「推荐/自定义」卡之后（ipad-08）", note > recommended)
        assertTrue("官方说明必须在曲线图之前（说明在卡下、曲线卡上）", graph > note)
        assertTrue("「还原」在曲线图之后", reset > graph)
    }

    // ── 4a. 官方脚注逐字:照抄 docs/apple-ref/ipad-ref.md 的那一批(≥8 条)──────────────

    /** 串名 → 官方逐字文案(来源:docs/apple-ref/ipad-ref.md 的逐页行表)。 */
    private val officialFooterText: Map<String, String> = linkedMapOf(
        // §2.3 ipad-03 个性化音量
        "footer_adaptive_volume" to "根据所处环境调整媒体音量。",
        // §2.3 ipad-03 对话感知
        "footer_conversation" to "开始与他人讲话时降低媒体音量并减少背景噪声。",
        // Automatic ear playback uses the implemented HyperPods contract, checked in 4b.
        // The obsolete Off restriction copy is removed and checked in 4b too.
        // §2.10 ipad-10 音量控制 / 轻扫控制音量
        "footer_volume_swipe" to "上下轻扫 AirPods Pro 的触控操作区域调整媒体和通话音量。",
        // §2.10 ipad-10 音量控制 / 轻扫等待时间
        "footer_volume_swipe_interval" to "为避免意外调整音量，请选择轻扫间的首选等候时间。",
        // §2.9 ipad-09 按下速度
        "footer_press_speed" to "调整按下 AirPods 两次或三次所需的速度。",
        // §2.9 ipad-09 按住时长
        "footer_hold_duration" to "调整按住 AirPods 所需的时长。",
        // §2.10 ipad-10 噪声控制 / 一只 AirPod 入耳时使用降噪
        "footer_one_bud_anc" to "允许仅一只 AirPod 在耳中时，进入降噪模式。",
        // §2.10 ipad-10 提示声音量
        "footer_chime_volume" to "调整 AirPods 播放声音效果的提示声音量。",
        // §2.8 ipad-08 均衡器(apple.com 官方图同文)
        "eq_official_note" to "AirPods 由 Apple 设计并研发，旨在忠实呈现音乐、电视节目、电影和通话。" +
            "若偏好其他的声音档案，你也可以自定义 AirPods 的音频播放效果。"
    )

    /**
     * 官方照抄表必须覆盖的**条数下界**。
     *
     * 已移除的关闭模式限制和HyperPods摘戴说明在4b另有守卫。仍保留独立下界，
     * 避免表缩到5条时断言照样通过。
     */
    private val OFFICIAL_FOOTER_MIN = 8

    @Test
    fun officialFooterTextCoversEnoughEntries() {
        assertTrue(
            "官方脚注守卫至少要覆盖 $OFFICIAL_FOOTER_MIN 条(现在只有 ${officialFooterText.size})——" +
                "少于这个数它就是摆设",
            officialFooterText.size >= OFFICIAL_FOOTER_MIN
        )
    }

    @Test
    fun footerWordingIsVerbatimFromTheOfficialReference() {
        val problems = mutableListOf<String>()
        for ((name, official) in officialFooterText) {
            val app = strings[name]
            if (app == null) {
                problems += "$name 在 strings.xml 里不存在"
            } else if (app != official) {
                problems += "$name 与官方逐字不符:\n  官方: $official\n  我们: $app"
            }
        }
        assertEquals("脚注是官方原文,抄错一个字都不会编译报错(「设计制造」→「设计并研发」):",
            emptyList<String>(), problems)
    }

    /**
     * 上一条断言的「官方」二字要经得起检查:把 [officialFooterText] 里的逐字文案**整表回查底稿**
     * docs/apple-ref/ipad-ref.md,确保它们真的出自那 10 张官方截图的行表,而不是我凭记忆写出来的。
     * 底稿改了措辞而这里没跟着改 → 红。
     *
     * 平台特有说明在4b单独检查，因此这里没有按名字的豁免：
     * 表里每一条都必须逐字出现在底稿里，少一条就红。
     */
    @Test
    fun theOfficialWordingReallyComesFromTheReferenceDoc() {
        val doc = officialRefDoc()
        org.junit.Assume.assumeTrue(doc.isFile)
        assertTrue("找不到官方底稿:${doc.path}(行表是这一整套守卫的依据,不能少)", doc.isFile)
        val text = doc.readText()
        assertTrue("底稿里一条脚注都找不到,多半是读错文件了(${doc.length()} 字节)", text.length >= 5000)

        val missing = officialFooterText.filterValues { it !in text }.keys
        assertEquals(
            "这些「官方逐字文案」在 docs/apple-ref/ipad-ref.md 里找不到原文(要么抄错了,要么底稿被改了):",
            emptySet<String>(), missing
        )
    }

    // ── 4b. 与官方**故意不同**的脚注:按用户指定行为改写的那一批 ──────────────────────

    @Test
    fun freeEarPlaybackUsesItsActualResumeContractAndSetupRoute() {
        assertEquals("@string/review_ear_detail", strings["footer_ear_detection"])
        assertEquals("@string/review_ear_detail", strings["row_ear_detection_inject_sub"])
        assertEquals("摘下一只耳机暂停当前播放，戴回时仅继续由 MiGo 暂停的内容。",
            strings["review_ear_detail"])
        assertEquals("检测与修复", strings["ear_playback_setup_action"])
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(layout("page_sounds.xml"))
        val rows = document.getElementsByTagName("me.hyperpods.bridge.ui.IosRow")
        val setup = (0 until rows.length).map { rows.item(it) as Element }
            .single { it.getAttribute("app:hpTitle") == "@string/ear_playback_setup_title" }
        assertEquals("hp_ear_playback_setup", setup.getAttribute("android:tag"))
        assertEquals("nav", setup.getAttribute("app:hpKind"))
        assertEquals("lab", setup.getAttribute("app:hpPage"))
        assertEquals("@string/ear_playback_setup_action", setup.getAttribute("app:hpSubtitle"))
    }

    @Test
    fun obsoleteRestrictionCopyIsRemoved() {
        assertTrue("row_allow_off" !in strings)
        assertTrue("footer_allow_off" !in strings)
    }

}
