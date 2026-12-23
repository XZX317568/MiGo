package me.hyperpods.bridge.head.comms

import org.junit.Assert.*
import org.junit.Test

class HeadCallRecoveryPolicyTest {
    @Test fun startupNeverRestoresWithRootRegardlessOfSavedFeatureState() {
        for (enabled in listOf(false, true)) for (calls in listOf(false, true))
            assertFalse(HeadCallRecoveryPolicy.mayRestore(false, enabled, calls))
    }

    @Test fun explicitRecoveryRequiresInactiveCallHandling() {
        assertFalse(HeadCallRecoveryPolicy.mayRestore(true, true, true))
        assertTrue(HeadCallRecoveryPolicy.mayRestore(true, true, false))
        assertTrue(HeadCallRecoveryPolicy.mayRestore(true, false, true))
        assertTrue(HeadCallRecoveryPolicy.mayRestore(true, false, false))
    }
}
