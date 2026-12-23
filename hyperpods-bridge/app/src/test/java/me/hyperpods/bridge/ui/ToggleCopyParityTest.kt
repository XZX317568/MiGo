package me.hyperpods.bridge.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import me.hyperpods.bridge.xposed.BOOL_TOGGLE_UI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨面文案守卫（阶段 3 新口径）：注入侧 BOOL_TOGGLE_UI 的 title/summary 都是**资源 key**。
 * 一致性 = 每个 key 在 values 与 values-en 都真实存在 —— 两界面从此取同一条资源，
 * "改一处忘另一处"在结构上不可能了。
 */
class ToggleCopyParityTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res/values").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun namesOf(dir: File): Set<String> {
        val out = sortedSetOf<String>()
        for (f in dir.listFiles { d -> d.name.startsWith("strings") && d.name.endsWith(".xml") }.orEmpty()) {
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
                .newDocumentBuilder().parse(f)
            val nodes = doc.documentElement.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                out += nodes.item(i).attributes.getNamedItem("name").nodeValue
            }
        }
        return out
    }

    @Test
    fun everyToggleTitleAndSummaryKeyExistsInBothLanguages() {
        val zh = namesOf(File(moduleDir(), "src/main/res/values"))
        val en = namesOf(File(moduleDir(), "src/main/res/values-en"))
        val missingZh = BOOL_TOGGLE_UI.filter { it.title !in zh || it.summary !in zh }
        val missingEn = BOOL_TOGGLE_UI.filter { it.title !in en || it.summary !in en }
        assertTrue("注入侧开关引用的 key 在中文资源里缺失：${missingZh.map { it.id }}", missingZh.isEmpty())
        assertTrue("注入侧开关引用的 key 缺英文：${missingEn.map { it.id }}", missingEn.isEmpty())
        // 表必须仍然全覆盖（防止有人删行让守卫退化）
        assertEquals("BOOL_TOGGLE_UI 的开关数不对（删行要过这关）", 12, BOOL_TOGGLE_UI.size)
    }

    /** 副标题的资源值里不许夹带实现注记（OI-H2 的教训，阶段 3 后查的是资源侧）。 */
    @Test
    fun summariesCarryNoImplementationNotes() {
        val zhValues = File(moduleDir(), "src/main/res/values").listFiles { d ->
            d.name.startsWith("strings") && d.name.endsWith(".xml")
        }.orEmpty().flatMap { f ->
            Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
                .findAll(f.readText()).map { it.groupValues[1] to it.groupValues[2] }.toList()
        }.toMap()
        val offenders = BOOL_TOGGLE_UI.filter { item ->
            val text = zhValues[item.summary].orEmpty()
            text.contains("默认开启") || text.contains("协议") || text.contains("AACP")
        }.map { it.id }
        assertTrue("这些开关的副标题把实现注记写到用户界面上了：$offenders", offenders.isEmpty())
    }
}
