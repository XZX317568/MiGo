package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class AdaptiveCapsuleGeometryTest {
    @Test fun equalSegmentsOutsideAdaptive() {
        for (count in listOf(2, 3, 4)) {
            val widths = AdaptiveCapsuleGeometry.widths(300f, count, -1, 56f)
            assertEquals(List(count) { 300f / count }, widths)
        }
    }

    @Test fun expandedAdaptivePreservesOtherTargets() {
        for (available in listOf(240f, 260f, 280f, 320f, 360f, 760f)) {
            for (count in listOf(3, 4)) {
                val widths = AdaptiveCapsuleGeometry.widths(available, count, count - 2, 56f)
                assertEquals(available, widths.sum(), .01f)
                assertTrue(widths.all { it >= 48f })
                assertTrue(widths[count - 2] > widths.first())
            }
        }
    }

    @Test fun fourSegmentsKeepTouchTargetsAndTravelAtSmallPhoneDensities() {
        for (density in listOf(1f, 1.25f, 2f, 2.625f, 3f)) {
            // 240dp of usable cells is narrower than a 320dp phone after page insets and gaps.
            val widths = AdaptiveCapsuleGeometry.widths(240f * density, 4, 2, 56f * density)
            assertEquals(240f * density, widths.sum(), .01f)
            assertEquals(96f * density, widths[2], .01f)
            widths.filterIndexed { index, _ -> index != 2 }.forEach {
                assertEquals(48f * density, it, .01f)
            }
            val thumb = AdaptiveCapsuleGeometry.thumbWidth(widths[2], 108f * density)
            assertTrue(widths[2] - thumb >= 36f * density)
            assertTrue(thumb >= 24f * density)
        }
    }

    @Test fun capsuleStaysInsideActualTrackAtEveryStrength() {
        for (width in listOf(80f, 112f, 176f, 300f)) {
            val thumb = AdaptiveCapsuleGeometry.thumbWidth(width, 108f)
            assertTrue(width - thumb >= 36f)
            assertEquals(thumb / 2, AdaptiveCapsuleGeometry.center(width, thumb, 0), .01f)
            assertEquals(width / 2, AdaptiveCapsuleGeometry.center(width, thumb, 50), .01f)
            assertEquals(width - thumb / 2, AdaptiveCapsuleGeometry.center(width, thumb, 100), .01f)
        }
    }

    @Test fun progressUsesTheSameMeasuredTravelAsTheThumb() {
        for (width in listOf(96f, 128f, 208f, 648f)) {
            val thumb = AdaptiveCapsuleGeometry.thumbWidth(width, 108f)
            val travel = width - thumb
            val initial = AdaptiveCapsuleGeometry.center(width, thumb, 50)
            for (progress in listOf(0, 25, 50, 75, 100)) {
                val dx = AdaptiveCapsuleGeometry.center(width, thumb, progress) - initial
                assertEquals(progress.toFloat(), 50f + dx / travel * 100f, .01f)
            }
        }
    }

    /**
     * 2026-10-19 真机：拇指只缩上下、不缩左右，滑到两端时圆头与轨道不同心，端部露出一块灰色月牙
     * ——用户原话「边缘有缝隙」。现在四个方向内缩同一个值，两端拇指外缘与轨道内缘保持同一 inset。
     */
    @Test fun insetKeepsTheThumbConcentricAtBothEnds() {
        val width = 900f
        val thumb = 200f
        val inset = 6f
        assertEquals(inset + thumb / 2, AdaptiveCapsuleGeometry.center(width, thumb, 0, inset), .01f)
        assertEquals(width / 2, AdaptiveCapsuleGeometry.center(width, thumb, 50, inset), .01f)
        assertEquals(
            width - inset - thumb / 2,
            AdaptiveCapsuleGeometry.center(width, thumb, 100, inset),
            .01f
        )
        // 不传 inset 时保持旧行为，避免影响其它调用点。
        assertEquals(thumb / 2, AdaptiveCapsuleGeometry.center(width, thumb, 0), .01f)
    }
}
