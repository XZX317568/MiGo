package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ═══ 为什么有这条测试(2026-10-11,bridge-safe1 真机首次启动崩) ═══
 *
 * 真机无线安装 bridge-safe1 后第一次启动就崩:
 *   `InflateException: Binary XML file line #357: You must supply a layout_width attribute`
 * 崩点是 `res/layout/page_home.xml` 第 357 行:
 *   `<TextView style="@style/HpText.SectionFooter" android:text="@string/footer_hearing_health" />`
 * 这个 TextView 只写了 style + 文字,**没有 layout_width/layout_height**;而当时的
 * `HpText.SectionFooter` 里只有 textSize/textColor/padding —— 两处都没有尺寸,inflate 到这一行即抛异常。
 *
 * 这类错误的特点是**编译期完全静默**:aapt 不会因为「style 没带 layout 尺寸」而失败,
 * 只有真机/模拟器 inflate 到那一行才崩。所以需要一条纯 JVM(JDK XML DOM)的测试把
 * 「布局里每个 View 节点都能拿到两维尺寸」钉死。
 *
 * ── 判定口径(与 Android 实际 inflate 行为对齐) ──
 *  1. 遍历 `res/layout*` 目录下每个布局文件的**全部元素**;除下列非 View 节点外,每个节点都必须
 *     能解析出 `android:layout_width` 与 `android:layout_height`(**两维都要**,缺一维同样崩):
 *       · `merge`        :容器标记,自身不接受 layout 尺寸(其子节点照常检查)
 *       · `include`      :尺寸由被包含的布局决定(本工程未用,一并放过)
 *       · `requestFocus` :指令节点,不是 View
 *       · `item` / `data` / `variable` / `layout` / `style`:资源 / DataBinding 结构节点
 *  2. 尺寸来源可以是**显式属性**,也可以是**本地 @style 的继承链**:
 *       · 显式 `parent="A.B"`(带不带 `@style/` 前缀都认)
 *       · 点命名隐式父链:`A.B.C` 的隐式父是 `A.B`,再上一级是 `A`(`A` 不存在则到此为止)
 *       · 自己写了尺寸 → 覆盖 style 继承来的值(与 Android 一致)
 *  3. **字体样式不被要求必须有尺寸**:`HpText` / `HpText.Footnote` 这类「只描述字体」的样式
 *     不带 layout 尺寸是合法的 —— 本测试只要求「**被当作布局 View 用时能继承到尺寸**」,
 *     不会强迫每个 style 都写尺寸(否则会把设计意图误判成错误)。
 *  4. 另外校验**解析出来的尺寸值本身可用**:`match_parent` / `wrap_content` / `dp` 字面量 /
 *     已存在的 `@dimen` 引用 —— 挡住 `@dimen/hp_footer_hpad` 这种「名字打错、启动才崩」。
 *
 * 检测方式是 JDK XML DOM 遍历元素节点(**不是拿正则去穷举文本**):只有真的成为一个元素节点才会
 * 被要求带尺寸,因此注释里写 `<TextView .../>` 不会误报,`<merge>` / `<include>` 也不会误报。
 *
 * 本文件只新增测试:不改生产代码 / 资源 / 现有测试 / 构建标记,也不碰仓库里其他人的未提交改动。
 */
class LayoutDimensionsTest {

    // ═══════════════════════════ 生产资源扫描(2 条) ═══════════════════════════

    /**
     * 每个布局 View 节点都必须能拿到 layout_width + layout_height(显式属性或 @style 继承)。
     * 这条就是 bridge-safe1 那次崩机的守门人。
     */
    @Test
    fun everyViewNodeInEveryLayoutHasSizeOrInheritsItFromStyle() {
        val styles = loadProjectStyles()
        assertTrue("一个本地 <style> 都没解析到,测试本身失效了(解析口径变了?)", styles.size >= 5)
        assertTrue("layout* 目录没找全:${layoutDirs().map { it.name }}", layoutDirs().size >= 1)

        val nodes = scanProjectLayouts(styles)
        val checkable = nodes.filter { !it.unverifiableStyle }
        assertTrue(
            "布局 View 节点一个都没扫到(${checkable.size}),阈值判断失效了",
            checkable.size >= 150
        )

        val missing = nodes.missing()
        if (missing.isNotEmpty()) missing.forEach { println("[layout-dims] $it") }
        assertTrue(
            buildString {
                append("这些布局 View 节点既没写 layout_width/layout_height,也无法从 @style 继承到 → ")
                append("真机 inflate 会抛 InflateException(\"You must supply a layout_width attribute\")。\n")
                append("缺失清单(${missing.size}):\n")
                missing.forEach { append("  $it\n") }
            },
            missing.isEmpty()
        )
    }

