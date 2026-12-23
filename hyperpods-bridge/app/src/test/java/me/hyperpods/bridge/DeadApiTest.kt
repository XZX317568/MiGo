package me.hyperpods.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-deadapi1：零引用的公开函数清掉（并钉住别再长回来）。 */
class DeadApiTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/" + rel).readText()

    /** 两个空实现的"注册"函数会让人以为真的注册了什么。 */
    @Test
    fun theEmptyAssistantRegistrationHooksAreGone() {
        val launcher = src("protocol/VoiceAssistantLauncher.kt")
        assertFalse(launcher.contains("fun registerForeground("))
        assertFalse(launcher.contains("fun unregisterForeground("))
    }

    /** 其余零引用小工具也一并清掉。 */
    @Test
    fun theUnusedViewHelpersAreGone() {
        assertFalse(src("protocol/VoiceAssistantLauncher.kt") == "")
        assertFalse(src("ui/IosRow.kt").contains("fun restoreSubtitle("))
        assertFalse(src("ui/IosAdaptiveStrengthControl.kt").contains("fun xForProgress("))
        assertFalse(src("xposed/FeatureUiInjector.kt").contains("fun isShowing(): Boolean"))
    }
}