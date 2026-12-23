package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 资源键存在不代表已正确展示：刷新也必须解析，不能覆盖正确的初始文案。 */
class PreferenceSummaryLocalizationTest {
    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/xposed/NativeFeatureStateRenderer.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("找不到 NativeFeatureStateRenderer.kt")
    }

    private fun syncLoop(table: String): String {
        val sync = source().substringAfter("fun syncPreferenceStates(screen: Any) {")
            .substringBefore("private fun micModeLabel(")
        val anchor = "for (item in $table) {"
        assertTrue("状态回填必须仍包含 $table", sync.contains(anchor))
        return sync.substringAfter(anchor).substringBefore("\n            }")
    }

    @Test
    fun toggleRefreshResolvesSummaryInsteadOfDisplayingItsResourceKey() {
        val loop = syncLoop("BOOL_TOGGLE_UI")
        assertTrue("功能说明必须解析本地化资源",
            loop.contains("ModuleStrings.resolve(rowCtx, item.summary)"))
        assertTrue("来源（上次读取 / 本机设置 / 已发送）沿用同一套本地化状态",
            loop.contains("withStatus(rowCtx, c, item.id, ModuleStrings.resolve(rowCtx, item.summary))"))
        assertTrue("未知值仍显示本地化的未读取",
            loop.contains("withStatus(rowCtx, c, item.id, ModuleStrings.resolve(rowCtx, \"device_info_unread\"))"))
        assertTrue(loop.contains("NativePreferenceAccess.setIfChanged(p, \"Summary\", summary as CharSequence)"))
        assertFalse(loop.contains("\"setSummary\", item.summary as CharSequence"))
        assertTrue("整张表都经过同一刷新入口", loop.contains("\"hyperpods_toggle_\${item.id}\""))
    }

    @Test
    fun choiceRefreshResolvesSelectedAndUnreadLabels() {
        val loop = syncLoop("CHOICE_UI")
        assertTrue(loop.contains("ModuleStrings.resolve(rowCtx, it)"))
        assertTrue(loop.contains("ModuleStrings.resolve(rowCtx, \"device_info_unread\")"))
        assertFalse("不能退回资源编号", loop.contains("?: item.options.getOrNull(idx)"))
        assertFalse("未读取也必须本地化", loop.contains("\"N/A\""))
    }

    // Missing-context state/text behavior is executed with contextless recording rows in
    // SettingsUiSnapshotReplayTest, independent of renderer helper names or source order.
}
