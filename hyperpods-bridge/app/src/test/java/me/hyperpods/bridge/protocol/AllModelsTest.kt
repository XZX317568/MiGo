package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.ui.AppFeatureTable
import org.junit.Assert.*
import org.junit.Test

class AllModelsTest {
    @Test fun officialHeadsetNumbersAreCompleteAndCaseNumbersAreNotHeadsets() {
        val official = "A1523 A1722 A2032 A2031 A2565 A2564 A3053 A3050 A3054 A3056 A3055 A3057 " +
            "A2084 A2083 A2931 A2699 A2698 A3047 A3048 A3049 A3063 A3064 A3065 " +
            "A3531 A3532 A3533 A3439 A3440 A3441"
        assertEquals(29, official.split(" ").size)
        assertEquals(official.split(" ").toSet(), AirPodsModels.all.flatMap { it.modelNumbers }.toSet())
        for (case in listOf("A3530", "A5329", "A3058", "A3059", "A3122", "A2968", "A2700", "A2190")) {
            assertFalse(case, AirPodsModels.isKnown(case))
        }
    }

    @Test fun airPods5VariantsDifferBySwipeAndCaseSpeakerNotNoiseControl() {
        for (number in listOf("A3531", "A3439")) {
            assertTrue(AirPodsModels.supports(number, Capability.LISTENING_MODE))
            assertTrue(AirPodsModels.supports(number, Capability.ADAPTIVE_AUDIO))
            assertFalse(AirPodsModels.supports(number, Capability.HRM))
            assertFalse(AirPodsModels.supports(number, Capability.HEARING_AID))
        }
        assertFalse(AirPodsModels.supports("A3531", Capability.SWIPE_FOR_VOLUME))
        assertFalse(AirPodsModels.supports("A3531", Capability.CASE_SPEAKER))
        assertTrue(AirPodsModels.supports("A3439", Capability.SWIPE_FOR_VOLUME))
        assertTrue(AirPodsModels.supports("A3439", Capability.CASE_SPEAKER))
    }

    @Test fun everyMaxAndUnknownIdentityIsExcluded() {
        for (number in listOf("A2096", "A3184", "A3454", "", "A9999", "EarPods")) {
            assertSame(AirPodsModel.UNKNOWN, AirPodsModels.of(number))
            for (cap in Capability.entries) assertFalse("$number/$cap", AirPodsModels.supports(number, cap))
            for (feature in ModelFeaturePolicy.requirements.keys) assertFalse("$number/$feature", ModelFeaturePolicy.supports(number, feature))
        }
        assertFalse(AirPodsModels.supports("A2565", Capability.HEAD_GESTURES))
        assertFalse(AirPodsModels.supports("A3053", Capability.ADAPTIVE_VOLUME))
    }

    @Test fun everyVisibleRestrictionHasTheSameSendAndReplayRestriction() {
        assertEquals(FeatureBaselineContract.appRequirements, AppFeatureTable.all())
        for ((feature, cap) in FeatureBaselineContract.appRequirements) {
            assertEquals(feature, cap, ModelFeaturePolicy.requirements[feature]?.name)
            for (number in AirPodsModels.all.flatMap { it.modelNumbers } + listOf("", "A9999")) {
                assertEquals("$number/$feature", CapabilityGate.supports(number, cap),
                    ModelFeaturePolicy.supports(number, feature))
            }
        }
        assertFalse(ModelFeaturePolicy.supports("", "auto_connect"))
        assertTrue(ModelFeaturePolicy.supports("", "multi_device"))
        assertFalse(ModelFeaturePolicy.supports("A2096", "one_bud_anc"))
        assertFalse(ModelFeaturePolicy.supports("A3053", "in_case_tone"))
    }
    @Test fun modelSpecificOffPermissionAndChargingAreNotInferredFromAnc() {
        for (number in listOf("A3056", "A3531", "A3439")) {
            assertTrue(AirPodsModels.supports(number, Capability.ONE_BUD_ANC))
            assertTrue(AirPodsModels.supports(number, Capability.OPTIMIZED_CHARGING))
            assertFalse(ModelFeaturePolicy.supports(number, "allow_off"))
        }
        assertTrue(AirPodsModels.supports("A3053", Capability.OPTIMIZED_CHARGING))
        assertTrue(ModelFeaturePolicy.supports("A3049", "allow_off"))
        assertTrue(ModelFeaturePolicy.supports("A3063", "allow_off"))
        assertFalse(ModelFeaturePolicy.supports("A2084", "allow_off"))
        assertFalse(ModelFeaturePolicy.supports("A3454", "allow_off"))
    }

}
