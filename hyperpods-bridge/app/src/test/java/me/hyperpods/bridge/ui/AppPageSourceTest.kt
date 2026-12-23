package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 每个页面都要说得出出处（同注入侧的 SectionAppleSourceTest）。
 *
 * 缘起（2026-10-10）：App 侧一直没有这张表，于是"哪些页面是照官方做的、哪些是我们自己加的"只存在于我的记忆里。
 */
class AppPageSourceTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    @Test
    fun everyPageFileDeclaresItsSource() {
        val layoutKeys = File(moduleDir(), "src/main/res/layout").listFiles()!!
            .map { it.name }
            .filter { it.startsWith("page_") && it.endsWith(".xml") }
            .mapNotNull { appPageKeyOf(it) }
            .sorted()
        assertEquals(
            "APP_PAGE_SOURCE 必须与 res/layout/page_*.xml 一一对应 —— 加了页面就要说出它凭什么存在",
            layoutKeys,
            APP_PAGE_SOURCE.keys.sorted()
        )
        // 上面那条集合相等已经能拦住本轮这两处改动；这里点名，报错时一眼看出是哪一轮的约定：
        assertTrue(
            "新增的「版本」页必须说出出处（2026-10-11：主页「关于」段的「版本 ›」点进去）",
            "version" in APP_PAGE_SOURCE
        )
        assertTrue(
            "帮助与设置保留 more 路由，日常扩展各有自己的用途入口",
            "more" in APP_PAGE_SOURCE
        )
        assertTrue("头部动作页说明本机扩展来源", APP_PAGE_SOURCE.getValue("head_gestures").startsWith("自有："))
        assertFalse("页面来源不能继续登记退役的有线、Beats 或旋钮入口",
            APP_PAGE_SOURCE.values.any { it.contains("有线耳机") || it.contains("Powerbeats") || it.contains("数码旋钮") })
    }

    @Test
    fun sourcesAreLabelledAndEveryAppleCorePageIsPreserved() {
        for ((page, source) in APP_PAGE_SOURCE) {
            assertTrue("页面 $page 没写来源", source.isNotBlank())
            assertTrue(
                "页面 $page 的来源必须二选一：Apple：… 或 自有：…（现在是「$source」）",
                source.startsWith("Apple：") || source.startsWith("自有：")
            )
        }
        for (page in listOf("home", "device", "version", "sounds", "gestures", "a11y", "battery", "find", "eq", "hha", "hpp")) {
            assertTrue("Apple 核心页面 $page 必须保留真实出处", APP_PAGE_SOURCE.getValue(page).startsWith("Apple："))
        }
        assertTrue("系统显示是已有本机扩展的目录，不冒充 Apple 功能", APP_PAGE_SOURCE.getValue("presentation").startsWith("自有："))
    }
}
