package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 融合设备中心卡片上那几格的文案 → 模式值。
 *
 * 这层是"点下去真的切对模式"的前提，也是**最容易误伤宿主**的地方：卡片上还有
 * 「关闭空间音频」这种别的功能。判据必须**整格精确**，含模糊匹配就会把它一起接管
 * （2026-10-19 真机日志实证：`关闭空间音频=SynergyView` 曾被当成"关闭聆听模式"）。
 */
class NoiseRowLabelsTest {

    @Test
    fun `the four native labels map to our modes`() {
        assertEquals(NoiseMode.OFF, NoiseRowLabels.modeFor("关闭"))
        assertEquals(NoiseMode.NOISE_CANCELLATION, NoiseRowLabels.modeFor("降噪"))
        assertEquals(NoiseMode.TRANSPARENCY, NoiseRowLabels.modeFor("通透"))
        assertEquals(NoiseMode.ADAPTIVE, NoiseRowLabels.modeFor("自适应"))
    }

    @Test
    fun `english labels work too because the ROM may be in english`() {
        assertEquals(NoiseMode.OFF, NoiseRowLabels.modeFor("Off"))
        assertEquals(NoiseMode.NOISE_CANCELLATION, NoiseRowLabels.modeFor("Noise Cancellation"))
        assertEquals(NoiseMode.TRANSPARENCY, NoiseRowLabels.modeFor("Transparency"))
        assertEquals(NoiseMode.ADAPTIVE, NoiseRowLabels.modeFor("Adaptive"))
    }

    /**
     * 真机回归：卡片上还有**别的功能**的行（例如"关闭 + 某个功能名"）。
     * 早期用 contains("关闭") 把它也接管了 → 点那一行会误关降噪。
     * 现在是纯白名单：只有整格等于已知短标签才接管。
     */
    @Test
    fun `other feature rows are never treated as listening modes`() {
        assertNull(NoiseRowLabels.modeFor("关闭" + "空间音频"))
        assertNull(NoiseRowLabels.modeFor("响铃" + "查找"))
        assertNull(NoiseRowLabels.modeFor("音量"))
        assertNull(NoiseRowLabels.modeFor("更多设置"))
        assertNull(NoiseRowLabels.modeFor("Spatial Audio"))
        assertNull(NoiseRowLabels.modeFor("Find My"))
    }

    @Test
    fun `section titles and unknown text must not be treated as a mode button`() {
        assertNull("小节标题不是按钮", NoiseRowLabels.modeFor("噪声控制"))
        assertNull(NoiseRowLabels.modeFor(""))
        assertNull(NoiseRowLabels.modeFor(null))
    }

    @Test
    fun `section title detection is narrow`() {
        assertTrue(NoiseRowLabels.isSectionTitle("噪声控制"))
        assertTrue(NoiseRowLabels.isSectionTitle("噪声控制方式"))
        assertTrue(NoiseRowLabels.isSectionTitle("Noise Control"))
        assertFalse("模式名不能当小节标题", NoiseRowLabels.isSectionTitle("降噪"))
        assertFalse(NoiseRowLabels.isSectionTitle("通透"))
    }
}
