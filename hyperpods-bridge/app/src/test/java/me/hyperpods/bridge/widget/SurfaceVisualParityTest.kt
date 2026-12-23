package me.hyperpods.bridge.widget

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 复核 L5/T2：三面共用一张模式表；App 的 20 分钟阈值必须有单一来源。 */
class SurfaceVisualParityTest {

    private fun text(rel: String) = File("src/main/java/me/hyperpods/bridge/$rel").readText()
    private fun res(rel: String) = File("src/main/res/$rel").readText()

    @Test fun theWidgetAndTheAppShareOneModeTable() {
        val widget = text("widget/AirPodsModeWidgetProvider.kt")
        val segmented = text("ui/IosSegmented.kt")
        val service = text("service/AirPodsControlService.kt")
        assertTrue(service.contains("NotificationCardRenderer(this).build"))
        listOf("桌面组件" to widget, "App 分段控件" to segmented).forEach { (label, source) ->
            assertTrue("$label 要走 ModeVisuals", source.contains("ModeVisuals"))
            assertFalse("$label 不许再各自抄一份标签表", source.contains("-> R.string.mode_anc"))
            assertFalse("$label 不许再各自抄一份图标表", source.contains("-> R.drawable.ic_mode_anc"))
        }
    }

    /** B1b/D-16：磁贴整块取消 —— 磁贴这一面不再存在，别把它当"第四面"继续维护。 */
    @Test fun theQuickSettingsTileSurfaceIsGone() {
        for (gone in listOf("AirPodsTileService.kt", "TileClick.kt", "TilePresentation.kt", "TileNudgePolicy.kt")) {
            assertFalse("$gone 必须已随磁贴删除",
                File("src/main/java/me/hyperpods/bridge/widget/$gone").exists())
        }
    }

    /** B1a/D-18：通知压成一行固定运行提示，它不再是「模式面」——模式表不许再被搬回通知。 */
    @Test fun theNotificationIsNoLongerAModeSurface() {
        val notification = text("service/NotificationCardRenderer.kt")
        assertFalse("通知里不许出现模式标签表", notification.contains("ModeVisuals"))
        assertFalse("通知里不许出现模式动作", notification.contains("notification_card_anc"))
        assertFalse("通知里不许出现待切/失败相位文案", notification.contains("notification_card_pending"))
        assertFalse("通知里不许再有可点的模式行", notification.contains("notification_modes"))
    }

    @Test fun theStaleThresholdHasOneSource() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue(
            "App 的 20 分钟阈值必须引用共享常量",
            main.contains("BatteryDisplaySnapshot.from(shared)") &&
                SourceTree.unit(SourceUnit.PROTOCOL_SESSION).contains("BatteryFreshness.isFresh(lastBatteryReadingAtMs,")
        )
        assertFalse("别硬编码 1200000", main.contains("1200000"))
        assertEquals(20L * 60L * 1000L, me.hyperpods.bridge.protocol.BatteryFreshness.STALE_AFTER_MS)
        assertTrue("续期说明", res("values/strings.xml").contains("widget_mode_expired"))
    }
}
