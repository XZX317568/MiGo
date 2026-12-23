package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * The self-check card must exist on a page that is reachable exactly when something is wrong —
 * i.e. it has to survive a disconnected, model-unknown session.
 */
class DailyReadinessUiTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    /**
     * 自检卡的"通知"那一行不能只看 App 级开关：用户可以单独关掉「常驻服务」那条 channel，
     * 而 Android 14+ 会对长期不可见的前台服务限制/回收 —— 卡片却仍显示一切正常。
     */
    @Test
    fun theNotificationCheckAlsoLooksAtTheForegroundChannel() {
        val source = read("src/main/java/me/hyperpods/bridge/ui/DiagnosticsModel.kt")
        assertTrue("要查 channel", source.contains("getNotificationChannel("))
        assertTrue("channel 被关掉要算不通过", source.contains("IMPORTANCE_NONE"))
        val service = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue("channel id 要由服务对外暴露，不能各写一份", service.contains("internal const val FOREGROUND_CHANNEL_ID"))
    }

    private val lab: String get() = read("src/main/res/layout/page_lab.xml")
    private val feature: String get() = read("src/main/java/me/hyperpods/bridge/ui/AppFeature.kt")
    private val table: String get() = read("src/main/java/me/hyperpods/bridge/ui/AppFeatureTable.kt")
    private val activity: String get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
    private val strings: String get() = read("src/main/res/values/strings.xml")

    @Test
    fun theCardLivesOnTheTroubleshootingPage() {
        assertTrue(lab.contains("me.hyperpods.bridge.ui.DiagnosticsView"))
        assertTrue(lab.contains("@+id/diagnosticsView"))
        assertTrue(activity.contains("diagnosticsModel.state.observe(this)"))
        for (action in listOf("BACKGROUND", "AUTOSTART", "NOTIFICATIONS")) {
            assertTrue(activity.contains("DiagnosticAction.$action ->"))
        }
    }

    @Test
    fun everyRowNameIsRegisteredAsANamedChannel() {
        listOf("daily_readiness", "background_unrestricted", "autostart", "notifications").forEach {
            assertTrue("AppFeature 里缺 $it", feature.contains("\"$it\""))
        }
    }

    @Test
    fun theThreeEntriesSurviveAModelUnknownSession() {
        val baseline = table.substringAfter("private val BASELINE_ACTIONS")
        listOf("background_unrestricted", "autostart", "notifications").forEach {
            assertTrue("断连/型号未知时 $it 也要显示", baseline.contains("\"$it\""))
        }
    }

    @Test
    fun everyEntryOpensARealSystemPage() {
        assertTrue(activity.contains("ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS"))
        assertTrue(activity.contains("AutoStartManagementActivity"))
        assertTrue("自启动页不存在时要回退应用详情页", activity.contains("ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertTrue(activity.contains("ACTION_APP_NOTIFICATION_SETTINGS"))
        assertTrue("跳转失败必须可见", activity.contains("toast_autostart_manual"))
    }

    @Test
    fun theCopyIsInResourcesNotInTheLayout() {
        listOf(
            "daily_ready", "daily_issues", "daily_item_background", "daily_item_battery",
            "daily_item_notifications", "daily_item_bluetooth", "row_background_unrestricted",
            "row_autostart", "row_notifications", "toast_autostart_manual"
        ).forEach { assertTrue("strings.xml 缺 $it", strings.contains("name=\"$it\"")) }
    }
}
