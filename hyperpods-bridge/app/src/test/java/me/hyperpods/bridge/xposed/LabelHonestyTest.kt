package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 20261021-labels1：文案表只有一份、状态后缀不误伤、宿主反射的异常类型。 */
class LabelHonestyTest {

    /** 两份手抄清单曾经漂移（一份少「噪声消除」、一份少「anc」）—— 现在同源。 */
    @Test
    fun thereIsExactlyOneLabelTable() {
        assertTrue("噪声消除要认", NoiseRowLabels.knownLabels.any { it == "噪声消除" })
        assertTrue("anc 要认", NoiseRowLabels.knownLabels.any { it.equals("anc", ignoreCase = true) })
        assertTrue("ModeRowMatcher 直接复用", ModeRowMatcher.KNOWN === NoiseRowLabels.knownLabels)
        assertEquals(NoiseMode.NOISE_CANCELLATION, NoiseRowLabels.modeFor("噪声消除"))
        assertEquals(NoiseMode.NOISE_CANCELLATION, NoiseRowLabels.modeFor("ANC"))
    }

    /** 格子里多一行状态词时仍要认出来；但「关闭<某功能>」不许被当成「关闭」。 */
    @Test
    fun aStatusSuffixDoesNotHideTheLabel() {
        assertEquals(NoiseMode.NOISE_CANCELLATION, NoiseRowLabels.modeFor("降噪已开启"))
        assertEquals(NoiseMode.TRANSPARENCY, NoiseRowLabels.modeFor("通透 开启"))
        assertNull("整行散文不许命中", NoiseRowLabels.modeFor("关闭自动入耳检测"))
        assertNull(NoiseRowLabels.modeFor(""))
    }

    /** plan 走同一张表：认不出的格子一律 SKIP，并给出命中数。 */
    @Test
    fun theBinderPlanUsesTheSameTable() {
        val plan = NativeModeBinder.plan(listOf("关闭", "降噪已开启", "通透", "自适应", "噪声消除"))
        assertEquals(0, plan[0])
        assertEquals(1, plan[1])
        assertEquals(2, plan[2])
        // 「自适应」格是**我们**注入的，不归原生那一排：认得出，但要 SKIP。
        assertEquals(NativeModeBinder.SKIP, plan[3])
        // 「噪声消除」是 ANC 的另一种写法：同样归到 1。
        assertEquals(1, plan[4])
        assertEquals(4, NativeModeBinder.hits(plan))
    }
}