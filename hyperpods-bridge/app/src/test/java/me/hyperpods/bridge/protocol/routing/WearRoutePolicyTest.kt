package me.hyperpods.bridge.protocol.routing

import org.junit.Assert.*
import org.junit.Test

class WearRoutePolicyTest {
    private val target = "AA:BB:CC:DD:EE:FF"
    private fun policy() = WearRoutePolicy().apply { update(this@WearRoutePolicyTest.target, true, false, false) }
    @Test fun unknownAndUnwornDeferButAnotherDeviceIsUntouched() {
        val p = policy()
        assertTrue(p.blockAutomatic(target))
        assertFalse(p.blockAutomatic("other"))
        assertFalse(p.canSelectDeferred(target))
    }
    @Test fun stableWearReleasesOnlyAPreviouslyDeferredSelection() {
        val p = policy()
        assertFalse(p.update(target, true, true, false))
        p.update(target, true, false, false)
        p.blockAutomatic(target)
        assertTrue(p.update(target, true, true, false))
        p.activated()
        assertFalse(p.canSelectDeferred(target))
    }
    @Test fun removalOrPeerOwnershipRevokesQueuedSelection() {
        val p = policy(); p.blockAutomatic(target)
        assertFalse(p.update(target, true, true, true))
        assertTrue(p.update(target, true, true, false))
        p.update(target, true, false, false)
        assertFalse(p.canSelectDeferred(target))
    }
    @Test fun peerPlaybackIsNotTakenByAnAutomaticConnectionEvenWhenWorn() {
        val p = policy()
        p.update(target, true, true, true)
        assertTrue(p.blockAutomatic(target))
        assertFalse(p.canSelectDeferred(target))
    }
    @Test fun manualHeadphoneSelectionWorksWhileUnworn() {
        val p = policy(); p.blockAutomatic(target); p.selectedManually(target)
        assertFalse(p.blockAutomatic(target))
        assertFalse(p.update(target, true, true, false))
    }
    @Test fun phonePickerChoiceIsNotUndoneWhenWorn() {
        val p = policy(); p.blockAutomatic(target); p.selectedManually(null)
        assertFalse(p.update(target, true, true, false))
        assertTrue(p.blockAutomatic(target))
        assertFalse(p.blockAutomatic("other"))
    }
    @Test fun disabledDetectionKeepsOriginalRouting() {
        val p = policy(); p.blockAutomatic(target)
        assertTrue(p.update(target, false, false, false))
        assertFalse(p.blockAutomatic(target))
    }
    @Test fun disconnectAndTargetReplacementRevokeOldWearAndManualChoice() {
        val p = policy(); p.selectedManually(target)
        val epoch = p.selectionEpoch
        p.disconnected(target)
        assertTrue(p.selectionEpoch > epoch)
        assertTrue(p.blockAutomatic(target))
        p.update("other", true, false, false)
        assertFalse(p.canSelectDeferred(target))
        assertFalse(p.blockAutomatic(target))
        assertTrue(p.blockAutomatic("other"))
    }
    @Test fun confirmedCaseReleasesEvenOldManualTargetAndRearmsNextWear() {
        val p = policy(); p.selectedManually(target)
        p.update(target, true, false, false, true)
        assertTrue(p.shouldReleaseToPhone(target))
        assertFalse(p.shouldReleaseToPhone("other"))
        assertTrue(p.blockAutomatic(target))
        assertTrue(p.update(target, true, true, false, false))
        assertFalse(p.shouldReleaseToPhone(target))
    }
    @Test fun removalUnknownAndDisabledDetectionDoNotForcePhoneOutput() {
        val p = policy()
        assertFalse(p.shouldReleaseToPhone(target))
        p.update(target, false, false, false, true)
        assertFalse(p.shouldReleaseToPhone(target))
        p.update(target, true, true, false, true)
        assertFalse(p.shouldReleaseToPhone(target))
    }
    @Test fun bothRemovedOutsideCaseReleaseAndOneRemainingDoesNot() {
        val p = policy()
        p.update(target, true, true, false)
        assertFalse(p.shouldReleaseToPhone(target))
        p.update(target, true, false, false, removalConfirmed = true)
        assertTrue(p.shouldReleaseToPhone(target))
        val epoch = p.selectionEpoch
        p.update(target, true, false, false, removalConfirmed = true)
        assertEquals(epoch, p.selectionEpoch)
        p.update(target, true, false, false)
        assertTrue(p.selectionEpoch > epoch)
        assertFalse(p.shouldReleaseToPhone(target))
        assertTrue(p.update(target, true, true, false))
    }
    @Test fun manualChoiceAfterRemovalWinsUntilNextWearCycle() {
        val p = policy()
        p.update(target, true, false, false, removalConfirmed = true)
        p.selectedManually(target)
        assertFalse(p.shouldReleaseToPhone(target))
        p.update(target, true, false, false, removalConfirmed = true)
        assertFalse(p.shouldReleaseToPhone(target))
        p.update(target, true, true, false)
        p.update(target, true, false, false, removalConfirmed = true)
        assertTrue(p.shouldReleaseToPhone(target))
    }
    @Test fun phoneChoiceSurvivesRemovalAndNextWear() {
        val p = policy(); p.selectedManually(null)
        p.update(target, true, false, false, removalConfirmed = true)
        assertFalse(p.update(target, true, true, false))
        assertTrue(p.blockAutomatic(target))
    }
    @Test fun controlRecoveryKeepsPendingReleaseButRevokesOldWearAndQueuedEpoch() {
        val p = policy()
        p.update(target, true, false, false, removalConfirmed = true)
        assertTrue(p.shouldReleaseToPhone(target))
        val epoch = p.selectionEpoch
        p.controlChanged(retainIntent = true)
        assertTrue(p.selectionEpoch > epoch)
        assertFalse(p.shouldReleaseToPhone(target))
        assertFalse(p.canSelectDeferred(target))
        assertFalse(p.update(target, true, false, false))
        assertFalse(p.update(target, true, true, true))
        assertTrue(p.update(target, true, true, false))
        p.activated()
        assertFalse(p.canSelectDeferred(target))
    }
    @Test fun pickerChoiceSurvivesControlRecoveryWithinTheSamePhysicalConnection() {
        for (choice in listOf(null, "other")) {
            val p = policy()
            p.selectedManually(choice)
            p.controlChanged(retainIntent = true)
            p.update(target, true, false, false, removalConfirmed = true)
            assertFalse(p.update(target, true, true, false))
            assertTrue(p.blockAutomatic(target))
        }
    }
    @Test fun physicalDiscontinuityDropsRecoveryAndPickerIntent() {
        val p = policy()
        p.update(target, true, false, false, removalConfirmed = true)
        p.controlChanged(retainIntent = false)
        assertFalse(p.update(target, true, true, false))
        p.selectedManually(null)
        p.controlChanged(retainIntent = true)
        p.disconnected(target)
        assertTrue(p.blockAutomatic(target))
        assertTrue(p.update(target, true, true, false))
    }
    @Test fun recoveryWithoutAnEarlierDeferredRouteDoesNotInventOne() {
        val p = policy()
        p.update(target, true, true, false)
        p.controlChanged(retainIntent = true)
        assertFalse(p.update(target, true, true, false))
        assertFalse(p.canSelectDeferred(target))
    }

