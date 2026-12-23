package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class OnboardingProgressTest {
    @Test fun newInstallationStartsWithFreeFeatures() {
        assertEquals(OnboardingProgress.WELCOME, OnboardingProgress.initial(null, false))
    }

    @Test fun existingInstallationDoesNotHaveToRepeatSetupOnUpgrade() {
        assertEquals(OnboardingProgress.COMPLETE, OnboardingProgress.initial(null, true))
    }

    @Test fun permissionRequestsAndAppUpdatesDoNotDismissAnUnfinishedGuide() {
        for (step in OnboardingProgress.pages) {
            assertEquals(step, OnboardingProgress.initial(step, true))
            assertTrue(OnboardingProgress.needsGuide(step))
        }
    }

    @Test fun legacyUnfinishedOverviewReturnsToChecksAndCompletedValueIsNotAPage() {
        val restored = OnboardingProgress.initial(2, existingInstallation = true)
        assertEquals(OnboardingProgress.CONNECT, restored)
        assertTrue(OnboardingProgress.needsGuide(restored))
        assertEquals(OnboardingProgress.COMPLETE, OnboardingProgress.initial(3, existingInstallation = true))
        assertFalse(OnboardingProgress.needsGuide(3))
    }

    @Test fun completedOrSkippedGuideStaysCompleted() {
        assertEquals(OnboardingProgress.COMPLETE, OnboardingProgress.initial(OnboardingProgress.COMPLETE, false))
        assertFalse(OnboardingProgress.needsGuide(OnboardingProgress.COMPLETE))
    }

    @Test fun streamlinedFlowHasThreeStepsAndMigratesLegacyFeatureStepsToSummary() {
        assertEquals(
            listOf(OnboardingProgress.WELCOME, OnboardingProgress.CONNECT, OnboardingProgress.SUMMARY),
            OnboardingProgress.pages,
        )
        for (legacy in OnboardingProgress.FIRST_FEATURE until OnboardingProgress.SUMMARY) {
            assertEquals(OnboardingProgress.SUMMARY, OnboardingProgress.initial(legacy, existingInstallation = false))
        }
    }
}
