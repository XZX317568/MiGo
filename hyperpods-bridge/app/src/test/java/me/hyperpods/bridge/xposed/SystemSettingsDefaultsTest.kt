package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Display suggestions never establish readback or a writable baseline. */
class SystemSettingsDefaultsTest {
    private fun snapshot(address: String = "AA:BB:CC:DD:EE:FF") = ControlUiSnapshot(
        7L, 1L, address, true, 0, textValues = mapOf("model_number" to "A3049"))

    @Test fun unreportedSharedSettingsUseDocumentedDefaults() {
        val values = NativeUiValues(snapshot())
        assertFalse(values.getToggle("software_mute"))
        assertFalse(values.getToggle("auto_answer"))
        assertTrue(values.getToggle("siri_multitone"))
        assertFalse(values.getToggle("system_siri_message"))
        assertEquals(0, values.getChoice("double_click_interval"))
        assertEquals(0x0F, values.intValue("long_press_modes"))
        assertEquals(true, values.booleanValue("allow_off"))
        assertTrue(values.isInCaseToneEnabled)
        assertFalse(values.isConversationalAwarenessEnabled)
        assertFalse(values.isAdaptiveVolumeEnabled)
        assertFalse(values.isHearingAidEnabled)
        assertEquals(0, values.micMode)
        assertEquals(75, values.toneVolume)
        assertEquals(80, values.inCaseToneVolume)
        assertEquals(0, values.pressHoldLeft)
        assertEquals(0, values.pressHoldRight)
        assertFalse(values.isCustomEqEnabled)
        assertEquals(50, values.customEqLow)
        assertEquals(50, values.customEqHigh)
        assertEquals("setting_value_default", values.status("software_mute"))
        assertEquals("device_info_unread", values.status("chime_volume"))
        assertEquals("device_info_unread", values.status("double_click_interval"))
        assertEquals("device_info_unread", values.status("mic_mode"))
        assertEquals("device_info_unread", values.status("eq_enabled"))
        assertNull(values.confirmedInt("chime_volume"))
        assertNull(values.confirmedBoolean("volume_swipe"))
    }

    @Test fun realReadbackWinsOverDefaults() {
        val values = NativeUiValues(ControlUiSnapshot(
            7L, 1L, "AA:BB:CC:DD:EE:FF", true, 0,
            textValues = mapOf(
                "model_number" to "A3049",
                "setting_software_mute_state" to "confirmed",
                "setting_software_mute_confirmed" to "true",
                "setting_in_case_tone_state" to "confirmed",
                "setting_in_case_tone_confirmed" to "false",
                "setting_mic_mode_state" to "confirmed",
                "setting_mic_mode_confirmed" to "2"
            )
        ))
        assertTrue(values.getToggle("software_mute"))
        assertFalse(values.isInCaseToneEnabled)
        assertEquals(2, values.micMode)
        assertTrue(values.status("software_mute") == null)
    }
}
