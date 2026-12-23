package me.hyperpods.bridge.backend

import me.hyperpods.bridge.protocol.RuntimeAvailability
import me.hyperpods.bridge.protocol.RuntimeCapabilities
import me.hyperpods.bridge.protocol.RuntimeHostEvidence
import org.junit.Assert.*
import org.junit.Test

class EarPlaybackUiTest {
    private fun snapshot(enabled: Boolean = true, runtime: Int? = null) =
        ControlUiSnapshot(7, 10, "AA:BB:CC:DD:EE:FF", true, 0,
            textValues = mapOf("setting_ear_detection_state" to "confirmed",
                "setting_ear_detection_confirmed" to enabled.toString()),
            intValues = runtime?.let { mapOf("runtime_ear_playback_state" to it) } ?: emptyMap())

    @Test fun enabledPreferenceGetsSetupForMissingOrUnavailableHost() {
        for (sdk in 33..35) {
            assertTrue(EarPlaybackUi.needsSetup(snapshot(), sdk))
            assertTrue(EarPlaybackUi.needsSetup(snapshot(runtime = RuntimeAvailability.UNAVAILABLE.code), sdk))
            assertEquals("ear_playback_setup_detail", EarPlaybackUi.detail(snapshot(), sdk))
        }
    }

    @Test fun availableOrDisabledPreferenceDoesNotShowAnUnnecessarySetupRow() {
        assertFalse(EarPlaybackUi.needsSetup(snapshot(runtime = RuntimeAvailability.AVAILABLE.code), 35))
        assertFalse(EarPlaybackUi.needsSetup(snapshot(enabled = false), 35))
        assertFalse(EarPlaybackUi.needsSetup(null, 35))
        assertFalse(EarPlaybackUi.needsSetup(snapshot().copy(connected = false), 35))
    }

    @Test fun freeRuntimeCapabilityIsIndependentFromEntitlementAndEnhancementPause() {
        val capabilities = RuntimeCapabilities.capture(true, true, true,
            RuntimeHostEvidence(10, false, false, "", true), "", 10,
            enhancementsPaused = true, enhancementEntitled = false)
        assertTrue(capabilities[RuntimeCapabilities.EAR_PLAYBACK].available)
        assertFalse(capabilities[RuntimeCapabilities.MULTI_DEVICE].available)
        assertFalse(EarPlaybackUi.needsSetup(snapshot().copy(intValues = capabilities.intValues()), 35))
    }

    @Test fun anUnconfirmedOrDisconnectedDeviceCannotInheritHostReadiness() {
        for ((connected, identity) in listOf(false to true, true to false)) {
            val capabilities = RuntimeCapabilities.capture(connected, identity, false,
                RuntimeHostEvidence(10, true, true, "12:34:56:78:90:AB", true), "", 10)
            assertFalse(capabilities[RuntimeCapabilities.EAR_PLAYBACK].available)
        }
    }

    @Test fun unsupportedPlatformExplainsTheLimitWithoutOfferingSetup() {
        for (sdk in 29..32) {
            assertEquals("ear_playback_platform_unsupported", EarPlaybackUi.detail(snapshot(), sdk))
            assertFalse(EarPlaybackUi.needsSetup(snapshot(), sdk))
        }
    }

    @Test fun unsupportedPlatformDoesNotTrustAnIncompatibleHostReadyFlag() {
        val claimedReady = snapshot(runtime = RuntimeAvailability.AVAILABLE.code)
        for (sdk in 29..32) {
            assertEquals("ear_playback_platform_unsupported", EarPlaybackUi.detail(claimedReady, sdk))
            assertFalse(EarPlaybackUi.needsSetup(claimedReady, sdk))
        }
    }

    @Test fun disabledPreferenceStillExplainsThePlatformLimitAndRemainsSaved() {
        for (enabled in listOf(false, true)) {
            val saved = snapshot(enabled = enabled)
            assertEquals("ear_playback_platform_unsupported", EarPlaybackUi.detail(saved, 32))
            assertFalse(EarPlaybackUi.needsSetup(saved, 32))
            assertEquals(enabled, SharedSettingUi.from(saved, "ear_detection").booleanValue())
        }
        assertNull(EarPlaybackUi.detail(snapshot(enabled = false), 33))
    }

    @Test fun missingOrDisconnectedPreferenceDoesNotDisplayAnUnscopedPlatformWarning() {
        for (sdk in listOf(29, 32, 33, 35)) {
            for (state in listOf(null, snapshot().copy(connected = false), snapshot().copy(textValues = emptyMap()))) {
                assertNull(EarPlaybackUi.detail(state, sdk))
                assertFalse(EarPlaybackUi.needsSetup(state, sdk))
            }
        }
    }
}
