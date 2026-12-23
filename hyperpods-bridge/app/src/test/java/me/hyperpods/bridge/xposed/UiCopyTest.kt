package me.hyperpods.bridge.xposed

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UiCopy 阶段 3 新口径：文案住在资源里，这里守两件事 ——
 * ① 纯格式化函数（percent/bandValue）不依赖资源，照旧直测；
 * ② UiCopy 引用的每个资源 key 在 values 与 values-en 都存在（漏译立刻红）。
 */
class UiCopyTest {

    @Test
    fun percentAndBandValueDifferOnPurpose() {
        assertEquals("70%", UiCopy.percent(70))
        assertEquals("70", UiCopy.bandValue(70))
    }

    @Test
    fun everyReferencedKeyExistsInBothLanguages() {
        val moduleRoot = moduleRoot()
        val zh = stringNames(File(moduleRoot, "src/main/res/values"))
        val en = stringNames(File(moduleRoot, "src/main/res/values-en"))
        val keys = listOf(
            "inject_copy_connecting", "inject_copy_control_connecting",
            "inject_copy_control_disconnected", "inject_copy_control_standby",
            "inject_copy_allow_off_required", "inject_copy_mode_standby_retry",
            "inject_copy_foreground_not_running", "inject_copy_set_failed",
            "inject_copy_chime_volume_toast", "btn_confirm", "btn_cancel",
            "mode_change_unconfirmed", "mode_change_send_failed"
        )
        val missing = keys.filter { it !in zh || it !in en }
        assertTrue("UiCopy 引用的 key 缺失（中/英）：$missing", missing.isEmpty())
    }

    @Test
    fun uiCopySourceHasNoChineseLiteralsLeft() {
        // 文案已迁资源：UiCopy.kt 里不该再出现中文字符串字面量（注释除外）
        val source = File(moduleRoot(), "src/main/java/me/hyperpods/bridge/xposed/UiCopy.kt").readText()
        val codeOnly = source.lineSequence()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
            .joinToString("\n")
        assertTrue(
            "UiCopy.kt 里还有中文字面量：\n" + codeOnly.lineSequence().filter { containsHan(it) }.joinToString("\n"),
            codeOnly.lineSequence().none { containsHan(it) }
        )
    }

    private fun containsHan(line: String): Boolean =
        line.any { it.code in 0x4E00..0x9FFF }

    private fun moduleRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res/values").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun stringNames(dir: File): Set<String> {
        val names = sortedSetOf<String>()
        for (f in dir.listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }.orEmpty()) {
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
                .newDocumentBuilder().parse(f)
            val nodes = doc.documentElement.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                names += nodes.item(i).attributes.getNamedItem("name").nodeValue
            }
        }
        return names
    }
}
