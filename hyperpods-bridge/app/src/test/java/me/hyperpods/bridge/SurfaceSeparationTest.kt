package me.hyperpods.bridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * App must not load Xposed. Settings keeps native surfaces except the explicitly shared mode row.
 *
 *  - **注入页**（xposed/）＝ 系统设置里的那几行 → 样式必须**澎湃原生**（miuix / androidx.preference），
 *    用户明确要求共用的聆听模式条除外；其余页面仍保持宿主原生组件。
 *  - **App**（ui/）＝ 一比一复刻 Apple 界面 → 只许碰自己的视图类，**绝不许**引用 me.hyperpods.bridge.xposed.*
 *    （App 进程没有 Xposed 环境，一旦引用就是 NoClassDefFoundError 级别的崩）。
 *
 * 为什么值得一条测试：这两类越界**都不会编译报错**（同一个模块、同一个类路径），
 * 只会在真机上表现为"系统页突然一股 iOS 味"或"打开 App 就闪退"。2026-10-10 加。
 */
class SurfaceSeparationTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/java").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun sources(sub: String): List<File> =
        File(moduleDir(), "src/main/java/me/hyperpods/bridge/" + sub)
            .walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** iOS 那一套的痕迹：App 侧自己的令牌/类名/颜色/细线。注入页出现任何一个都算越界。 */
    private val iosMarkers = listOf(
        "hp_ios", "hp_card_radius", "hp_row_min_height", "hp_row_subtitle_gap",
        "hp_header_top_gap", "hp_switch_width", "HpText.",
        "IosSwitch", "IosCard", "IosRow", "IosSegmented", "IosOptionRow", "IosBatteryView", "IosDivider",
        "#007AFF", "#0A84FF", "#34C759", "#FF3B30", "#F2F2F7", "#1C1C1E", "0.33"
    )

    @Test
    fun injectedPageStaysHyperOsNative() {
        val files = sources("xposed")
        assertTrue("没找到注入侧源码，测试本身失效了", files.size >= 3)
        val hits = ArrayList<String>()
        for (file in files) {
            // 2026-10-16: Settings shares only interaction; its icons and labels come from the host.
            // The adapter must opt into the host appearance (guarded separately).
            if (file.name == "NativeAdaptiveStrength.kt") continue
            var text = file.readText()
            // Narrow allow-list for shared vector icons & type-exclusion guard only;
            // all iOS layout/style tokens remain forbidden in injected pages.
            when (file.name) {
                "NativeHeadGestureEditor.kt" ->
                    text = text.replace("R.drawable.hp_ios_chevron", "")
                "NativeHoldSidePage.kt" ->
                    text = text.replace(Regex("R\\.drawable\\.hp_ios_mode_(transparency|adaptive|anc)"), "")
                "NativePreferenceNavigator.kt" ->
                    text = text.replace("view is me.hyperpods.bridge.ui.IosSegmented", "")
            }
            for (marker in iosMarkers) {
                if (text.contains(marker)) hits += file.name + ": " + marker
            }
        }
        assertTrue("注入页必须保持澎湃原生，不许出现 iOS 那一套：" + hits, hits.isEmpty())
    }

    @Test
    fun injectedPageActuallyUsesNativeWidgets() {
        // ② 不是"没写 iOS 样式"就算达标 —— 得真的用原生控件：miuix 的开关/弹窗、androidx.preference 的卡片与行
        val text = sources("xposed").joinToString("\n") { it.readText() }
        for (native in listOf("miuix.", "androidx.preference", "SlidingSwitch", "AlertDialog")) {
            assertTrue("注入页没用到原生控件「" + native + "」—— 那它靠什么长得像系统页？", text.contains(native))
        }
    }

    @Test
    fun appNeverTouchesTheXposedSide() {
        val files = sources("ui")
        assertTrue("没找到 App 侧源码，测试本身失效了", files.size >= 8)
        val hits = files.filter { it.readText().contains("me.hyperpods.bridge.xposed") }.map { it.name }
        assertTrue("App 进程没有 Xposed 环境，ui/ 里不许引用 me.hyperpods.bridge.xposed.*：" + hits, hits.isEmpty())
    }
}