    /** 解析出来的尺寸值必须是可真机使用的:match_parent/wrap_content/dp 字面量/已存在的 @dimen。 */
    @Test
    fun everyLayoutSizeValueResolvesToAUsableDimension() {
        val styles = loadProjectStyles()
        val dimens = loadProjectDimenNames()

        var checked = 0
        val bad = ArrayList<String>()
        for (n in scanProjectLayouts(styles)) {
            for (pair in listOf(ATTR_WIDTH to n.width, ATTR_HEIGHT to n.height)) {
                val raw = pair.second ?: continue
                checked++
                sizeValueProblem(raw, dimens)?.let {
                    bad += "${n.file} ${n.path} <${n.tag}> ${pair.first}=\"$raw\" → $it"
                }
            }
        }
        assertTrue("一个尺寸值都没检查到($checked),阈值判断失效了", checked >= 150)
        assertTrue(
            "布局里有解析不出/引用不存在的尺寸值(真机 inflate 时才炸):\n" + bad.joinToString("\n") { "  $it" },
            bad.isEmpty()
        )
    }

    // ═══════════════════════════ 自测:这些用例不依赖生产当前状态 ═══════════════════════════

    /**
     * 复现 bridge-safe1 的崩机:**修前**的 `HpText.SectionFooter`(只有 padding/字体、没有尺寸)
     * 被当成布局 View 用 → 必须被报成「缺 layout_width / 缺 layout_height」。
     * 自测用**自成一套的 fixture 样式表**,不依赖生产里 styles.xml 现在长什么样。
     */
    @Test
    fun selfTestCatchesPreFixSectionFooterUsedAsViewWithoutSize() {
        val styles = parseStyles(FIXTURE_STYLES)
        val nodes = analyze(
            "fixture_sectionfooter_prefix.xml",
            fixturePage(
                """
                <!-- 修前:style 里没有 layout_width/height,标签上也没写 —— 真机就在这一行抛异常。 -->
                <TextView
                    android:id="@+id/footerPreFix"
                    style="@style/HpText.SectionFooter"
                    android:text="footer" />
                """,
            ),
            styles
        )

        assertEquals(
            "自测失效:修前的 SectionFooter(无尺寸)当布局 View 用,应当恰好报 2 条(缺宽 + 缺高)",
            2,
            nodes.missing().size
        )
        val miss = nodes.missing()
        assertTrue(
            "自测失效:没有报出 footerPreFix 缺宽:$miss",
            miss.any { it.contains("footerPreFix") && it.contains(ATTR_WIDTH) }
        )
        assertTrue(
            "自测失效:没有报出 footerPreFix 缺高:$miss",
            miss.any { it.contains("footerPreFix") && it.contains(ATTR_HEIGHT) }
        )
        // 报出的节点必须正是那个「只写了 style + 文字」的 TextView,而不是别的节点
        assertTrue(
            "自测失效:报错节点不对(应报 TextView 而不是 LinearLayout 边框):$miss",
            miss.all { it.contains("<TextView>") }
        )
    }

    /**
     * 「字体样式不强迫每个都有尺寸」:`HpText.Footnote` 自己不带尺寸是**合法**的;
     * 但一旦把它当布局 View(TextView)用、又没写尺寸,就必须被抓到。
     * 这条同时钉住两件事 —— 不能因为「字体样式允许没尺寸」就把真正缺尺寸的用法一起放过。
     */
    @Test
    fun selfTestCatchesTextOnlyFootnoteStyleUsedAsLayoutView() {
        val styles = parseStyles(FIXTURE_STYLES)
        assertTrue(
            "自测前提失效:字体样式 HpText.Footnote 不该自带 layout 尺寸",
            resolvedSize("HpText.Footnote", ATTR_WIDTH, styles) == null &&
                resolvedSize("HpText.Footnote", ATTR_HEIGHT, styles) == null
        )

        val nodes = analyze(
            "fixture_footnote.xml",
            fixturePage("""
                <TextView
                    android:id="@+id/footnoteAsView"
                    style="@style/HpText.Footnote"
                    android:text="x" />
            """),
            styles
        )
        val miss = nodes.missing()
        assertTrue(
            "自测失效:Footnote 这种纯字体样式当布局 View 用、且没写尺寸,必须报缺尺寸:$miss",
            miss.any { it.contains("footnoteAsView") && it.contains(ATTR_WIDTH) } &&
                miss.any { it.contains("footnoteAsView") && it.contains(ATTR_HEIGHT) }
        )
        // 「字体样式不被强迫有尺寸」:fixture 里 HpText / HpText.Footnote 都没有尺寸,
        // 但只有「被当作布局 View 用」的那一个节点会被报 —— 报错不会多出别的节点。
        assertTrue(
            "自测失效:只有「被当作布局 View 用」的节点该被报,实际:$miss",
            miss.size == 2 && miss.all { it.contains("footnoteAsView") }
        )
    }

