package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.BuildConfig
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 自适应噪声控制图标的**真实资源**几何 / 结构校验(纯 JDK XML DOM,不读生产 kt 字符串)。
 *
 * 为什么单开一条:adaptive 图标是按原生 HyperOS 插件 drawable **逐条复制**出来的四条资源 ——
 *   · res/drawable/ic_mode_adaptive_off.xml         浅色未选中
 *   · res/drawable-night/ic_mode_adaptive_off.xml   深色未选中
 *   · res/drawable/ic_mode_adaptive_on.xml          浅色选中
 *   · res/drawable-night/ic_mode_adaptive_on.xml    深色选中
 * 这些文件写错 aapt **不报错**,只有真机点亮才看得见「人物多一个头弧 / 选中没套上 +16 偏移 /
 * 星点没对齐」。所以这里用 DOM 直接对四条资源里的真实 path 数值下断言。
 *
 * 原生基准:res/drawable/ic_native_transparent_off_night.xml(逐条复制自原生
 * drawable-night-v8/transparent_off.xml)。其中「人物」是带 fillType=evenOdd、
 * 以 `M78,51C` 开头的那条 path。测试**从该文件里读出**这条 path(不硬编码),
 * 再拿它去比四条 adaptive 资源。
 *
 * 注意 JUnit4 断言是「消息在前」(assertTrue(msg, cond))。
 */
class AdaptiveIconResourceTest {

    @Test fun publicAdaptiveIconsReferenceTheOriginalGeometricGlyph() {
        assumeTrue(BuildConfig.PUBLIC_ARTWORK)
        for (folder in listOf("drawable", "drawable-night")) for (state in listOf("on", "off")) {
            val file = File(moduleDir(), "build/generated/publicArtwork/res/$folder/ic_mode_adaptive_$state.xml")
            val root = parse(file).documentElement
            assertEquals("inset", root.tagName)
            val glyph = if (state == "on") "hp_public_adaptive_on" else "hp_public_adaptive"
            assertEquals("@drawable/$glyph", root.getAttribute("android:drawable"))
            assertTrue(paths(root).isEmpty())
        }
        for (name in listOf("hp_public_adaptive", "hp_public_adaptive_on")) {
            val glyph = parse(File(moduleDir(), "build/generated/publicArtwork/res/drawable/$name.xml")).documentElement
            assertEquals("vector", glyph.tagName)
            assertEquals("24", glyph.getAttribute("android:viewportWidth"))
            assertEquals("24", glyph.getAttribute("android:viewportHeight"))
            assertTrue("Original sound-field glyph has visible strokes", paths(glyph).any {
                it.getAttribute("android:strokeWidth").toFloatOrNull()?.let { width -> width > 0f } == true &&
                    it.getAttribute("android:pathData").isNotBlank()
            })
            if (name.endsWith("_on")) {
                assertTrue("Selected Adaptive uses the theme's selected tint",
                    paths(glyph).any { it.getAttribute("android:strokeColor") == "@color/hp_tint" })
            }
        }
    }