    @Test fun findActivationPreservesOneWearRestore() {
        val p = policy()
        p.update(target, true, false, false, removalConfirmed = true)
        assertTrue(p.beginFindRoute(target, "first", Long.MAX_VALUE))
        p.activated()
        assertTrue(p.endFindRoute(target, "first"))
        assertTrue(p.update(target, true, true, false))
        p.activated()
        assertFalse(p.update(target, true, true, false))
    }

    @Test fun findRouteTemporarilyPermitsUnwornOutputThenReleasesBackToPhone() {
        var clock = 1_000L
        val p = WearRoutePolicy { clock }
        p.update(target, true, false, false, removalConfirmed = true)
        assertTrue(p.shouldReleaseToPhone(target))
        assertTrue(p.blockAutomatic(target))
        assertTrue(p.beginFindRoute(target, "one", deadline = 36_000L))
        assertFalse(p.shouldReleaseToPhone(target))
        assertFalse(p.blockAutomatic(target))
        assertTrue("ending find while still unworn releases back to phone", p.endFindRoute(target, "one"))
        assertTrue(p.shouldReleaseToPhone(target))
        assertTrue("find route did not create a permanent manual override", p.blockAutomatic(target))
        assertTrue(p.beginFindRoute(target, "one", deadline = 5_000L))
        clock = 6_000L
        assertTrue("expired find lease restores unworn release", p.shouldReleaseToPhone(target))
    }
}