    /**
     * **修后**的写法:尺寸进 style(与 Header 一致的两维) → 布局里只写 style 也应当干净,
     * 且继承来的值就是 style 里那两维。
     */
    @Test
    fun selfTestAcceptsFixedSectionFooterInheritedFromStyle() {
        val styles = parseStyles(FIXTURE_STYLES)
        val nodes = analyze(
            "fixture_sectionfooter_fixed.xml",
            fixturePage("""
                <TextView
                    android:id="@+id/footerFixed"
                    style="@style/HpText.SectionFooterFixed"
                    android:text="footer" />
            """),
            styles
        )
        assertTrue("修后(尺寸在 style 里)不该再被报缺尺寸:${nodes.missing()}", nodes.missing().isEmpty())

        val node = nodes.single { it.id == "@+id/footerFixed" }
        assertEquals("宽度应当继承自 style 的 match_parent", "match_parent", node.width)
        assertEquals("高度应当继承自 style 的 wrap_content", "wrap_content", node.height)
        assertEquals("@style/HpText.SectionFooterFixed", node.style)
    }

    /** 覆盖:即便 style 没尺寸,标签上显式写了两维也应当通过(另一种修法)。 */
    @Test
    fun selfTestAcceptsExplicitAttributesOverridingStyle() {
        val styles = parseStyles(FIXTURE_STYLES)
        val nodes = analyze(
            "fixture_explicit_override.xml",
            fixturePage("""
                <TextView
                    android:id="@+id/footerExplicit"
                    style="@style/HpText.SectionFooter"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:text="footer" />
                <TextView
                    android:id="@+id/footerHalfExplicit"
                    style="@style/HpText.SectionFooter"
                    android:layout_width="match_parent"
                    android:text="only width" />
            """),
            styles
        )
        val miss = nodes.missing()
        assertTrue(
            "自测失效:显式写了匹配两维的节点不该被报(缺一维的应当被报):$miss",
            miss.none { it.contains("footerExplicit") } &&
                miss.any { it.contains("footerHalfExplicit") && it.contains(ATTR_HEIGHT) }
        )
        assertEquals(
            "显式宽度应当覆盖(此处 style 本来就没有宽度)",
            "match_parent",
            nodes.single { it.id == "@+id/footerExplicit" }.width
        )
    }

    /** 继承链:点命名隐式父链(多级)与显式 parent= 链都必须能解析到祖父的尺寸。 */
    @Test
    fun selfTestResolvesImplicitDotChainAndExplicitParentChain() {
        val styles = parseStyles(FIXTURE_STYLES)
        val nodes = analyze(
            "fixture_chains.xml",
            fixturePage("""
                <View android:id="@+id/dotChain" style="@style/Sized.Child.GrandChild" />
                <View android:id="@+id/explicitChain" style="@style/SizedExplicit.GrandChild" />
                <View android:id="@+id/widthOnly" style="@style/WidthOnly" />
            """),
            styles
        )
        val miss = nodes.missing()
        assertTrue(
            "自测失效:点命名隐式父链(Sized.Child.GrandChild)与显式 parent 链都该解析到尺寸:$miss",
            miss.none { it.contains("dotChain") } && miss.none { it.contains("explicitChain") }
        )
        assertTrue(
            "自测失效:只继承到一维(WidthOnly 只有宽)的节点必须报缺高:$miss",
            miss.any { it.contains("widthOnly") && it.contains(ATTR_HEIGHT) }
        )
        assertEquals("match_parent", nodes.single { it.id == "@+id/dotChain" }.width)
        assertEquals("48dp", nodes.single { it.id == "@+id/explicitChain" }.height)
    }

