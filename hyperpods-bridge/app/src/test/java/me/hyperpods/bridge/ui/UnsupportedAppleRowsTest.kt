package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 禁止项守卫：官方截图上有、但我们**协议跑不通所以一个都不做**的那些行，不许回流。
 *
 * 这份清单来自用户口径（见 docs/apple-ref/ipad-ref.md §2 的行表与各页注释）：
 *   耳塞套贴合度测试 / 空间音频 / 个性化空间音频 / 跟随 iPad / 头部动作 / 相机遥控器 /
 *   通话控制 / 接听通话 / 静音与取消静音 / 结束通话 / 降低高音量 / 保障不适用 /
 *   Beta 版更新 / 断开连接 / 忽略此设备 / 听力测试
 * "不做"的方式是**根本不出现在布局里**（不是置灰），所以只要这些词出现在**会被渲染的资源**
 * 或**会被注入的代码**里，就说明有人把它们加回来了 —— 而这件事**不会编译报错**。
 *
 * ★ 关键实现：必须**真的剥掉注释**再匹配，而且不能按行过滤：
 *   · `page_home.xml` 顶部那段多行 `<!-- … -->` 把清单里的词几乎列了一遍；
 *   · `page_health.xml` 顶部注释、`FeatureUiInjector` 的 `//` 与 KDoc 同理。
 *   只按 `//` 剥行会让多行块注释漏网，于是误报。所以：
 *     XML  → 跨行、非贪婪的 XML 注释正则（见 stripXmlComments）
 *     Kotlin → 块注释（跨行，含 KDoc）+ 行注释（见 stripKotlinComments）
 *   并且**用合成样例自测这两个剥除器**（见文件末的守卫自测），确保它没在"把所有东西都剥光"
 *   从而让主断言空转。
 *
 * Apple 设置页及全局布局仍无可见入口豁免；能力说明不能承诺尚未实现的听力测试。
 * 原生融合卡片的 Android 系统空间控制只允许下列精确用途：卡片标题与真实能力/回读提示。
 * 白名单同时钉住文件、作用域、完整表达式与出现次数；不放行整个文件或同词的其它入口。
 * `FeatureUiInjector.SECTION_APPLE_SOURCE` 的出处登记属于代码文档，
 * 以 `Apple：` / `自有：` 开头，并单独约束数量，不作为可见入口检查。
 */
class UnsupportedAppleRowsTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=${System.getProperty("user.dir")}）")
    }

    /** Head gestures are implemented in headgestures1; the remaining unsupported rows stay excluded. */
    private val forbidden = listOf(
        "耳塞套贴合度测试", "空间音频", "个性化空间音频", "跟随 iPad", "相机遥控器",
        "通话控制", "接听通话", "静音与取消静音", "结束通话", "降低高音量", "保障不适用",
        "Beta 版更新", "断开连接", "忽略此设备", "听力测试"
    )

    // ── 注释剥除（两个剥除器是本守卫的命门，单独可测）────────────────────────────

    /** 剥掉 XML 注释：**跨行**、非贪婪。 */
    internal fun stripXmlComments(text: String): String =
        Regex("""<!--[\s\S]*?-->""").replace(text, "")

    /** 剥掉 Kotlin 注释：块注释（含 KDoc，跨行）与行注释。 */
    internal fun stripKotlinComments(text: String): String {
        val noBlocks = Regex("""/\*[\s\S]*?\*/""").replace(text, "")
        return Regex("""//[^\n]*""").replace(noBlocks, "")
    }

    /** 从剥完注释的 Kotlin 里取出字符串字面量（禁止词只可能通过"文案"回流）。 */
    internal fun stringLiterals(text: String): List<String> =
        Regex("\"([^\"\n]*)\"").findAll(text).map { it.groupValues[1] }.toList()

    // ── 豁免（写死；理由见类注释）──────────────────────────────────────────────

    private data class Exemption(val term: String, val reason: String)

    /** strings.xml：串名 → 豁免哪一条禁止词。 */
    private val proseExemptions: Map<String, Exemption> = emptyMap()

    /** 出处登记串的前缀（`SECTION_APPLE_SOURCE` 的取值约定）。 */
    private val provenancePrefixes = listOf("Apple：", "自有：")

    private fun isProvenanceRecord(literal: String): Boolean =
        provenancePrefixes.any { literal.startsWith(it) }

    /**
     * 允许含禁止词的出处登记串**只能有一条**（`SEC_CONTROL` 那条）。
     * 数字钉死：以后谁再加一条提到"头部动作"的出处串，这里先红，逼人来做决定。
     */
    private val allowedProvenanceHits = 0 // review-01 的用途归组不再重复已淘汰功能名。

    private data class NativeSpatialUse(val file: String, val scope: String, val expression: String, val count: Int = 1)
    private val nativeSpatialUses = listOf(
        NativeSpatialUse("NativeHubControlCard.kt", "class NativeHubControlCard(",
            """val spatial = section(local("空间音频", "Spatial audio"), "hub_spatial_section")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """HubSpatialState(null, false, false, "此系统不支持可核实的空间音频控制")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主缺少空间音频控制权限")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """"系统空间音频引擎不支持此耳机""""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主空间音频接口不可用：${'$'}{e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主空间音频调用被系统拒绝")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主空间音频回读失败：${'$'}{e.javaClass.simpleName}")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主空间音频接口不可用：${'$'}{e.javaClass.simpleName}")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun write(mode: HubSpatialMode)", """throw UnsupportedOperationException("此系统不支持可核实的空间音频控制")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun write(mode: HubSpatialMode)", """check(state.writable && (mode != HubSpatialMode.TRACKED || state.trackingSupported)) { state.reason ?: "空间音频不可用" }"""),
        NativeSpatialUse("HubSpatialAudio.kt", "override fun observe(changed: () -> Unit)", """throw IllegalStateException("空间音频状态监听不可用", e)""", 2),
        NativeSpatialUse("HubSpatialAudio.kt", "private val confirm = Runnable", """message("空间音频未生效，请检查系统能力与播放内容")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "private fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主空间音频回读失败：${'$'}{e.javaClass.simpleName}")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "private fun read(): HubSpatialState", """HubSpatialState(null, false, false, "宿主空间音频接口不可用：${'$'}{e.javaClass.simpleName}")"""),
        NativeSpatialUse("HubSpatialAudio.kt", "private fun select(mode: HubSpatialMode)", """message(e.cause?.message ?: e.message ?: "空间音频控制失败")""", 2),
        NativeSpatialUse("HubSpatialAudio.kt", "private fun start()", """message(e.message ?: "空间音频监听失败")""", 2)
    )

    private fun scopeRange(source: String, marker: String): IntRange? {
        val start = source.indexOf(marker).takeIf { it >= 0 } ?: return null
        // Expression-bodied read() includes its catch clauses; it ends at the next function.
        if (marker == "private fun read(): HubSpatialState") {
            val end = source.indexOf("fun refresh()", start).takeIf { it >= 0 } ?: return null
            return start until end
        }
        val brace = source.indexOf('{', start).takeIf { it >= 0 } ?: return null
        var depth = 0
        for (i in brace until source.length) {
            when (source[i]) { '{' -> depth++; '}' -> if (--depth == 0) return start..i }
        }
        return null
    }

    private fun nativeSpatialRanges(file: String, source: String): List<IntRange> =
        nativeSpatialUses.filter { it.file == file }.flatMap { use ->
            val scope = scopeRange(source, use.scope) ?: return@flatMap emptyList()
            val matches = Regex(Regex.escape(use.expression)).findAll(source).filter { it.range.first in scope && it.range.last in scope }.toList()
            if (matches.size != use.count) emptyList() else matches.map { it.range }
        }

    private fun nativeSpatialAllowed(term: String, literal: IntRange, ranges: List<IntRange>): Boolean =
        term == "空间音频" && ranges.any { literal.first in it && literal.last in it }

    private fun injectedViolations(file: String, source: String): List<String> {
        val stripped = stripKotlinComments(source)
        val ranges = nativeSpatialRanges(file, stripped)
        return Regex("\"([^\"\n]*)\"").findAll(stripped).flatMap { literal ->
            forbidden.filter { literal.groupValues[1].contains(it) && !isProvenanceRecord(literal.groupValues[1]) &&
                !nativeSpatialAllowed(it, literal.range, ranges) }
        }.toList()
    }

    // ── 三个扫描面 ────────────────────────────────────────────────────────────

    private fun layoutFiles(): List<File> =
        (File(moduleDir(), "src/main/res/layout").listFiles { f -> f.extension == "xml" } ?: emptyArray())
            .sortedBy { it.name }

    /** ① 布局：剥掉 XML 注释后，任何一处命中都算回流。 */
    @Test
    fun noForbiddenRowComesBackInLayouts() {
        val files = layoutFiles()
        assertTrue("布局一个都没找到（找到了 ${files.size} 个），守卫本身失效了", files.size >= 10)

        val violations = mutableListOf<String>()
        for (file in files) {
            val stripped = stripXmlComments(file.readText())
            for (term in forbidden) {
                if (stripped.contains(term)) violations += "${file.name}: $term"
            }
        }
        assertEquals(
            "这些「我们不做」的行出现在布局里了 —— 用户口径是「根本不出现在布局里」（不是置灰）：",
            emptyList<String>(), violations
        )
    }

    /** ② strings.xml：逐条 `<string>` 检查（这样报告里能直接说出是哪个串）。 */
    @Test
    fun noForbiddenRowComesBackInStrings() {
        val file = File(moduleDir(), "src/main/res/values/strings.xml")
        val text = stripXmlComments(file.readText())
        val pairs = Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
            .findAll(text).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertTrue("strings.xml 只解析出 ${pairs.size} 条串，解析多半失效", pairs.size >= 100)

        val violations = mutableListOf<String>()
        val usedExemptions = mutableListOf<String>()
        for ((name, value) in pairs) {
            for (term in forbidden) {
                if (!value.contains(term)) continue
                val exempt = proseExemptions[name]
                if (exempt != null && exempt.term == term) {
                    usedExemptions += name
                    continue
                }
                violations += "$name: $term → $value"
            }
        }
        assertEquals(
            "strings.xml 里出现了禁止项（要么是回流，要么需要一条写明理由的豁免）：",
            emptyList<String>(), violations
        )
        // 豁免必须**被真的用到**：否则说明豁免已经过期，应该删掉（防止豁免表变成垃圾抽屉）
        assertEquals(
            "豁免表与实际命中的串对不上（豁免过期了？）：${usedExemptions}",
            proseExemptions.keys.sorted(), usedExemptions.distinct().sorted()
        )
    }

    /** ③ 注入侧代码：剥掉注释、只认字符串字面量，且排除"出处登记"这类文档串。 */
    @Test
    fun noForbiddenRowComesBackInInjectedCode() {
        val dir = File(moduleDir(), "src/main/java/me/hyperpods/bridge/xposed")
        val files = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("注入侧源码只找到 ${files.size} 个 .kt，守卫本身失效了", files.size >= 3)

        val violations = mutableListOf<String>()
        // 用 Set：同一条出处串可能同时提到好几个禁止词（SEC_CONTROL 那条就提了三个），
        // 这里要数的是"**串**的条数"，不是词的命中次数。
        val provenanceHits = linkedSetOf<String>()
        var literals = 0
        for (file in files) {
            val stripped = stripKotlinComments(file.readText())
            val ranges = nativeSpatialRanges(file.name, stripped)
            for (match in Regex("\"([^\"\n]*)\"").findAll(stripped)) {
                val literal = match.groupValues[1]
                literals++
                for (term in forbidden) {
                    if (!literal.contains(term)) continue
                    if (nativeSpatialAllowed(term, match.range, ranges)) continue
                    if (isProvenanceRecord(literal)) {
                        provenanceHits += "${file.name}: $literal"
                    } else {
                        violations += "${file.name}: $term → \"$literal\""
                    }
                }
            }
        }
        assertTrue("注入侧只扫到 $literals 条字符串字面量，解析多半失效", literals >= 50)
        assertEquals(
            "注入侧代码里出现了禁止项的**文案字面量**（不是注释）——这些行会被真的注入到系统设置页：",
            emptyList<String>(), violations
        )
        assertEquals(
            "允许出现的「出处登记串」条数变了（现在是 $provenanceHits）；" +
                "要放新的出处串就同时更新 allowedProvenanceHits 并写清理由：",
            allowedProvenanceHits, provenanceHits.size
        )
        for (file in files.filter { f -> nativeSpatialUses.any { it.file == f.name } }) {
            assertEquals("精确原生卡片用途白名单必须全部命中且没有增量", nativeSpatialUses.filter { it.file == file.name }.sumOf { it.count },
                nativeSpatialRanges(file.name, stripKotlinComments(file.readText())).size)
        }
    }

    @Test fun nativeCardAllowanceRejectsApplePagesPersonalizationAndOtherUses() {
        val section = """val spatial = section(local("空间音频", "Spatial audio"), "hub_spatial_section")"""
        val card = "class NativeHubControlCard(context: Context) { init { $section } }"
        assertEquals(emptyList<String>(), injectedViolations("NativeHubControlCard.kt", card))
        assertEquals(listOf("空间音频"), injectedViolations("FeatureUiInjector.kt", card))
        assertEquals(listOf("空间音频"), injectedViolations("NativeHubControlCard.kt", "class NativeHubControlCard() { val unrelated = \"空间音频\" }"))
        assertEquals(listOf("空间音频", "个性化空间音频"), injectedViolations("NativeHubControlCard.kt", card.replace("\"空间音频\"", "\"个性化空间音频\"")))
        assertEquals(listOf("空间音频", "空间音频"), injectedViolations("NativeHubControlCard.kt", "class NativeHubControlCard() { $section; $section }"))
        for (term in forbidden.filter { it != "空间音频" }) {
            assertTrue("其它全局禁项仍要拦截：$term", injectedViolations("NativeHubControlCard.kt", "class NativeHubControlCard() { val row = \"$term\" }").contains(term))
        }
        assertEquals(listOf("空间音频"), injectedViolations("HubSpatialAudio.kt", "fun appleSettings() { message(\"空间音频控制失败\") }"))
    }

    // ── 守卫自测：证明上面的剥除器真的在工作（否则主断言可能是空转）─────────────

    @Test
    fun xmlCommentStripperReallyHandlesMultilineComments() {
        // 合成样例：跨行、非贪婪、注释后还有真内容
        val sample = "<root>\n<!-- 头部动作\n相机遥控器 -->\n<TextView android:text=\"@string/row_volume\" />\n</root>"
        val stripped = stripXmlComments(sample)
        assertTrue("剥除后不该再有注释里的词：$stripped", !stripped.contains("头部动作") && !stripped.contains("相机遥控器"))
        assertTrue("剥除不该把真内容也删掉", stripped.contains("row_volume"))
    }

    @Test
    fun kotlinCommentStripperReallyHandlesBlockAndLineComments() {
        val sample = "// 头部动作\nval x = 1 /* 相机遥控器\n跨行 */\nval y = \"ok\""
        val stripped = stripKotlinComments(sample)
        assertTrue("行注释没剥干净：$stripped", !stripped.contains("头部动作"))
        assertTrue("跨行块注释没剥干净：$stripped", !stripped.contains("相机遥控器"))
        assertTrue("剥除不该把真代码删掉", stripped.contains("val x = 1") && stripped.contains("val y = \"ok\""))
    }

    /**
     * 真实样例证明剥离是有意义的（不是"本来就扫不到"）：
     * `page_home.xml` 的原文里**确实**列着这些词（在注释里），剥完就没有了；
     * 而且剥完的文件仍然是完整的布局（长度没被削掉一大截）。
     */
    @Test
    fun strippingCommentsKeepsTheRealHomeLayoutAndNoForbiddenRows() {
        val raw = File(moduleDir(), "src/main/res/layout/page_home.xml").readText()
        val stripped = stripXmlComments(raw)
        for (term in forbidden) assertTrue(term, !stripped.contains(term))
        assertTrue(stripped.contains("@+id/heroProductImage"))
        assertTrue(stripped.contains("@+id/batteryRight"))
        assertTrue(stripped.contains("hpPage=\"sounds\""))
        assertTrue(
            "剥完只剩 ${stripped.length} / ${raw.length} 字节 —— 剥除器把真内容也吃掉了",
            stripped.length >= raw.length / 2
        )
    }
}
