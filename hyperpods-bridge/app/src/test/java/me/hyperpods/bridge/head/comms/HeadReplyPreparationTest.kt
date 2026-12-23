package me.hyperpods.bridge.head.comms

import me.hyperpods.bridge.head.HeadReplyAuthorization
import org.junit.Assert.*
import org.junit.Test

class HeadReplyPreparationTest {
    @Test fun preparationIsOnceOnlyAndDoesNotConsumeSendGate() {
        val authorization = HeadReplyPreparation(); val send = HeadActionGate()
        assertFalse(authorization.authorized())
        assertTrue(authorization.begin()); assertFalse(authorization.begin())
        assertTrue(send.available()); assertFalse(authorization.authorized())
        assertTrue(authorization.complete(HeadReplyAuthorization.ALLOWED))
        assertTrue(authorization.authorized()); assertTrue(send.claim()); assertTrue(send.tryCommit())
        assertFalse(authorization.complete(HeadReplyAuthorization.POLICY_DENIED))
        assertTrue(authorization.authorized())
    }
    @Test fun cancellationSuppressesLateCallbacksAndCannotBeRestarted() {
        for (started in listOf(false, true)) {
            val value = HeadReplyPreparation()
            if (started) assertTrue(value.begin())
            value.cancel(); value.cancel()
            assertFalse(value.complete(HeadReplyAuthorization.ALLOWED))
            assertFalse(value.authorized()); assertFalse(value.begin())
        }
    }
    @Test fun denialAndTimeoutCannotBeUpgradedByDuplicateSuccess() {
        for (reason in listOf(HeadReplyAuthorization.POLICY_DENIED, HeadReplyAuthorization.TIMEOUT)) {
            val value = HeadReplyPreparation(); assertTrue(value.begin())
            assertTrue(value.complete(reason)); assertFalse(value.authorized())
            assertFalse(value.complete(HeadReplyAuthorization.ALLOWED)); assertFalse(value.begin())
        }
    }
    @Test fun revokingAllowedPreparationRequiresANewTarget() {
        val value = HeadReplyPreparation(); value.begin(); value.complete(HeadReplyAuthorization.ALLOWED)
        value.cancel(); assertFalse(value.authorized()); assertFalse(value.begin())
        val replacement = HeadReplyPreparation()
        assertTrue(replacement.begin()); assertTrue(replacement.complete(HeadReplyAuthorization.ALLOWED))
    }
}
