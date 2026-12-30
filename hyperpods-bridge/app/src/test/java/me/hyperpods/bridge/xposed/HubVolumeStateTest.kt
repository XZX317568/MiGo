package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class HubVolumeStateTest {
    @Test fun mediaRangeIsNormalizedWithoutAssumingFifteenSteps() {
        for (max in listOf(3, 15, 16, 25, 80, 100, 255)) {
            assertEquals(0, HubVolumeState(0, 0, max, false).glyph)
            for (volume in 1..max) {
                val expected = if (volume * 3 <= max) 1 else if (volume * 3 <= max * 2) 2 else 3
                assertEquals("$volume/$max", expected, HubVolumeState(volume, 0, max, false).glyph)
            }
            assertEquals(3, HubVolumeState(max, 0, max, false).glyph)
            assertEquals(0, HubVolumeState(max, 0, max, true).glyph)
            assertEquals(0f, HubVolumeState(max, 0, max, true).fraction, 0f)
        }
    }
    @Test fun thirdsAndNonZeroMinimumAreExact() {
        assertEquals(listOf(0, 1, 1, 2, 2, 3, 3), (5..11).map { HubVolumeState(it, 5, 11, false).glyph })
        assertEquals(0, HubVolumeState(2, 2, 2, false).glyph)
        assertEquals(0f, HubVolumeState(3, 5, 20, false).fraction, 0f)
        assertEquals(1f, HubVolumeState(99, 0, 20, false).fraction, 0f)
    }
}
