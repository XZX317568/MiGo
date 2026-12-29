package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptationReportFormatterTest {
    @Test
    fun formatsSanitizedVersionSummaryWithoutMacOrSerial() {
        val text = AdaptationReportFormatter.format(
            phoneManufacturer = "Xiaomi",
            phoneModel = "25053RT47C",
            androidRelease = "17",
            androidApi = 37,
            systemBuild = "OS4.0.4.0.XOLCNXM",
            appVersion = "0.2.0-debug",
            headphoneModel = "AA:BB:CC:DD:EE:FF",
            paused = false,
            items = listOf(
                EnhancementSetupChecklist.Item(
                    EnhancementSetupChecklist.Surface.BLUETOOTH,
                    EnhancementSetupChecklist.State.AVAILABLE,
                    "ok",
                    environmentReady = true
                )
            ),
            packageVersions = mapOf(
                "com.android.settings" to "17 (37)",
                "com.android.bluetooth" to "17 (37)",
            )
        )
        assertTrue(text.contains("Xiaomi 25053RT47C"))
        assertTrue(text.contains("OS4.0.4.0.XOLCNXM"))
        assertTrue(text.contains("`com.android.settings`: 17 (37)"))
        assertTrue(text.contains("native_settings: AVAILABLE (ok)"))
        assertFalse("Must never leak MAC address", text.contains("AA:BB:CC:DD:EE:FF"))
    }
}
