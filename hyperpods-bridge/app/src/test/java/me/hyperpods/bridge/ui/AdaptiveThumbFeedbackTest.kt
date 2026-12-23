package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class AdaptiveThumbFeedbackTest {
    @Test fun restingAppearanceIsExactlyUnchanged() {
        assertEquals(1f, AdaptiveThumbFeedback.widthScale(0f), 0f)
        assertEquals(1f, AdaptiveThumbFeedback.heightScale(0f), 0f)
        assertEquals(1f, AdaptiveThumbFeedback.opacity(0f), 0f)
    }
    @Test fun pressedFeedbackIsSmallAndStaysBright() {
        // 2026-10-19：按下放大被用户否掉（"一边变大一边跟手"会让手感变钝），
        // 现在按下只加重阴影，几何与透明度保持不变。
        assertEquals(1f, AdaptiveThumbFeedback.widthScale(1f), .001f)
        assertEquals(1f, AdaptiveThumbFeedback.heightScale(1f), .001f)
        assertEquals(1f, AdaptiveThumbFeedback.opacity(1f), .001f)
    }
    @Test fun elasticityDoesNotAffectInRangeMapping() {
        for (value in listOf(0f, 25f, 50f, 100f))
            assertEquals(0f, AdaptiveThumbFeedback.edgeOffset(value, 100f, 1f), 0f)
    }
    @Test fun edgeFeedbackIsResistedSymmetricAndBounded() {
        for (density in listOf(1f, 2f, 3f)) for (excess in listOf(1f, 10f, 100f, 1000f)) {
            val right = AdaptiveThumbFeedback.edgeOffset(100 + excess, 100 * density, density)
            val left = AdaptiveThumbFeedback.edgeOffset(-excess, 100 * density, density)
            assertEquals(-left, right, .001f)
            assertTrue(right > 0 && right < 2 * density)
            assertTrue(right < excess * density)
        }
    }
}
