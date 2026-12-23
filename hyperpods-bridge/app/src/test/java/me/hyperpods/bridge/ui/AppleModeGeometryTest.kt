package me.hyperpods.bridge.ui

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.*
import org.junit.Test

class AppleModeGeometryTest {
    private val modes = noiseSegmentModes(true, true)
    @Test fun normalStatesHaveFourEqualTargetsInReferenceOrder() {
        assertEquals(listOf(NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE,
            NoiseMode.NOISE_CANCELLATION), modes)
        for (mode in modes.filter { it != NoiseMode.ADAPTIVE }) {
            val widths = AppleModeGeometry.widths(360f, modes, mode)
            assertEquals(listOf(90f, 90f, 90f, 90f), widths)
            assertEquals(90f * modes.indexOf(mode) + 45f,
                AppleModeGeometry.selectedCenter(widths, modes, mode), .001f)
        }
    }
    @Test fun adaptiveHidesOffAndShortensOnlyTheOriginalTrack() {
        val widths = AppleModeGeometry.widths(360f, modes, NoiseMode.ADAPTIVE)
        listOf(0f, 90f, 180f, 90f).zip(widths).forEach { (expected, actual) ->
            assertEquals(expected, actual, .001f)
        }
        assertEquals(180f, AppleModeGeometry.selectedCenter(widths, modes, NoiseMode.ADAPTIVE), .001f)
        assertEquals(360f, widths.sum(), .001f)
    }
    @Test fun removedOffCellLeavesNoSelectionPill() {
        val noOff = noiseSegmentModes(false, true)
        assertFalse(AppleModeGeometry.hasVisibleSelection(noOff, NoiseMode.OFF))
        assertTrue(AppleModeGeometry.hasVisibleSelection(noOff, NoiseMode.ADAPTIVE))
        assertTrue(AppleModeGeometry.hasVisibleSelection(modes, NoiseMode.OFF))
    }

    @Test fun unsupportedAdaptiveRemainsAbsent() {
        assertEquals(listOf(120f, 120f, 120f),
            AppleModeGeometry.widths(360f, noiseSegmentModes(true, false), NoiseMode.ADAPTIVE))
    }
    @Test fun animationRetargetsFromTheVisibleFrameWithoutLosingWidth() {
        val normal = AppleModeGeometry.widths(360f, modes, NoiseMode.TRANSPARENCY)
        val adaptive = AppleModeGeometry.widths(360f, modes, NoiseMode.ADAPTIVE)
        val frame = AppleModeGeometry.interpolate(normal, adaptive, .4f)
        assertEquals(frame, AppleModeGeometry.interpolate(frame, normal, 0f))
        for (fraction in listOf(-.1f, 0f, .25f, .5f, 1f, 1.05f)) {
            val result = AppleModeGeometry.interpolate(frame, normal, fraction)
            assertEquals(360f, result.sum(), .001f)
            assertTrue(result.all { it >= 0f })
        }
        assertEquals(normal, AppleModeGeometry.interpolate(frame, normal, 1f))
    }
    @Test fun thumbKeepsItsSizeAcrossExpansionAndHasRealTravel() {
        for (width in listOf(240f, 300f, 375f, 760f)) {
            val thumb = AppleModeGeometry.thumbWidth(width, 1f)
            val expanded = AppleModeGeometry.widths(width, modes, NoiseMode.ADAPTIVE)[2]
            assertTrue(thumb <= width / 4)
            assertTrue(expanded - thumb >= width * .22f)
            assertEquals(thumb / 2, AdaptiveCapsuleGeometry.center(expanded, thumb, 0), .001f)
            assertEquals(expanded - thumb / 2, AdaptiveCapsuleGeometry.center(expanded, thumb, 100), .001f)
        }
    }
}
