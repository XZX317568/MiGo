package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class SharedSettingsDeadlineTest {
    @Test fun writeOnlyCurrentAcceptanceIsNotExpiredAsMissingReadback() {
        var now = 1L
        val knowledge = SharedSettingsKnowledge { now }
        val scope = SharedSettingsKnowledge.Scope("A", 1)
        knowledge.accepted(scope, "allow_off", "true", waitForReadback = false)
        now += 30 * 60 * 1000L
        assertEquals("requested", knowledge.status(scope, "allow_off").phase)
        assertNull(knowledge.settled(scope, "allow_off"))
    }
    @Test fun expiryIsBoundedDoesNotAuthorizeCompoundWritesAndAllowsLateReports() {
        var now = 100L
        val knowledge = SharedSettingsKnowledge { now }
        val scope = SharedSettingsKnowledge.Scope("A", 1)
        knowledge.reported(scope, "adaptive_volume", "false")
        knowledge.accepted(scope, "adaptive_volume", "true")
        now += SharedSettingsKnowledge.READBACK_WAIT_MS - 1
        assertEquals("requested", knowledge.status(scope, "adaptive_volume").phase)
        now++
        assertEquals("unconfirmed", knowledge.status(scope, "adaptive_volume").phase)
        assertNull(knowledge.settled(scope, "adaptive_volume"))
        assertTrue(knowledge.reported(scope, "adaptive_volume", "true"))
        assertEquals("true", knowledge.settled(scope, "adaptive_volume"))
        assertEquals("unknown", knowledge.status(scope.copy(sessionId = 2), "adaptive_volume").phase)
    }
}
