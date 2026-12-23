package me.hyperpods.bridge.head.comms

import me.hyperpods.bridge.head.HeadReplyAuthorization
import org.junit.Assert.*
import org.junit.Test

class HeadDedicatedReplyPolicyTest {
    @Test fun configuredProtectionAllowsAttemptWithoutClaimingAuthentication() {
        assertTrue(HeadDedicatedReplyPolicy.read(true) { false }.canPrepareReply)
        val protected = HeadDedicatedReplyPolicy.read(true) { true }
        assertTrue(protected.canPrepareReply)
        assertTrue(protected.reason!!.contains("回复时检查"))
    }
    @Test fun unavailableConfigurationDoesNotOfferDedicatedReply() {
        assertFalse(HeadDedicatedReplyPolicy.read(true) { null }.canPrepareReply)
        assertFalse(HeadDedicatedReplyPolicy.read(true) { throw SecurityException() }.canPrepareReply)
    }
    @Test fun differentUserDoesNotQueryOrReuseThisUsersPass() {
        assertFalse(HeadDedicatedReplyPolicy.read(false) { fail("wrong user query"); false }.canPrepareReply)
        assertEquals(HeadReplyAuthorization.DIFFERENT_USER,
            HeadDedicatedReplyPolicy.authorize(false) { fail("wrong user pass query"); true })
    }
    @Test fun originalPassAuthorizesOnlyTheExplicitAction() {
        var pass: Boolean? = true
        val query = { pass }
        assertEquals(HeadReplyAuthorization.ALLOWED, HeadDedicatedReplyPolicy.authorize(true, query))
        pass = false
        assertEquals(HeadReplyAuthorization.APP_UNLOCK_REQUIRED, HeadDedicatedReplyPolicy.authorize(true, query))
        pass = null
        assertEquals(HeadReplyAuthorization.UNAVAILABLE, HeadDedicatedReplyPolicy.authorize(true, query))
    }
    @Test fun failedServiceCannotSilentlyBecomeUnlocked() {
        for (error in listOf(NoSuchMethodException(), SecurityException(), LinkageError())) {
            assertEquals(HeadReplyAuthorization.UNAVAILABLE,
                HeadDedicatedReplyPolicy.authorize(true) { throw error })
        }
    }
    @Test fun unknownWireReasonIsUnavailableAndKnownCodesAreDistinct() {
        val values = HeadReplyAuthorization.values()
        assertEquals(values.size, values.map { it.wireCode }.toSet().size)
        for (value in values) assertEquals(value, HeadReplyAuthorization.fromWire(value.wireCode))
        assertEquals(HeadReplyAuthorization.UNAVAILABLE, HeadReplyAuthorization.fromWire(999))
    }
}
