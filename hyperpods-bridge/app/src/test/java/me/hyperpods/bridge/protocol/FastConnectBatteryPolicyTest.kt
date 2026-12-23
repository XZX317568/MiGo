package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The publish decision: "nothing to say" is not the same as "could not say it", and the repeat
 * window is measured on the monotonic clock.
 */
class FastConnectBatteryPolicyTest {

    private fun decide(
        address: String? = "02:AC:ED:00:00:01",
        left: Int = 100,
        right: Int = 99,
        caseBattery: Int = 88,
        charge: Int = FastConnectBattery.CHARGE_LEFT,
        lastSignature: String? = null,
        lastSentAtMs: Long = 0L,
        nowMs: Long = 1_000L
    ) = FastConnectBatteryPolicy.decide(
        address, left, right, caseBattery, charge, lastSignature, lastSentAtMs, nowMs
    )

    @Test
    fun noAddressMeansNothingToPublish() {
        assertEquals(BatteryPublishDecision.INVALID, decide(address = null))
        assertEquals(BatteryPublishDecision.INVALID, decide(address = ""))
    }

    @Test
    fun anAllUnknownReadingIsInvalid() {
        assertEquals(BatteryPublishDecision.INVALID, decide(left = -1, right = -1, caseBattery = -1))
    }

    @Test
    fun aCaseOnlyReadingIsPublished() {
        assertEquals(
            BatteryPublishDecision.SENT,
            decide(left = -1, right = -1, caseBattery = 88)
        )
    }

    @Test
    fun anUnchangedReadingInsideTheWindowIsSuppressed() {
        val signature = FastConnectBatteryPolicy.signature("02:AC:ED:00:00:01", 100, 99, 88, FastConnectBattery.CHARGE_LEFT)
        assertEquals(
            BatteryPublishDecision.SUPPRESSED,
            decide(lastSignature = signature, lastSentAtMs = 1_000L, nowMs = 1_000L + BatteryPushPolicy.KEEPALIVE_MS - 1)
        )
    }

    @Test
    fun anUnchangedReadingAtTheKeepAliveGoesOutAgain() {
        val signature = FastConnectBatteryPolicy.signature("02:AC:ED:00:00:01", 100, 99, 88, FastConnectBattery.CHARGE_LEFT)
        assertEquals(
            BatteryPublishDecision.SENT,
            decide(lastSignature = signature, lastSentAtMs = 1_000L, nowMs = 1_000L + BatteryPushPolicy.KEEPALIVE_MS)
        )
    }

    @Test
    fun aChangedReadingGoesOutImmediately() {
        val signature = FastConnectBatteryPolicy.signature("02:AC:ED:00:00:01", 100, 99, 88, FastConnectBattery.CHARGE_LEFT)
        assertEquals(
            BatteryPublishDecision.SENT,
            decide(left = 99, lastSignature = signature, lastSentAtMs = 1_000L, nowMs = 1_100L)
        )
    }

    @Test
    fun aChargingBitIsPartOfTheSignature() {
        val withoutCharge = FastConnectBatteryPolicy.signature("02:AC:ED:00:00:01", 100, 99, 88, 0)
        assertEquals(
            BatteryPublishDecision.SENT,
            decide(charge = FastConnectBattery.CHARGE_LEFT, lastSignature = withoutCharge, nowMs = 1_100L)
        )
    }
}
