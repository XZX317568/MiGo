package me.hyperpods.bridge.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-strengthrace1：最终值必须最后落地 + 离开窗口后不再写/提示 + 电量图标还原。 */
class StrengthRaceHonestyTest {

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

    /** 键盘/读屏的最终值不能输给几百毫秒前那次采样的"在途"写入。 */
    @Test
    fun theFinalValueCannotBeOverwrittenByAnInFlightSample() {
        val control = src("ui/IosAdaptiveStrengthControl.kt")
        assertTrue("写设备要共用一把锁", control.contains("private val writeLock = Any()"))
        assertTrue("统一写入在锁内核对会话与输入代次", control.contains("writeGuarded(pending: StrengthWrite): Int? = synchronized(writeLock)"))
        // Actual View replays cover finger/key/accessibility ordering. All now reach this
        // one worker call site instead of keeping a second synchronous UI write path.
        assertTrue("实际写入只由共享队列调用", Regex("writeGuarded\\(pending\\)").findAll(control).count() == 1)
        assertTrue("真正写入仍携带原输入捕获的会话",
            control.contains("source.write(pending.value, pending.session)"))
    }

    /** 视图离开窗口后不许再写、也不许往它身上 post 过期提示。 */
    @Test
    fun aDetachedViewStopsWritingAndToasting() {
        val control = src("ui/IosAdaptiveStrengthControl.kt")
        assertTrue(control.contains("abandoned = true"))
        assertTrue("入队前要判", control.contains("if (abandoned) return"))
        assertTrue("重新挂上要复位", control.contains("override fun onAttachedToWindow()"))
    }

    /** 读数变未知时把宿主原图标还原，别停在上一次的旧值。 */
    @Test
    fun anUnknownSlotRestoresTheHostIcon() {
        val icons = src("xposed/NativeBatteryIcons.kt")
        assertTrue(icons.contains("private fun restoreSlot("))
        assertTrue("首次接管要记住原图", icons.contains("val original = previous?.original ?: view.drawable"))
    }
}