    // ── 定位:单测工作目录是模块目录(app/),仍向上找一层以防万一 ─────────────────
    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录(user.dir=${System.getProperty("user.dir")})")
    }

    private fun resFile(rel: String): File {
        val f = File(moduleDir(), "src/main/res/$rel")
        assertTrue("资源文件不存在:$rel", f.isFile)
        return f
    }

    private val native by lazy { resFile("drawable/ic_native_transparent_off_night.xml") }
    private val dayOff by lazy { resFile("drawable/ic_mode_adaptive_off.xml") }
    private val nightOff by lazy { resFile("drawable-night/ic_mode_adaptive_off.xml") }
    private val dayOn by lazy { resFile("drawable/ic_mode_adaptive_on.xml") }
    private val nightOn by lazy { resFile("drawable-night/ic_mode_adaptive_on.xml") }

    private fun allFour() = listOf(dayOff, nightOff, dayOn, nightOn)

    // ── 纯 JDK XML DOM ─────────────────────────────────────────────────────────
    private fun parse(file: File): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            // 保留 android: 前缀,getAttribute("android:pathData") 才取得到
            isNamespaceAware = false
            isIgnoringComments = true
            isExpandEntityReferences = false
        }
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        val text = file.readText().removePrefix("\uFEFF")
        return factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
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

    /** 深度优先取所有 <path>(group 里的也算)。 */
    private fun paths(root: Element): List<Element> {
        val out = ArrayList<Element>()
        fun walk(el: Element) {
            for (c in elements(el)) {
                if (c.tagName == "path") out += c
                walk(c)
            }
        }
        walk(root)
        return out
    }

    private fun dataOf(p: Element): String = p.getAttribute("android:pathData").trim()

    private fun alphaOf(p: Element): String = p.getAttribute("android:fillAlpha").trim()

    /** 从原生基准文件里读出「人物」path(带 evenOdd、以 M78,51C 开头)。 */
    private fun nativePersonPathData(): String {
        val cand = paths(parse(native).documentElement)
            .map { dataOf(it) }
            .filter { it.contains("M78,51C") && it.contains("H80.577") }
        assertEquals(
            "原生 ic_native_transparent_off_night.xml 里应当恰好有一条人物 path(M78,51C...H80.577),实际=${cand.size}",
            1,
            cand.size
        )
        return cand.single()
    }

    // ═══════════════════════════ 4 条真实资源断言 ═══════════════════════════

    /**
     * 未选中(浅色 + 深色)里的人物 path 必须与原生**逐字节相同** ——
     * 未选中不加偏移,靠改动坐标是错的。
     */
    @Test
    fun offIconsReuseNativePersonPathUnchanged() {
        assumeFalse("Public icons use the original geometric glyph", BuildConfig.PUBLIC_ARTWORK)
        val person = nativePersonPathData()
        for (f in listOf(dayOff, nightOff)) {
            val datas = paths(parse(f).documentElement).map { dataOf(it) }
            assertTrue(
                "${f.name} 缺少与原生逐字节相同的人物 path(坐标被改过?),实际人物类路径:\n" +
                    datas.filter { it.contains("M78,51C") || it.contains("M94,67C") }
                        .joinToString("\n") { "  $it" },
                datas.contains(person)
            )
        }
    }

    /**
     * 选中-夜间:人物 path 仍是**原生原样**(坐标不含 +16),靠外层
     * group translateX=16 / translateY=16 整体平移到 162 画布中心。
     */
    @Test
    fun nightOnKeepsNativePersonPathUnderTranslate16Group() {
        assumeFalse("Public icons use the original geometric glyph", BuildConfig.PUBLIC_ARTWORK)
        val person = nativePersonPathData()
        val root = parse(nightOn).documentElement
        val g16 = elements(root).filter { it.tagName == "group" }.filter {
            it.getAttribute("android:translateX").trim() == "16" &&
                it.getAttribute("android:translateY").trim() == "16"
        }
        assertEquals("夜间选中应当恰好有一个 translateX=16/translateY=16 的外层 group,实际=${g16.size}", 1, g16.size)
        val inGroup = paths(g16.single()).map { dataOf(it) }
        assertTrue(
            "夜间选中 group(translate16)里应当仍是原生原样人物 path(靠 group 平移,而不是把坐标 +16 写死)",
            inGroup.contains(person)
        )
    }

    /** 四个文件都不得带原生「头弧」片段(M49.801,64 / M65.801,80)。 */
    @Test
    fun noIconCarriesTheNativeHeadArc() {
        assumeFalse("Public icons use the original geometric glyph", BuildConfig.PUBLIC_ARTWORK)
        val arcNeedles = listOf("M49.801,64", "M65.801,80")
        val hits = ArrayList<String>()
        for (f in allFour()) {
            for (d in paths(parse(f).documentElement).map { dataOf(it) }) {
                for (needle in arcNeedles) {
                    if (d.contains(needle)) hits += "${f.name} 含原生头弧片段 $needle"
                }
            }
        }
        assertTrue("自适应图标不该带原生「头弧」(M49.801,64 / M65.801,80):$hits", hits.isEmpty())
    }

    /** 深色未选中:人物与两颗星点都降到 fillAlpha=0.6(圆底 0.15 保持不变)。 */
    @Test
    fun nightOffDimsPersonAndSparklesToAlpha06() {
        assumeFalse("Public icons use the original geometric glyph", BuildConfig.PUBLIC_ARTWORK)
        val person = nativePersonPathData()
        val ps = paths(parse(nightOff).documentElement)

        val personEl = ps.singleOrNull { dataOf(it) == person }
        assertTrue("深色未选中里没找到人物 path,无法校验 alpha", personEl != null)
        assertEquals("深色未选中人物应当 fillAlpha=0.6", "0.6", alphaOf(personEl!!))

        // 两颗星点:大星含 L93.8,31.2,小星含 L81.4,22.6
        val sparkles = ps.filter {
            dataOf(it).contains("L93.8,31.2") || dataOf(it).contains("L81.4,22.6")
        }
        assertEquals("深色未选中应当有两条星点 path,实际=${sparkles.size}", 2, sparkles.size)
        for (s in sparkles) {
            assertEquals("深色未选中星点应当 fillAlpha=0.6,实际='${alphaOf(s)}'", "0.6", alphaOf(s))
        }
    }
}
