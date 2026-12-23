package me.hyperpods.bridge.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 3 守卫：values 与 values-en 的字符串键集合必须完全一致。
 * 以后往 values 加一条中文而忘了英文，这里立刻红 —— 不等真机切语言才发现。
 */
class LocalizationParityTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res/values").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun stringNames(dir: File): Set<String> {
        val names = sortedSetOf<String>()
        val files = dir.listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }
            ?: emptyArray()
        assertTrue("没找到字符串资源文件：${dir.path}", files.isNotEmpty())
        for (f in files) {
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
                .newDocumentBuilder().parse(f)
            assertEquals("resources", doc.documentElement.tagName)
            val nodes = doc.documentElement.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val e = nodes.item(i)
                val attrs = e.attributes
                val name = attrs.getNamedItem("name").nodeValue
                val translatable = attrs.getNamedItem("translatable")?.nodeValue
                if (translatable == "false") continue
                assertTrue("$f 里 $name 的文案不能为空", e.textContent.isNotBlank())
                names += name
            }
        }
        return names
    }

    @Test
    fun everyTranslatableStringHasAnEnglishCounterpart() {
        val root = moduleDir()
        val zh = stringNames(File(root, "src/main/res/values"))
        val en = stringNames(File(root, "src/main/res/values-en"))
        val missingInEn = zh - en
        val extraInEn = en - zh
        assertTrue(
            "values-en 缺这些键（补英文或标 translatable=false）：$missingInEn",
            missingInEn.isEmpty()
        )
        assertTrue(
            "values-en 多出这些键（中文侧没有对应条目）：$extraInEn",
            extraInEn.isEmpty()
        )
        assertEquals("中英条目数应一致", zh.size, en.size)
    }
}
