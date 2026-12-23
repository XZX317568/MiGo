package me.hyperpods.bridge.widget

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A widget whose control process died must not keep showing the last reading forever: the provider
 * consults [WidgetPresentation], and the staleness check is re-run even when nothing is pushed.
 */
class WidgetSurfaceTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val provider: String get() = read("src/main/java/me/hyperpods/bridge/widget/AirPodsBatteryWidgetProvider.kt")
    private val info: String get() = read("src/main/res/xml/widget_airpods_battery_info.xml")
    private val service: String get() = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
    private val modeProvider: String
        get() = read("src/main/java/me/hyperpods/bridge/widget/AirPodsModeWidgetProvider.kt")
    private val modeInfo: String get() = read("src/main/res/xml/widget_airpods_mode_info.xml")

    @Test
    fun theProviderChecksTheSnapshotAgeBeforeShowingLevels() {
        assertTrue("连接与本次启动的完整快照必须共同决定电量可见性",
            provider.contains("snap.connected && WidgetPresentation.snapshotIsFresh(snap)"))
        assertTrue(provider.contains("WidgetPresentation.hasSupportedIdentity(snap.modelNumber, snap.deviceAddress)"))
        assertTrue("陈旧时必须走空环分支", provider.contains("active = showLevels &&"))
    }

    @Test
    fun theWidgetReEvaluatesStalenessWithoutAPush() {
        assertTrue("必须开启周期性重绘（0 会让陈旧判定永远跑不到）",
            Regex("android:updatePeriodMillis=\"\\d{4,}\"").containsMatchIn(info))
    }

    /**
     * 模式磁贴：渲染用快照里的模式，点一下切下一个 —— 且必须走**通知动作同一条**命令通道，
     * 否则小部件里自己起后台服务会被系统拦掉，表现成"点了没反应"。
     */
    /**
     * 2026-10-20 审查 S2-11：模式磁贴也必须做陈旧判定。
     *
     * 电池磁贴已经复用了 [WidgetPresentation.showLevels]，模式磁贴当初漏了 ——
     * 服务被 ROM 杀掉后快照永不刷新，磁贴就**永远显示上次那个模式**，
     * 而且还会拿这个陈旧的 mode 去算"下一个模式"，点一下跳到跟当前状态无关的一格。
     * layout 注释与本文的 `theWidgetReEvaluatesStalenessWithoutAPush` 都声称它做了陈旧判定，
     * 实际代码里没有 —— 注释撒谎比没注释更糟。
     */
    @Test
    fun theModeTileAppliesTheSameStalenessCheckAsTheBatteryTile() {
        assertTrue(
            "模式磁贴必须复用同一时间判据，但控制待命不等于快照陈旧",
            modeProvider.contains("WidgetPresentation.snapshotIsFresh(snapshot)")
        )
        assertTrue(
            "旧动作的时间戳合同仍保留，显示新鲜度由完整快照提供本次启动的经过时间",
            modeProvider.contains("snapshot.updatedMs")
        )
        assertTrue("只有新鲜且控制在线的模式才能用于点击切换",
            modeProvider.contains("val usable = fresh && snapshot.connected && model.supportsNoiseMode(snapshot.mode)"))
        assertTrue(modeProvider.contains("WidgetPresentation.hasSupportedIdentity(snapshot.modelNumber, snapshot.deviceAddress)"))
    }

    @Test
    fun theModeTileRendersTheSnapshotAndCyclesThroughTheSameChannelAsNotifications() {
        assertTrue(modeProvider.contains("BatterySnapshotStore.read(context)"))
        assertTrue(modeProvider.contains("ModeCycle.next("))
        assertTrue("点击必须走 InternalControlService 的 noise extra",
            modeProvider.contains("InternalControlService::class.java).putExtra(\"noise\", mode)"))
        assertTrue("按模式区分 request code，否则 PendingIntent 会沿用旧 extras",
            modeProvider.contains("200 + mode"))
        assertTrue("已下架的 App 小组件不能继续被服务刷新",
            !service.contains("AirPodsModeWidgetProvider.refreshAll(this)"))
        assertTrue("磁贴也要周期性重绘（陈旧时翻成未连接）",
            Regex("android:updatePeriodMillis=\"\\d{4,}\"").containsMatchIn(modeInfo))
    }

    @Test
    fun theServiceRefreshesTheSnapshotOnStateChangesAndOnUnlock() {
        assertTrue(service.contains("publishWidgetState()"))
        val screenOnBlock = service
            .substringAfter("Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT ->")
            .substringBefore("Intent.ACTION_SCREEN_OFF ->")
        assertTrue(
            "亮屏/解锁路径也要刷新且不得冷启动后端",
            screenOnBlock.contains("readState { backend ->") &&
                service.contains("if (destroyed || !backendHolder.isInitialized()) return") &&
                screenOnBlock.contains("publishWidgetState(frame.device)")
        )
    }
}
