package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 预览台（docs/ui-preview/index.html）里的**行标题**必须仍然是真实源里存在的文案。
 *
 * 背景：注入页预览台是**手写规格**（不是从布局生成的），2026-10-10 就脱过节 —— 改名后源码是
 * 「对话增强 / 助听器 / 提示音音量」，预览台里还停着「环境人声增强 / 听力辅助模式 / 提示声音量」，
 * 于是"审阅材料"骗人。这条守卫让下一次脱节立刻红。
 *
 * 范围：只查 ROWS 表里的 t（标题），不查 s（副标题/动态值，例如"当前 80%"本来就是占位）。
 */
class PreviewSpecMatchesSourcesTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    /** 预览台里允许出现的"只属于预览台"的标题（图例/占位）。加之前必须写理由。 */
    private val previewOnly = setOf(
        "已连接", "未连接", "正在连接"      // 状态文案：App 头部自 appui16 起不再显示状态
    )

    @Test
    fun previewRowTitlesStillExistInRealSources() {

        val root = moduleDir().parentFile?.parentFile ?: error("模块目录没有仓库根")
        val preview = File(root, "docs/ui-preview/index.html")
        // 预览台没有随 2026-11-12 的 Mac 迁移包带过来；文件不在时跳过（计入 skipped），补回后自动恢复守卫。
        assumeTrue("注入页预览台不在本机，跳过：" + preview.path, preview.isFile)

        val sources = buildString {
            append(File(moduleDir(), "src/main/java/me/hyperpods/bridge/xposed").walkTopDown()
                .filter { it.isFile && it.extension == "kt" }.joinToString("\n") { it.readText() })
            append(File(moduleDir(), "src/main/res/values/strings.xml").readText())
        }

        val titles = PreviewSpec.titles(preview.readText())
        assertTrue("预览台里一行都没解析出来，守卫本身失效了", titles.size >= 8)

        val stale = PreviewSpec.staleTitles(preview.readText(), sources, previewOnly)
        assertEquals("预览台里这些标题在真实源里已经找不到（改名只改了一处？）：" + stale, emptyList<String>(), stale)
    }

}
