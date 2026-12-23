package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetChargePublishGateTest {

    @Test
    fun identicalClearedPayloadsAreDeduplicatedEvenWhenForced() {
        val gate = WidgetChargePublishGate()
        assertTrue(
            "First cleared broadcast publishes to wipe stale widget state",
            gate.shouldPublish(
                ready = false, left = false, right = false, caseCharging = false,
                artId = 0, validUntilMs = 0L, wallNowMs = 1_000L
            )
        )
        assertFalse(
            "Repeated cleared broadcast must not wake personalassistant/home",
            gate.shouldPublish(
                ready = false, left = false, right = false, caseCharging = false,
                artId = 0, validUntilMs = 0L, wallNowMs = 10_000L
            )
        )
        assertFalse(
            "Screen-on force flag still suppresses redundant all-zero cleared broadcasts",
            gate.shouldPublish(
                ready = false, left = false, right = false, caseCharging = false,
                artId = 0, validUntilMs = 0L, wallNowMs = 20_000L, force = true
            )
        )
    }

    @Test
    fun activePayloadPublishesOnChangeOnForceAndBeforeLeaseExpiry() {
        val gate = WidgetChargePublishGate(renewLeadMs = 12_000L)
        assertTrue(
            "Initial active state publishes",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 3, validUntilMs = 130_000L, wallNowMs = 100_000L
            )
        )
        assertFalse(
            "Immediate identical active update with plenty of lease remaining is skipped",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 3, validUntilMs = 135_000L, wallNowMs = 105_000L
            )
        )
        assertTrue(
            "When approaching lease expiry and validUntil extends, renews TTL",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 3, validUntilMs = 150_000L, wallNowMs = 120_000L
            )
        )
        assertFalse(
            "When retained reading TTL does not extend, does not re-broadcast",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 3, validUntilMs = 150_000L, wallNowMs = 145_000L
            )
        )
        assertTrue(
            "Screen-on force republishes active state for reloaded widgets",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 3, validUntilMs = 150_000L, wallNowMs = 146_000L, force = true
            )
        )
        assertTrue(
            "Charging state change publishes immediately",
            gate.shouldPublish(
                ready = true, left = false, right = false, caseCharging = true,
                artId = 3, validUntilMs = 150_000L, wallNowMs = 146_500L
            )
        )
        assertTrue(
            "Transition back to cleared publishes once",
            gate.shouldPublish(
                ready = false, left = false, right = false, caseCharging = false,
                artId = 0, validUntilMs = 0L, wallNowMs = 147_000L
            )
        )
        assertFalse(
            "Second cleared broadcast after transition is suppressed",
            gate.shouldPublish(
                ready = false, left = false, right = false, caseCharging = false,
                artId = 0, validUntilMs = 0L, wallNowMs = 148_000L
            )
        )
    }

    @Test
    fun resetAllowsNextExplicitReply() {
        val gate = WidgetChargePublishGate()
        assertTrue(gate.shouldPublish(false, false, false, false, 0, 0L, 1_000L))
        assertFalse(gate.shouldPublish(false, false, false, false, 0, 0L, 2_000L))
        gate.reset()
        assertTrue(gate.shouldPublish(false, false, false, false, 0, 0L, 3_000L))
    }

    @Test
    fun standbyTransitionAndDeadlineShrinkPublishImmediately() {
        val gate = WidgetChargePublishGate(renewLeadMs = 12_000L)
        // Live session capped by 30s control lease.
        assertTrue(
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 10, validUntilMs = 130_000L, wallNowMs = 100_000L, live = true
            )
        )
        // Probe yields to standby 3s later: retained reading is valid for 597s; must publish
        // immediately so MAML does not expire at 30s without a standby ticker.
        assertTrue(
            "Transition from live lease to standby retained TTL must publish immediately",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 10, validUntilMs = 700_000L, wallNowMs = 103_000L, live = false
            )
        )
        // Repeat tick while in standby with unchanged deadline is suppressed.
        assertFalse(
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 10, validUntilMs = 700_000L, wallNowMs = 110_000L, live = false
            )
        )
        // Deadline shrinkage (e.g., reading TTL nearing expiry) publishes immediately.
        assertTrue(
            "Shortened deadline must publish so MAML cannot outlive actual TTL",
            gate.shouldPublish(
                ready = true, left = true, right = false, caseCharging = false,
                artId = 10, validUntilMs = 111_000L, wallNowMs = 110_000L, live = false
            )
        )
        // Zero expiry while ready/not-charging publishes immediately.
        assertTrue(
            gate.shouldPublish(
                ready = true, left = false, right = false, caseCharging = false,
                artId = 10, validUntilMs = 130_000L, wallNowMs = 110_000L, live = true
            )
        )
        assertTrue(
            "Zero deadline must publish even when charging booleans are unchanged",
            gate.shouldPublish(
                ready = true, left = false, right = false, caseCharging = false,
                artId = 10, validUntilMs = 0L, wallNowMs = 110_000L, live = true
            )
        )
    }
}
