package me.hyperpods.bridge.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一键补丁的**结果文案**也算行为：用户点了没效果时，Toast 必须说清为什么。
 *
 * 2026-10-22 真机踩到：App 拿不到 su 输出（或 su 只返回一行错误文本）时，
 * 补丁流程会把它当成一个「候选包」然后静默 continue，最后报「已补0 / 跳过0 / 失败0」——
 * 用户完全不知道是缺 root。这条测试钉住「一个都没做成 ⟹ 文案里必须有原因」。
 */
class WidgetPatchResultHonestyTest {

    @Test
    fun aZeroResultMustSayWhy() {
        val none = OfficialWidgetPatcher.Result(patched = 0, failed = 1, reason = OfficialWidgetPatcher.Reason.ROOT_UNAVAILABLE)
        assertFalse("一个都没做成不能算成功", none.ok)
        assertTrue("文案要带原因", none.text().contains("没有 root 权限"))
        assertTrue("仍要给出三档计数，方便排查", none.text().contains("失败1"))
    }

    @Test
    fun iconRefreshCountsAsSuccessAndSaysSo() {
        val refreshed = OfficialWidgetPatcher.Result(patched = 0, refreshed = 1)
        assertTrue("只换图标也算做成了", refreshed.ok)
        assertTrue("要让用户看见「已换图标」", refreshed.text().contains("已换图标1"))
    }

    @Test
    fun plainPatchKeepsTheFamiliarWording() {
        val done = OfficialWidgetPatcher.Result(patched = 1)
        assertTrue(done.ok)
        assertTrue(done.text().startsWith("已补1"))
        assertFalse("成功时不加括号原因", done.text().contains("（"))
    }

    /**
     * 2026-10-22 审查 P5：找到了「电池」小组件、但锚点一个都对不上时，以前输出
     * 「已补0 / 跳过0 / 失败0」—— 没有任何原因，用户以为成功了。
     * 「不支持」必须与「已是最新所以跳过」分开计数，且失败时文案里要带原因。
     */
    @Test
    fun anUnsupportedWidgetIsNotCountedAsSkipped() {
        val unsupported = OfficialWidgetPatcher.Result(
            patched = 0,
            unsupported = 1,
            reason = OfficialWidgetPatcher.Reason.UNSUPPORTED
        )
        assertFalse("一个都没做成不能算成功", unsupported.ok)
        assertTrue("要单独报「不支持」：${unsupported.text()}", unsupported.text().contains("不支持1"))
        assertTrue("要带原因：${unsupported.text()}", unsupported.text().contains("尺寸或版本不支持"))
        assertFalse("不能混进跳过计数", unsupported.text().contains("跳过1"))
    }
}