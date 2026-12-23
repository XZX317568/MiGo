package me.hyperpods.bridge.widget

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import me.hyperpods.bridge.ui.AppFeature
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.BuildConfig
import org.w3c.dom.Element
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** Desktop battery integration belongs to the official system widget, not an AppWidget clone. */
class OfficialWidgetOnlyTest {
    private fun main(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val main = File(dir, "src/main")
            if (File(main, "AndroidManifest.xml").isFile) return main
            dir = dir.parentFile
        }
        error("Module root missing")
    }
    private fun source(path: String) = File(main(), path).readText()

    @Test fun noAppWidgetProviderIsRegisteredAndNoQuickSettingsTileRemains() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(main(), "AndroidManifest.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        val receivers = doc.getElementsByTagName("receiver")
        for (i in 0 until receivers.length) {
            val receiver = receivers.item(i) as Element
            assertFalse(receiver.getAttributeNS(ns, "name").contains("WidgetProvider"))
        }
        val metadata = doc.getElementsByTagName("meta-data")
        for (i in 0 until metadata.length) {
            assertNotEquals("android.appwidget.provider", (metadata.item(i) as Element).getAttributeNS(ns, "name"))
        }
        // 2026-11-13 B1b / D-16：快捷设置磁贴也取消了 —— 桌面与 QS 两边都不许再注册我们的入口。
        assertFalse(source("AndroidManifest.xml").contains(".widget.AirPodsTileService"))
        assertFalse(source("AndroidManifest.xml").contains("android.service.quicksettings.action.QS_TILE"))
    }

    @Test fun neitherLayoutNorDispatcherCanAddTheRetiredWidgetsOrTile() {
        assertFalse("add_widget" in AppFeature.ACTIONS)
        // 2026-11-13 B1b/D-16：磁贴连同 App 的「如何添加磁贴」行一起退役，动作名也不许再登记。
        assertFalse("add_tile 已随磁贴退役", "add_tile" in AppFeature.ACTIONS)
        val activity = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertFalse(activity.contains("requestPinAppWidget"))
        assertFalse(activity.contains("ACTION_ADD_WIDGET"))
        assertFalse(activity.contains("ACTION_ADD_TILE"))
        assertFalse(activity.contains("tile_add_steps"))
        // 系统仍没有公开 SDK 能一键加磁贴，隐藏 API 那条路当年就被否掉了，别借机加回来。
        assertFalse(
            "不许用隐藏 API 一键添加磁贴",
            activity.contains("StatusBarManager.requestAddTileService(") ||
                activity.contains("TileService.requestAddTileService(")
        )
        val layouts = File(main(), "res/layout").listFiles()!!.filter { it.extension == "xml" }
        assertTrue(layouts.none { it.readText().contains("action:add_widget") })
        assertTrue("关于页不许再留「加磁贴」行", layouts.none { it.readText().contains("action:add_tile") })
    }

    @Test fun retiredRefreshWorkIsGoneAndTheOfficialFeedIsPreserved() {
        for (file in listOf("AirPodsControlService.kt", "InternalControlService.kt")) {
            val service = source("java/me/hyperpods/bridge/service/$file")
            assertFalse(service.contains("AirPodsBatteryWidgetProvider"))
            assertFalse(service.contains("AirPodsModeWidgetProvider"))
        }
        val service = source("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue("Keep the shared snapshot (diagnostics + hub launcher still read it)",
            service.contains("BatterySnapshotStore.write("))
        assertTrue("Keep the official widget charging feed", service.contains("Intent(WidgetChargeContract.ACTION)"))
        val entry = source("java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue(entry.contains("SecurityCenterBatteryHook.installWithClassLoader("))
        if (BuildConfig.PUBLIC_ARTWORK) {
            assertFalse(File(main().parentFile.parentFile, "build/generated/publicArtwork/assets/widgetpatch").exists())
            assertTrue(source("java/me/hyperpods/bridge/service/OfficialWidgetPatcher.kt").contains("PublicWidgetLabels.render(asset)"))
        } else {
            assertTrue(File(main(), "assets/widgetpatch/hp_bud_left.webp").isFile)
        }
    }
}
