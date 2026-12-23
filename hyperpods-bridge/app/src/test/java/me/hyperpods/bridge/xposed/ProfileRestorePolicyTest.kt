package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileRestorePolicyTest {
    private val defer = ProfileRestorePolicy.Action.DEFER
    private val restore = ProfileRestorePolicy.Action.RESTORE
    private val complete = ProfileRestorePolicy.Action.COMPLETE

    @Test fun revocationNeverForbidsAConnectedOrUnknownProfile() {
        for (state in listOf(null, -1, 1, 2, 3))
            assertEquals(defer, ProfileRestorePolicy.decide(0, 100, 100, state))
        assertEquals(restore, ProfileRestorePolicy.decide(0, 100, 100, 0))
    }

    @Test fun revocationNeverAllowsADisconnectedOrUnknownProfile() {
        for (state in listOf(null, -1, 0, 1, 3))
            assertEquals(defer, ProfileRestorePolicy.decide(100, 0, 0, state))
        assertEquals(restore, ProfileRestorePolicy.decide(100, 0, 0, 2))
    }

    @Test fun userChangesWinAndUnknownPolicyDoesNotAuthorizeAWrite() {
        assertEquals(complete, ProfileRestorePolicy.decide(0, 100, 0, 2))
        assertEquals(complete, ProfileRestorePolicy.decide(100, 0, 100, 0))
        assertEquals(complete, ProfileRestorePolicy.decide(0, 100, -1, null))
        assertEquals(defer, ProfileRestorePolicy.decide(0, 100, null, 0))
    }
}
