package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldCycleOffPolicyTest {
    private fun fields(state: String, value: String? = null, accepted: String? = null) = buildMap {
        put("setting_allow_off_state", state)
        if (value != null) {
            put(if (state == "requested") "setting_allow_off_target" else "setting_allow_off_confirmed", value)
        }
        if (accepted != null) put("setting_allow_off_accepted_current", accepted)
        if (state == "remembered") put("setting_allow_off_recalled", "a")
    }

    @Test fun pro2AllowsOffUnlessExplicitlyDisabled() {
        assertTrue(HoldCycleOffPolicy.allowed("A3049", emptyMap()))
        assertTrue(HoldCycleOffPolicy.allowed("A3049", fields("unknown", "true")))
        assertTrue(HoldCycleOffPolicy.allowed("A3049", fields("remembered", "true")))
        assertFalse(HoldCycleOffPolicy.allowed("A3049", fields("confirmed", "false")))
        assertTrue(HoldCycleOffPolicy.allowed("A3049", fields("confirmed", "true")))
        assertTrue(HoldCycleOffPolicy.allowed("A3049", fields("requested", "true")))
    }

    @Test fun modelsWithoutAnOffPermissionKeepTheirExistingModeOptions() {
        assertTrue(HoldCycleOffPolicy.allowed("A2084", emptyMap()))
        assertFalse(HoldCycleOffPolicy.allowed("unknown", emptyMap()))
    }
}
