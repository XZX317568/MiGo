package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.AirPodsModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransparencyTuningVisibilityTest {
    @Test fun experimentalEntryIsLimitedToA3049() {
        assertTrue(visible("A3049"))
        for (model in listOf("A2931", "A3063", "A2084", "A1523", "", "unknown-model")) {
            assertFalse("Unverified model $model must not expose the ATT experiment", visible(model))
        }
    }

    @Test fun missingIdentityCannotBeReplacedByTheGenericKnownOrCapabilityFlags() {
        assertFalse(AppRowVisibility.visible(kindName = "ACTION", featureName = "transparency_tuning",
            capabilityName = null, modelKnown = true, capabilitySupported = true, modelNumber = null))
    }

    @Test fun navigationToTheExperimentDoesNotRequireAConnectedDevice() {
        assertFalse(DeviceConfigGate.writesDevice("ACTION", "transparency_tuning"))
        assertTrue(DeviceConfigGate.enabled(kindName = "ACTION", featureName = "transparency_tuning",
            connected = false, caseConnected = false, requiresCase = false,
            requiresConnected = false, enabledByGate = true))
    }

    @Test fun navKindKeepsTheSameModelGateAsAction() {
        // page_experiments.xml renders the entry as hpKind="nav"; the visibility
        // and click gating must match the former action row exactly.
        for (model in listOf("A3049", "A2931", "A3063", "", "unknown-model")) {
            assertEquals("kind NAV vs model $model",
                model == "A3049",
                AppRowVisibility.visible(kindName = "NAV", featureName = "transparency_tuning",
                    capabilityName = null, modelKnown = AirPodsModels.isKnown(model),
                    capabilitySupported = false, modelNumber = model))
        }
        assertFalse(DeviceConfigGate.writesDevice("NAV", "transparency_tuning"))
        assertTrue(DeviceConfigGate.enabled(kindName = "NAV", featureName = "transparency_tuning",
            connected = false, caseConnected = false, requiresCase = false,
            requiresConnected = false, enabledByGate = true))
    }

    private fun visible(model: String) = AppRowVisibility.visible(kindName = "ACTION",
        featureName = "transparency_tuning", capabilityName = null,
        modelKnown = AirPodsModels.isKnown(model), capabilitySupported = false, modelNumber = model)
}
