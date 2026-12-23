package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 滑杆弹窗**内容层**守卫（2026-10-19 用户口径）。
 *
 * 用户在「提示声音量」弹窗里看到一堆小字后说：
 * 「你弄的第二个自适应强度是提示音音量，这两个功能不是同一个功能，把它里面的小字去掉」。
 *
 * 那两行小字（状态语义行「静音 / 低音量 / 标准音量…」与两端标签「静音 — 最大」）
 * 其实是**自适应音频强度**那套设计留下的：提示声音量是另一个功能，
 * 苹果原生那行也只有一条滑杆。这个测试钉住"别再把这层小字加回来"。
 */
class SliderDialogStyleTest {

    private fun injectorSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/xposed/NativeDialogFactory.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("NativeDialogFactory.kt not found")
    }

    @Test
    fun `slider dialog has no semantic line and no end labels`() {
        val text = injectorSource()
        assertFalse("不得再有状态语义行（静音/低音量/标准音量…）", text.contains("stateTv"))
        assertFalse("不得再有两端小字（静音 — 最大）", text.contains("endLabel("))
        assertFalse(
            "不得再引用那套语义文案",
            text.contains("UiCopy.chimeVolumeState") || text.contains("UiCopy.adaptiveStrengthState")
        )
        assertFalse("旧规格字段 leftEnd/rightEnd/stateOf 一并删掉", text.contains("leftEnd ="))
    }

    @Test
    fun `slider dialog keeps one slider plus its percentage`() {
        val text = injectorSource()
        assertTrue(
            "内容区只剩「滑杆 + 右侧百分比」",
            text.contains("fun buildSliderBlock(ctx: Context, initial: Int)")
        )
        assertTrue("百分比仍要跟着滑杆走", text.contains("valueTv.text = UiCopy.percent(progress)"))
        assertTrue("无障碍状态仍要同步", text.contains("seek.stateDescription = UiCopy.percent(initial)"))
    }
}