    /** 特殊节点:`merge` 自身不判尺寸、子节点照判;`include`/`requestFocus` 放过。 */
    @Test
    fun selfTestSkipsMergeIncludeAndRequestFocus() {
        val styles = parseStyles(FIXTURE_STYLES)

        val ok = analyze(
            "fixture_special_nodes.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <merge xmlns:android="http://schemas.android.com/apk/res/android">
                <TextView android:id="@+id/embedded" android:layout_width="match_parent" android:layout_height="wrap_content" />
                <include layout="@layout/some_page" />
                <requestFocus />
                <TextView android:id="@+id/nestedSized" style="@style/Sized" />
            </merge>
            """.trimIndent(),
            styles
        )
        assertTrue(
            "自测失效:merge/include/requestFocus 或已带尺寸的子节点被误报:${ok.missing()}",
            ok.missing().isEmpty()
        )
        assertTrue(
            "自测失效:merge 的子节点没被扫到(实际 tags=${ok.map { it.tag }})",
            ok.any { it.tag == "TextView" } &&
                ok.none { it.tag == "merge" || it.tag == "include" || it.tag == "requestFocus" }
        )

        val bad = analyze(
            "fixture_special_nodes_bad.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <merge xmlns:android="http://schemas.android.com/apk/res/android">
                <TextView android:id="@+id/embeddedMissing" android:text="no size" />
            </merge>
            """.trimIndent(),
            styles
        )
        assertTrue(
            "自测失效:merge 的子节点缺尺寸必须被报(不能因为父是 merge 就整体放过):${bad.missing()}",
            bad.missing().any { it.contains("embeddedMissing") }
        )
    }

    /** 注释不是节点:注释里写「没尺寸的 View」不该误报。 */
    @Test
    fun selfTestIgnoresCommentedOutViewBlock() {
        val styles = parseStyles(FIXTURE_STYLES)
        val nodes = analyze(
            "fixture_comment.xml",
            fixturePage("""
                <!-- 下面这段是注释掉的示例,不是真节点:
                     <TextView style="@style/HpText.SectionFooter" android:text="x" />
                -->
                <TextView
                    android:id="@+id/realOne"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content" />
            """),
            styles
        )
        assertEquals(
            "自测失效:注释里的伪 View 被算成节点了(说明注释没被忽略):${nodes.map { it.id }}",
            listOf(null, "@+id/realOne"),
            nodes.map { it.id }
        )
        assertTrue("自测失效:注释内容被误报:${nodes.missing()}", nodes.missing().isEmpty())
    }

    /** 尺寸值本身:能用的写法放过,打错的 / 引用不存在的 @dimen 必须被抓到。 */
    @Test
    fun selfTestFlagsUnresolvableSizeValues() {
        val styles = parseStyles(FIXTURE_STYLES)
        val dimens = setOf("hp_page_margin")
        val nodes = analyze(
            "fixture_bad_values.xml",
            fixturePage("""
                <View android:id="@+id/okLiterals"
                    android:layout_width="0dp" android:layout_height="48dp" />
                <View android:id="@+id/okDimen"
                    android:layout_width="@dimen/hp_page_margin" android:layout_height="wrap_content" />
                <View android:id="@+id/badWord"
                    android:layout_width="huge" android:layout_height="wrap_content" />
                <View android:id="@+id/badDimen"
                    android:layout_width="@dimen/hp_footer_hpad" android:layout_height="match_parent" />
            """),
            styles
        )
        val bad = ArrayList<String>()
        for (n in nodes) {
            for (pair in listOf(ATTR_WIDTH to n.width, ATTR_HEIGHT to n.height)) {
                val raw = pair.second ?: continue
                val where = n.path + (n.id?.let { i -> " id=$i" } ?: "")
                sizeValueProblem(raw, dimens)?.let { bad += "$where ${pair.first}=\"$raw\"" }
            }
        }
        assertTrue(
            "自测失效:字面量/已存在的 @dimen 被误判:${bad.filter { it.contains("ok") }}",
            bad.none { it.contains("okLiterals") || it.contains("okDimen") }
        )
        assertTrue(
            "自测失效:认不出的尺寸写法(\"huge\")没被抓到:$bad",
            bad.any { it.contains("badWord") && it.contains(ATTR_WIDTH) }
        )
        assertTrue(
            "自测失效:引用不存在的 @dimen 没被抓到:$bad",
            bad.any { it.contains("badDimen") && it.contains(ATTR_WIDTH) }
        )
    }

