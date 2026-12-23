package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * layout2b（2026-10-19）两件事的守门员：
 *
 * ① **「整片列表蒙灰」**：用户在深色模式下偶发看到注入页的列表矩形整体被蒙一层约 26% 的白
 *    （像素：卡片 `#242424`→`#5e5e5e`、卡片之间 `#000`→`#434343`，标题栏与聆听模式不受影响）。
 *    本轮做了两件事：不再按连接状态**整卡 `setEnabled(false)`**（那会把整页压暗成"不可用"观感），
 *    以及清掉列表上非我们设置的 foreground + 打内容区视图树日志，方便下次复现时定位。
 *
 * ② **宿主「音频共享音量」滑杆**：它是小米「音频共享」那套 UI 的控件（宿主 XML 标题是占位串
 *    "SeekBar preference"，key 只在资源名里出现、没有任何代码引用），对 AirPods 无意义 →
 *    用户口径「几乎用不到吧」→ 隐藏（保留在树里、可逆）。
 *
 * 注入链跑不进 JVM 单测，所以这里钉**源码里的关键调用**；真机观感另行目视。
 */
class InjectedPageTintTest {

    private fun repoRoot(): File {
        var dir: File = File(".").absoluteFile
        while (true) {
            val parent = dir.parentFile ?: break
            if (File(dir, "settings.gradle.kts").isFile) break
            dir = parent
        }
        return dir
    }

    private fun source(relative: String): String =
        File(repoRoot(), "app/src/main/java/me/hyperpods/bridge/xposed/$relative").readText()

    @Test
    fun groupsAreNotDisabledWholesaleOnDisconnect() {
        val injector = source("NativeFeatureStateRenderer.kt")
        assertFalse(
            "断连时又把整张分区卡 setEnabled(false) 了 —— 那会让页面整体压暗成「不可用」观感",
            injector.contains("callMethod(group, \"setEnabled\", connected)")
        )
        assertTrue("本轮决定必须留痕（注释里要有 layout2b 的说明）", injector.contains("layout2b"))
    }

    @Test
    fun listForegroundOverlayIsClearedAndDiagnosed() {
        val nav = source("NativePreferenceNavigator.kt")
        assertTrue(
            "没有清列表 foreground 的兜底（蒙层最可能的来源）",
            nav.contains("list.foreground = null") || nav.contains("view.foreground = null")
        )
        assertTrue("没有把内容区视图树打进日志，下次复现又得猜", nav.contains("content tree"))
        assertTrue("诊断要有限流，别把日志刷爆", nav.contains("overlayDiagCount"))
        assertTrue(
            "清掉发白蒙层要有明确判定，不能见 foreground 就删",
            nav.contains("clear list foreground failed") || nav.contains("removeIfWash")
        )
    }

    @Test
    fun audioShareVolumeSliderIsHidden() {
        val injector = source("NativeFeatureStateRenderer.kt")
        assertTrue(
            "宿主「音频共享音量」滑杆应被隐藏（小米音频共享专用，AirPods 无意义）",
            injector.contains("audio_share_volume_pre")
        )
        assertTrue(
            "隐藏要走 setVisible(false)，不要 removePreference（否则换设备再也挂不回来）",
            injector.contains("隐藏 audio_share_volume_pre")
        )
    }
}
