package me.hyperpods.bridge.widget

import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** L5：标签/图标只有一张表；未知模式落到「关闭」。 */
class ModeVisualsTest {

    @Test fun everyModeHasOneCanonicalLabelAndIcon() {
        assertEquals(R.string.mode_anc, ModeVisuals.labelRes(NoiseMode.NOISE_CANCELLATION))
        assertEquals(R.string.mode_transparency, ModeVisuals.labelRes(NoiseMode.TRANSPARENCY))
        assertEquals(R.string.mode_adaptive, ModeVisuals.labelRes(NoiseMode.ADAPTIVE))
        assertEquals(R.string.mode_off, ModeVisuals.labelRes(NoiseMode.OFF))
        assertEquals(R.drawable.ic_mode_anc, ModeVisuals.iconRes(NoiseMode.NOISE_CANCELLATION))
        assertEquals(R.drawable.ic_mode_off, ModeVisuals.iconRes(-1))
    }
}