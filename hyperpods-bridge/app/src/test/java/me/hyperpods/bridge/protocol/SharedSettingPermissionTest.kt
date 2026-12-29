package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedSettingPermissionTest {
    private fun allowed(phase: String, target: String? = null, confirmed: String? = null): Boolean {
        val fields = mutableMapOf("setting_allow_off_state" to phase)
        target?.let { fields["setting_allow_off_target"] = it }
        confirmed?.let { fields["setting_allow_off_confirmed"] = it }
        return SharedSettingPermission.enabled(fields, "allow_off")
    }

    @Test fun cachedAndUnknownValuesNeverAuthorizeOff() {
        assertFalse(SharedSettingPermission.enabled(emptyMap(), "allow_off"))
        assertFalse(allowed("unknown", confirmed = "true"))
        assertNull(SharedSettingPermission.booleanValue(emptyMap(), "allow_off"))
        assertNull(SharedSettingPermission.booleanValue(mapOf(
            "setting_allow_off_state" to "unknown", "setting_allow_off_confirmed" to "true"), "allow_off"))
        assertEquals(false, SharedSettingPermission.booleanValue(mapOf(
            "setting_allow_off_state" to "confirmed", "setting_allow_off_confirmed" to "false"), "allow_off"))
        assertEquals(true, SharedSettingPermission.booleanValue(mapOf(
            "setting_allow_off_state" to "confirmed", "setting_allow_off_confirmed" to "true"), "allow_off"))
    }

    @Test fun acceptedEnableAllowsFollowingExplicitOffWithoutClaimingConfirmation() {
        assertTrue(allowed("requested", target = "true", confirmed = "false"))
    }

    @Test fun acceptedDisableTakesPrecedenceOverEarlierTrueReport() {
        assertFalse(allowed("requested", target = "false", confirmed = "true"))
    }

    @Test fun failedEnableDoesNotAuthorizeOff() {
        assertFalse(allowed("failed", target = "true"))
        assertFalse(allowed("failed", target = "true", confirmed = "false"))
    }

    @Test fun failedChangePreservesPreviousReportedPermission() {
        assertTrue(allowed("failed", target = "false", confirmed = "true"))
        assertTrue(allowed("confirmed", confirmed = "true"))
    }

    @Test fun rememberedWriteNeedsCurrentSessionAcceptance() {
        val fields = mapOf("setting_allow_off_state" to "remembered",
            "setting_allow_off_confirmed" to "true", "setting_allow_off_recalled" to "a")
        assertFalse(SharedSettingPermission.enabled(fields, "allow_off"))
        assertNull(SharedSettingPermission.booleanValue(fields, "allow_off"))
        assertTrue(SharedSettingPermission.enabled(fields + ("setting_allow_off_accepted_current" to "true"), "allow_off"))
        assertFalse(SharedSettingPermission.enabled(fields + mapOf(
            "setting_allow_off_accepted_current" to "true", "setting_allow_off_confirmed" to "false"), "allow_off"))
    }
}
