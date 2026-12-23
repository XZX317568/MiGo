package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户报：刷视频一会儿画面停住、然后弹快连弹窗。
 *
 * 规则只有一条 —— **媒体正在播放时不弹**。这里同时钉住"规则本身"和"两个入口都真的走了它"，
 * 免得以后只挡住 dialog、忘了 activity 兜底，视频照样被打断。
 */
class FastConnectInterruptionPolicyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val repair: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/xposed/NativeFastConnectRepair.kt").readText()

    @Test
    fun mediaPlaybackSuppressesThePopup() {
        assertTrue(FastConnectInterruptionPolicy.shouldSuppress(mediaActive = true))
        assertFalse(FastConnectInterruptionPolicy.shouldSuppress(mediaActive = false))
    }

    @Test
    fun bothEntryPointsConsultThePolicy() {
        assertTrue("dialog 入口要挡", repair.contains("hook(type, \"showFastConnectDialog\""))
        assertTrue("activity 兜底也要挡", repair.contains("hook(type, \"startConnectActivity\""))
        assertTrue("两边都必须问同一个策略",
            Regex("mediaActive\\(").findAll(repair).count() >= 3)
        // 2026-10-18：判据从"只判播放中"升级为"播放中 / 已连着 / 已让出"三者任一（island1），
        // 因为只判播放中时，超级岛会在没放声音时照样弹「正在连接」并带一次断音。
        assertTrue("策略必须真的被调用", repair.contains("FastConnectInterruptionPolicy.shouldSuppressSheet("))
        assertTrue("要带上「已连着」这一条", repair.contains("profilesConnected(context)"))
        assertTrue("被挡时要留一行日志，别静默",
            repair.contains("cancelled: interruption policy matched"))
    }
}
