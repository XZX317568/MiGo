package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class EqGraphBoundsTest {
    @Test fun largeLabelsRemainInsideNarrowGraph() {
        // 320dp phone minus page margins and graph-card padding.
        val width = 248f
        for (labelWidth in listOf(26f, 39f, 52f)) {
            val inset = EqGraphBounds.horizontalInset(16f, labelWidth)
            val bounds = EqGraphBounds(inset, width - inset, 8f, 200f)
            assertTrue(bounds.hasArea)
            assertTrue(bounds.xForBand(0) - labelWidth / 2f >= 0f)
            assertTrue(bounds.xForBand(2) + labelWidth / 2f <= width)
            assertEquals(width / 2f, bounds.xForBand(1), 0f)
        }
    }

    @Test fun ordinaryLabelsRetainTheDesignPadding() {
        assertEquals(16f, EqGraphBounds.horizontalInset(16f, 26f), 0f)
    }

    @Test fun allIntegerValuesRoundTripWithoutMovingANode() {
        for (bottom in listOf(190.7f, 205f, 501.3f)) {
            val bounds = EqGraphBounds(16f, 232f, 8f, bottom)
            for (value in 0..100) {
                assertEquals(value, bounds.valueAt(bounds.yForValue(value)))
            }
        }
    }

    @Test fun neutralAndLimitsMatchTheControlInterface() {
        val bounds = EqGraphBounds(16f, 232f, 8f, 208f)
        assertEquals(8f, bounds.yForValue(100), 0f)
        assertEquals(108f, bounds.yForValue(50), 0f)
        assertEquals(208f, bounds.yForValue(0), 0f)
        assertEquals(100, bounds.valueAt(-100f))
        assertEquals(0, bounds.valueAt(300f))
    }

    @Test fun collapsedPlotDoesNotAcceptTouches() {
        assertFalse(EqGraphBounds(30f, 20f, 8f, 200f).hasArea)
        assertFalse(EqGraphBounds(16f, 232f, 20f, 20f).hasArea)
    }
}
