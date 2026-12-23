package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class NativeLayoutPolicyTest {
    @Test fun usesActualAvailableWidthAtThe840DpBoundary() {
        assertFalse(NativeLayoutPolicy.isWide(1679, 2f))
        assertTrue(NativeLayoutPolicy.isWide(1680, 2f))
        assertFalse(NativeLayoutPolicy.isWide(1679, 2f))
        assertEquals(528, NativeLayoutPolicy.sidebarWidth(2f))
    }

    @Test fun unmeasuredAndInvalidContainersRemainSinglePane() {
        assertFalse(NativeLayoutPolicy.isWide(0, 3.25f))
        assertFalse(NativeLayoutPolicy.isWide(2000, 0f))
        assertFalse(NativeLayoutPolicy.isWide(2000, Float.NaN))
    }

    /**
     * ⚠ 2026-10-20 shift1 起，注入页**不再用 padding 让位**（padding 会连带放大滚动范围，
     * 短页面就能"往下滑"，且会把 scrollY 顶起来被存进 `savePosition`）。
     * 现在用 `scroll.translationY = overlap`：只做视觉位移，不动滚动范围。
     * 这个函数保留是为了记录当时的推理，生产代码已不调用 —— 别再拿它去补 padding。
     */
    @Test fun detailInsetPadsExactlyTheCoveredHeight() {
        val host = NativeLayoutPolicy.Padding(12, 0, 16, 24)
        assertEquals(
            "宿主没排到标题栏下面时，必须把被压住的那一截补回来（否则「进去在中间」）",
            NativeLayoutPolicy.Padding(12, 331, 16, 24),
            NativeLayoutPolicy.detailPadding(host, 331)
        )
        assertEquals(
            "宿主已经排好了（overlap=0）就保持原样 —— padfix3 的「别凭空留白」不能回潮",
            host,
            NativeLayoutPolicy.detailPadding(host, 0)
        )
        assertEquals(
            "负数 overlap 当作 0",
            host,
            NativeLayoutPolicy.detailPadding(host, -50)
        )
        val alreadyInset = NativeLayoutPolicy.Padding(0, 132, 0, 40)
        assertEquals(
            "宿主自己留了更大的 padding 时取大值，不相加",
            alreadyInset,
            NativeLayoutPolicy.detailPadding(alreadyInset, 100)
        )
    }
}
