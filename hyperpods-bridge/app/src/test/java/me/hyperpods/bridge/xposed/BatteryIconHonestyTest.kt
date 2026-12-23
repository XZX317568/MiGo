package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-batticons1：电量图标的"少画了也算成功"与按槽不隔离。 */
class BatteryIconHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/xposed/" + rel).readText()

    /** 三槽只中一槽时不能再报"无失败"。 */
    @Test
    fun aPartialIconPassIsNotClearedAsSuccess() {
        val injector = src("BatteryUiInjector.kt")
        assertTrue(injector.contains("only \$changed/\$wanted slots painted"))
        assertTrue("失败位只在原因变化时记", injector.contains("private fun noteIconFailure("))
        assertFalse("不许再无条件清失败位", injector.contains("lastIconFailure = null\n                return"))
    }

    /** 资源缺失按槽兜住，不许把整轮打断。 */
    @Test
    fun aMissingDrawableDoesNotAbortTheWholePass() {
        val icons = src("NativeBatteryIcons.kt")
        assertTrue(icons.contains("runCatching {"))
        assertTrue("缺 _charge 要回退", icons.contains("removeSuffix(\"_charge\")"))
        assertTrue("drawable 只存弱引用（否则 callback 把 view 钉住）", icons.contains("WeakReference(drawable)"))
    }

    /** 一行都不改时也要留原因。 */
    @Test
    fun aFullySkippedLabelPassLeavesAReason() {
        assertTrue(src("BatteryUiInjector.kt").contains("labels unchanged: assigned=0"))
    }
}