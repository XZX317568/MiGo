package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class BleObservationPolicyTest {
    private val target = "AA:BB:CC:DD:EE:FF"
    private val rpa = "70:81:94:0D:FB:AA"
    private fun key() = "ec0234a357c8ad05341010a60a397d9b".chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray().reversedArray()
    private fun identity() = BleObservationIdentity.fromPairedTarget(target, target, true, key())!!
    private fun packet(primaryLeft: Boolean = true, buds: Int = 0x87, flagsCase: Int = 0x56) =
        ByteArray(27).apply {
            this[0] = 7; this[1] = 0x19; this[2] = 1; this[3] = 0x24; this[4] = 0x20
            this[5] = if (primaryLeft) 0x20 else 0
            this[6] = buds.toByte(); this[7] = flagsCase.toByte()
        }
    private fun accept(identity: BleObservationIdentity? = identity(), address: String = rpa,
        data: ByteArray = packet(), at: Long = 1100L, started: Long = 1000L,
        now: Long = 1200L, previous: Long = 0L) =
        BleObservationAdmission.accept(target, identity, address, data, at, started, now, previous)

    @Test fun pairedIdentityResolvesOnlyItsTargetAndRpa() {
        val identity = identity()
        assertTrue(identity.verifies(target.lowercase(), rpa))
        assertFalse(identity.verifies("BB:BB:CC:DD:EE:FF", rpa))
        assertFalse(identity.verifies(target, "70:81:94:0D:FB:AB"))
        assertFalse(identity.verifies(target, target)) // Address equality is not identity proof.
    }

    @Test fun missingStaleUnbondedAndMalformedIdentityCannotAuthorizeBattery() {
        assertNull(BleObservationIdentity.fromPairedTarget(target, target, false, key()))
        assertNull(BleObservationIdentity.fromPairedTarget(target, "BB:BB:CC:DD:EE:FF", true, key()))
        assertNull(BleObservationIdentity.fromPairedTarget(target, target, true, null))
        assertNull(BleObservationIdentity.fromPairedTarget(target, target, true, ByteArray(15)))
        assertNull(BleObservationIdentity.fromPairedTarget("not an address", target, true, key()))
        assertNull(accept(identity = null))
        assertNull(accept(address = "70:81:94:0D:FB:AB"))
    }

    @Test fun identityCopiesItsInputAndBecomesInertAfterDisposal() {
        val key = key()
        val identity = BleObservationIdentity.fromPairedTarget(target, target, true, key)!!
        key.fill(0)
        assertTrue(identity.verifies(target, rpa))
        identity.destroy()
        assertFalse(identity.verifies(target, rpa))
    }

    @Test fun malformedOrUnpairedManufacturerBlocksCannotBecomeReadings() {
        for (size in 0 until 27) assertNull(accept(data = packet().copyOf(size)))
        for (index in 0..2) assertNull(accept(data = packet().also { it[index] = 0 }))
        assertNotNull(accept(data = packet() + packet())) // Existing repeated-block convention.
    }

    @Test fun slotMappingFollowsThePrimaryBudAndChargingBits() {
        val leftPrimary = BleProximityBattery.parse(packet())!!
        assertEquals(BleProximityBattery.Slot(70, true), leftPrimary.left)
        assertEquals(BleProximityBattery.Slot(80, false), leftPrimary.right)
        assertEquals(BleProximityBattery.Slot(60, true), leftPrimary.case)
        val rightPrimary = BleProximityBattery.parse(packet(primaryLeft = false))!!
        assertEquals(leftPrimary.left, rightPrimary.right)
        assertEquals(leftPrimary.right, rightPrimary.left)
        assertEquals(leftPrimary.case, rightPrimary.case)
    }

    @Test fun unknownSlotsDoNotClaimChargingOrZeroPercent() {
        val value = BleProximityBattery.parse(packet(buds = 0xf0, flagsCase = 0x7f))!!
        assertEquals(BleProximityBattery.Slot(0, true), value.left)
        assertEquals(BleProximityBattery.Slot(), value.right)
        assertEquals(BleProximityBattery.Slot(), value.case)
        assertNull(accept(data = packet(buds = 0xff, flagsCase = 0x7f)))
    }

    @Test fun fullChargeNibblesRetainVendoredParserMeaning() {
        for (nibble in 10..14) assertEquals(100,
            BleProximityBattery.parse(packet(buds = nibble))!!.left.level)
    }

    @Test fun staleFutureRepeatedAndPreviousRunAdvertisementsAreRejected() {
        assertNull(accept(at = 999))
        assertNull(accept(at = 0))
        assertNull(accept(at = 1201))
        assertNull(accept(at = 1100, now = 6101))
        assertNull(accept(previous = 1100))
        assertNull(accept(previous = 1150))
        assertNotNull(accept(at = 1100, now = 6100))
    }

    @Test fun readingAgeIsAdvertisementTimeAndUsesSharedFreshnessPolicy() {
        val reading = accept()!!
        assertEquals(1100L, reading.observedAtElapsedMs)
        assertTrue(reading.isFreshFor(target, 1100 + BatteryFreshness.STALE_AFTER_MS))
        assertFalse(reading.isFreshFor(target, 1101 + BatteryFreshness.STALE_AFTER_MS))
        assertFalse(reading.isFreshFor(target, 1099))
        assertFalse(reading.isFreshFor("BB:BB:CC:DD:EE:FF", 1200))
    }

    @Test fun fallbackNeverOverridesFreshAacpOrCrossesTarget() {
        val reading = accept()!!
        AppBleBatteryStore.update(BleObservationState(targetAddress = target, reading = reading))
        assertNull(AppBleBatteryStore.fallback(target, 1200, hasFreshAacpReport = true))
        assertEquals(reading, AppBleBatteryStore.fallback(target, 1200, hasFreshAacpReport = false))
        assertNull(AppBleBatteryStore.fallback("BB:BB:CC:DD:EE:FF", 1200, false))
        assertNull(AppBleBatteryStore.fallback(target, 1201 + BatteryFreshness.STALE_AFTER_MS, false))
        AppBleBatteryStore.clear()
        assertNull(AppBleBatteryStore.fallback(target, 1200, false))
    }
}
