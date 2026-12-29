package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class IosVolumeSliderIconTest {
    @Test
    fun mapsProgressToMutedLowMidAndHighIcons() {
        assertEquals(0, IosVolumeSlider.volumeIconLevel(0, 15))
        assertEquals(0, IosVolumeSlider.volumeIconLevel(-1, 15))
        assertEquals(0, IosVolumeSlider.volumeIconLevel(5, 0))
        assertEquals(1, IosVolumeSlider.volumeIconLevel(1, 15))
        assertEquals(1, IosVolumeSlider.volumeIconLevel(5, 15))
        assertEquals(2, IosVolumeSlider.volumeIconLevel(6, 15))
        assertEquals(2, IosVolumeSlider.volumeIconLevel(10, 15))
        assertEquals(3, IosVolumeSlider.volumeIconLevel(11, 15))
        assertEquals(3, IosVolumeSlider.volumeIconLevel(15, 15))
    }
}
