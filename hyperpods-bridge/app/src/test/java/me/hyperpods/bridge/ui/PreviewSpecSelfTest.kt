package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 守卫的自测：**它必须能红**。
 *
 * 2026-10-10 两次踩坑（路径算错、正则漏引号）都表现为"守卫永远通过"，这类失效比没有守卫更危险。
 * 这里喂两个样本：干净的 → 不该报；掺了一个真实源里没有的标题 → 必须报出来。
 */
class PreviewSpecSelfTest {

    private val sources = "提示音音量 助听器 对话增强 单耳降噪 自适应音频强度 轻扫控制音量 入睡时暂停媒体"

    @Test
    fun parsesTitlesFromTheRowSpecFormat() {
        val sample = "\n  ['a11y',    { t:'提示音音量', s:'当前 80%', k:'value' }],\n  ['health',  { t:'助听器', s:'按 Apple 的助听功能开启', k:'switch' }],\n"
        assertEquals(listOf("提示音音量", "助听器"), PreviewSpec.titles(sample))
    }

    @Test
    fun reportsTitlesThatNoLongerExistInSources() {
        val clean = "  ['health', { t:'助听器' }],\n"
        assertEquals("干净的样本不该报任何东西", emptyList<String>(), PreviewSpec.staleTitles(clean, sources))

        val stale = "  ['health', { t:'听力辅助模式' }],\n"   // 旧名字：源里已改成「助听器」
        assertEquals("旧名字必须被报出来（否则守卫是摆设）", listOf("听力辅助模式"), PreviewSpec.staleTitles(stale, sources))
    }

    @Test
    fun allowedListSuppressesPreviewOnlyTitles() {
        val sample = "  ['page', { t:'已连接' }],\n"
        assertTrue("不写进白名单就该报", PreviewSpec.staleTitles(sample, sources).isNotEmpty())
        assertEquals("写进白名单就不该报", emptyList<String>(), PreviewSpec.staleTitles(sample, sources, setOf("已连接")))
    }
}