    // ═══════════════════════════ 引擎(纯 JDK XML DOM) ═══════════════════════════

    // 非 View 节点:不要求自身带 layout 尺寸。
    private val nonViewTags = setOf(
        "merge", "include", "requestFocus", "tag",
        "item", "data", "variable", "layout", "style"
    )

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录(user.dir=${System.getProperty("user.dir")})")
    }

    private fun resDir() = File(moduleDir(), "src/main/res")

    private fun layoutDirs(): List<File> =
        (resDir().listFiles { f: File -> f.isDirectory && f.name.startsWith("layout") } ?: emptyArray())
            .sortedBy { it.name }

    private fun valuesDirs(): List<File> =
        (resDir().listFiles { f: File -> f.isDirectory && f.name.startsWith("values") } ?: emptyArray())
            .sortedBy { it.name }

    private fun layoutFiles(): List<File> =
        layoutDirs().flatMap { d -> (d.listFiles { f: File -> f.extension == "xml" } ?: emptyArray()).sortedBy { it.name } }

    private fun scanProjectLayouts(styles: Map<String, StyleDef>): List<NodeSize> =
        layoutFiles().flatMap { analyze(it.name, it.readText(), styles) }

    private fun loadProjectStyles(): Map<String, StyleDef> {
        val out = LinkedHashMap<String, StyleDef>()
        for (d in valuesDirs()) {
            for (f in (d.listFiles { x: File -> x.extension == "xml" } ?: emptyArray()).sortedBy { it.name }) {
                parseStylesInto(f.readText(), out)
            }
        }
        return out
    }

    private fun loadProjectDimenNames(): Set<String> {
        val out = HashSet<String>()
        for (d in valuesDirs()) {
            for (f in (d.listFiles { x: File -> x.extension == "xml" } ?: emptyArray())) {
                val root = runCatching { parseXml(f.readText()).documentElement }.getOrNull() ?: continue
                if (root.tagName != "resources") continue
                for (c in elements(root)) if (c.tagName == "dimen") out += c.getAttribute("name")
            }
        }
        return out
    }

    private fun parseStylesInto(xml: String, into: MutableMap<String, StyleDef>) {
        val root = runCatching { parseXml(xml).documentElement }.getOrNull() ?: return
        if (root.tagName != "resources") return
        for (n in elements(root)) {
            if (n.tagName != "style") continue
            val name = n.getAttribute("name")
            if (name.isEmpty()) continue
            val items = LinkedHashMap<String, String>()
            for (i in elements(n)) if (i.tagName == "item") items[i.getAttribute("name")] = i.textContent.trim()
            into[name] = StyleDef(
                name = name,
                parent = n.getAttribute("parent").removePrefix("@style/").takeIf { it.isNotEmpty() },
                items = items
            )
        }
    }

    private fun parseStyles(vararg xml: String): Map<String, StyleDef> {
        val out = LinkedHashMap<String, StyleDef>()
        for (x in xml) parseStylesInto(x, out)
        return out
    }

    private fun parseXml(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            // 保留 android: 前缀,getAttribute("android:layout_width") 才取得到
            isNamespaceAware = false
            // 布局里的中文注释可能含 "<" "&"(在 XML 注释里合法),整段丢掉,免得被算成节点
            isIgnoringComments = true
            isExpandEntityReferences = false
        }
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml.removePrefix("\uFEFF"))))
    }

    private fun elements(parent: Element): List<Element> {
        val out = ArrayList<Element>()
        val kids = parent.childNodes
        for (i in 0 until kids.length) {
            val n = kids.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) out += n as Element
        }
        return out
    }

    /** 把整段注释替换成等长空白(保留换行),这样按文本找 "<Tag" 的位置就等于节点所在行。 */
    private fun blankComments(xml: String): String {
        if (!xml.contains("<!--")) return xml
        val sb = StringBuilder(xml.length)
        var i = 0
        while (i < xml.length) {
            if (xml.startsWith("<!--", i)) {
                val end = xml.indexOf("-->", i + 4)
                val stop = if (end < 0) xml.length else end + 3
                for (j in i until stop) sb.append(if (xml[j] == '\n') '\n' else ' ')
                i = stop
            } else {
                sb.append(xml[i])
                i++
            }
        }
        return sb.toString()
    }

    /** 第 occurrence 个 `<tag`(后随空白 / `/` / `>` 才算标签)所在行号,1 起;找不到返回 0。 */
    private fun lineOfTag(blanked: String, tag: String, occurrence: Int): Int {
        val needle = "<$tag"
        var idx = blanked.indexOf(needle)
        var seen = 0
        while (idx >= 0) {
            val next = blanked.getOrNull(idx + needle.length)
            if (next == null || next.isWhitespace() || next == '>' || next == '/') {
                seen++
                if (seen == occurrence) {
                    var line = 1
                    for (k in 0 until idx) if (blanked[k] == '\n') line++
                    return line
                }
            }
            idx = blanked.indexOf(needle, idx + needle.length)
        }
        return 0
    }

    /**
     * 遍历一个布局,给出每个 View 节点的「有效」两维尺寸(值 + 来源)。
     * `path` 是 `父/子[序号]` 形式的定位,失败信息里好找。
     */
    private fun analyze(file: String, xml: String, styles: Map<String, StyleDef>): List<NodeSize> {
        val root = parseXml(xml).documentElement
        val out = ArrayList<NodeSize>()
        // 注释整段抹平成空白(保留换行)后,按文本数第 N 个 "<Tag" 就能得到节点行号 —— 只用于失败信息,不参与判定。
        val blanked = blankComments(xml.removePrefix("\uFEFF"))
        collect(root, "/" + root.tagName, file, styles, blanked, HashMap(), out)
        return out
    }

    private fun collect(
        el: Element,
        path: String,
        file: String,
        styles: Map<String, StyleDef>,
        blanked: String,
        seenTags: MutableMap<String, Int>,
        out: MutableList<NodeSize>
    ) {
        val tag = el.tagName
        if (tag !in nonViewTags) {
            val rawStyle = el.getAttribute("style").trim()
            val styleName = if (rawStyle.startsWith("@style/")) rawStyle.removePrefix("@style/") else null
            // 引用了非本地样式(@android:style/ 等)时展开不了,不判缺失,避免误报
            val unverifiable = rawStyle.isNotEmpty() && !rawStyle.startsWith("@style/")
            val width = effectiveSize(el, ATTR_WIDTH, styleName, styles)
            val height = effectiveSize(el, ATTR_HEIGHT, styleName, styles)
            val ordinal = (seenTags[tag] ?: 0) + 1
            seenTags[tag] = ordinal
            out += NodeSize(
                file = file,
                line = lineOfTag(blanked, tag, ordinal),
                path = path,
                tag = tag,
                id = el.getAttribute("android:id").takeIf { it.isNotEmpty() },
                style = rawStyle.takeIf { it.isNotEmpty() },
                width = width,
                height = height,
                unverifiableStyle = unverifiable
            )
        }
        var index = 0
        for (c in elements(el)) {
            index++
            collect(c, "$path/${c.tagName}[$index]", file, styles, blanked, seenTags, out)
        }
    }

    private fun effectiveSize(
        el: Element,
        attr: String,
        styleName: String?,
        styles: Map<String, StyleDef>
    ): String? {
        if (el.hasAttribute(attr)) return el.getAttribute(attr)
        return styleName?.let { resolvedSize(it, attr, styles) }
    }

    /**
     * 沿 `@style` 的继承链找 [attr]:显式 `parent` 优先,没有则用点命名推出的隐式父
     * (`A.B.C` → `A.B` → `A`);隐式父在本地样式表里不存在就到此为止(与 aapt 口径一致)。
     */
    private fun resolvedSize(styleName: String, attr: String, styles: Map<String, StyleDef>): String? {
        val seen = HashSet<String>()
        var current: String? = styleName
        while (current != null) {
            if (!seen.add(current)) return null // 样式表有环,按解析不出处理
            val def = styles[current] ?: return null
            def.items[attr]?.let { return it }
            current = def.parent ?: current.substringBeforeLast('.', "").takeIf { it.isNotEmpty() }
        }
        return null
    }

    /** 尺寸值本身能不能在真机上用。返回 null = 没问题,否则返回原因。 */
    private fun sizeValueProblem(raw: String, dimens: Set<String>): String? {
        val v = raw.trim()
        if (v.isEmpty()) return "空值"
        if (v in keywords) return null
        if (literal.matches(v)) return null
        if (v.startsWith("@dimen/")) {
            val name = v.removePrefix("@dimen/")
            return if (name in dimens) null else "引用了不存在的 @dimen/$name"
        }
        if (v.startsWith("@android:dimen/") || v.startsWith("@*android:dimen/")) return null
        if (v.startsWith("?")) return null // 主题属性(?attr/... / ?android:attr/...):由主题决定,交给别的测试
        return "认不出的尺寸写法"
    }

    // ═══════════════════════════ 自测用的 fixture(自成一套,与生产当前状态无关) ═══════════════════════════

    private fun fixturePage(body: String) = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent">
        $body
        </LinearLayout>
    """.trimIndent()

    private fun List<NodeSize>.missing(): List<String> {
        val out = ArrayList<String>()
        for (n in this) {
            if (n.unverifiableStyle) continue
            if (n.width == null) out += n.describe(ATTR_WIDTH)
            if (n.height == null) out += n.describe(ATTR_HEIGHT)
        }
        return out
    }

    private fun NodeSize.describe(attr: String): String {
        val where = id?.let { " id=$it" } ?: ""
        val why = style?.let { "显式属性没有,也无法从 $it 继承" } ?: "显式属性没有,也没有 @style 可继承"
        return "$file:$line $path <$tag>$where 缺 $attr($why)"
    }

    private data class StyleDef(val name: String, val parent: String?, val items: Map<String, String>)

    private data class NodeSize(
        val file: String,
        val line: Int,
        val path: String,
        val tag: String,
        val id: String?,
        val style: String?,
        val width: String?,
        val height: String?,
        val unverifiableStyle: Boolean
    )
}

private const val ATTR_WIDTH = "android:layout_width"
private const val ATTR_HEIGHT = "android:layout_height"

private val keywords = setOf("match_parent", "fill_parent", "wrap_content")

// dp/dip/sp/px/pt/in/mm,允许不带单位(纯数字按 px 处理)
private val literal = Regex("""-?\d+(\.\d+)?(dp|dip|sp|px|pt|in|mm)?""")

/**
 * 自测用的样式表。刻意与生产 styles.xml 无关:
 *  · `HpText` / `HpText.Footnote` —— 只描述字体的样式(合法地没有尺寸);
 *  · `HpText.SectionFooter`   —— **修前**那版(只有 padding/字体,没尺寸);
 *  · `HpText.SectionFooterFixed` —— 修后的写法(两维进 style);
 *  · `Sized.*` / `SizedExplicit.*` —— 分别验证点命名隐式父链与显式 parent 链会向上找尺寸;
 *  · `WidthOnly` —— 只带一维,用来证明「缺一维也算缺」。
 */
private val FIXTURE_STYLES = """
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="HpText">
        <item name="android:textColor">#FF111111</item>
    </style>
    <style name="HpText.Footnote">
        <item name="android:textSize">13sp</item>
        <item name="android:textColor">#FF888888</item>
    </style>

    <style name="HpText.SectionFooter">
        <item name="android:textSize">13sp</item>
        <item name="android:textColor">#FF888888</item>
        <item name="android:paddingStart">16dp</item>
        <item name="android:paddingEnd">16dp</item>
        <item name="android:paddingTop">6dp</item>
        <item name="android:paddingBottom">6dp</item>
    </style>

    <style name="HpText.SectionFooterFixed">
        <item name="android:layout_width">match_parent</item>
        <item name="android:layout_height">wrap_content</item>
        <item name="android:textSize">13sp</item>
    </style>

    <style name="Sized">
        <item name="android:layout_width">match_parent</item>
        <item name="android:layout_height">wrap_content</item>
    </style>
    <style name="Sized.Child">
        <item name="android:textSize">15sp</item>
    </style>
    <style name="Sized.Child.GrandChild">
        <item name="android:textColor">#FF000000</item>
    </style>

    <style name="SizedExplicit">
        <item name="android:layout_width">0dp</item>
        <item name="android:layout_height">48dp</item>
    </style>
    <style name="SizedExplicit.Child" parent="SizedExplicit">
        <item name="android:textSize">15sp</item>
    </style>
    <style name="SizedExplicit.GrandChild" parent="SizedExplicit.Child">
        <item name="android:textColor">#FF000000</item>
    </style>

    <style name="WidthOnly">
        <item name="android:layout_width">match_parent</item>
    </style>
</resources>
""".trimIndent()
