package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

class AppListeningPreferencesTest {
    private fun source(path: String): String = File("src/$path").readText()
    // Real shared-row/Settings visibility and first-frame behavior are exercised by
    // SettingsUiSnapshotReplayTest; keep the untouched App hold-page wiring contract here.
    @Test fun holdPageKeepsTheThreeStateAllowOffContract() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("Pro 2/3 按住页区分许可格的可见性和操作许可",
            main.contains("offSegmentEnabled(HpControlBus.allowOffOrNull())"))
        assertTrue(main.contains("!requiresOffPermission ||"))
        assertFalse("不再把 allow_off 读取失败折成 false", main.contains("read(false) { it.getToggle(\"allow_off\") }"))
    }
    @Test fun obsoleteVisibilityAndRestrictionSwitchesAreRemoved() {
        assertNull(AppFeature.parse("switch:show_off_mode"))
        for (page in listOf("page_more.xml", "page_sounds.xml")) {
            val xml = source("main/res/layout/$page")
            assertFalse(xml.contains("show_off_mode"))
            assertFalse(xml.contains("toggle:allow_off"))
        }
    }
    @Test fun pageRefreshNeverWritesOrChoosesAnotherMode() {
        val app = source("main/java/me/hyperpods/bridge/ui/IosSegmented.kt")
        val refresh = app.substringAfter("private fun syncFromState()").substringBefore("/** 整条控件")
        assertFalse(refresh.contains("selectNoiseMode("))
        assertFalse(refresh.contains("setToggle("))
    }
}
