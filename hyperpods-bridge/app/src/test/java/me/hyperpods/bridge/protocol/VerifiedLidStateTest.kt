package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class VerifiedLidStateTest {
    @Test fun oldAddressClosedHistoryCannotRepeatAnAlreadyOpenVerifiedCounter() {
        val tracker = LidOpeningTracker()
        assertFalse(tracker.observe("oldRpa", false, 1000, true, 1))
        assertTrue(tracker.observe("newRpa", true, 1200, true, 2))
        assertFalse(tracker.observe("oldRpa", true, 9000, true, 2))
        tracker.rearmAfterOwnedClose()
        assertFalse(tracker.observe("oldRpa", false, 9200, true, 2))
        assertTrue(tracker.observe("newRpa", true, 9400, true, 2))
    }

    @Test fun verifiedCounterRecoversMissedCloseInsideCooldown() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("ours", true, 1000, true, 1))
        assertFalse(tracker.observe("ours", true, 1100, true, 1))
        assertTrue(tracker.observe("ours", true, 1300, true, 2))
        assertFalse(tracker.observe("rotated", true, 1400, true, 2))
    }

    @Test fun verifiedCounterWrapsAndDeduplicatesAcrossQuietAddressRotation() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("ours", true, 1000, true, 7))
        assertTrue(tracker.observe("rotated", true, 1200, true, 0))
        assertFalse(tracker.observe("rotatedAgain", true, 60000, true, 0))
        assertTrue(tracker.observe("rotatedAgain", true, 60100, true, 1))
    }

    @Test fun neighbourCounterCannotCreateOrRearmVerifiedOpening() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("ours", true, 1000, true, 1))
        assertFalse(tracker.observe("other", true, 1200, false, 2))
        assertFalse(tracker.observe("other", true, 1400, false, 3))
        assertFalse(tracker.observe("other", false, 1500, false, 4))
        assertFalse(tracker.observe("rotated", true, 1600, true, 1))
        assertTrue(tracker.observe("rotated", true, 1700, true, 2))
    }

    @Test fun missingCounterRetainsExistingEdgesWithoutInventingCountChanges() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("ours", true, 1000, true, 1))
        assertFalse(tracker.observe("ours", true, 1200, true, null))
        assertFalse(tracker.observe("ours", true, 1400, true, 1))
        tracker.rearmAfterOwnedClose()
        assertFalse(tracker.observe("ours", false, 1500, true, 1))
        assertTrue(tracker.observe("ours", true, 1600, true, 1))
    }

    @Test fun oldScansCannotRewindVerifiedCounterOrCloseTheNewEvent() {
        val tracker = LidOpeningTracker()
        var closed = false
        fun scan(address: String, open: Boolean, count: Int, captured: Long): Boolean {
            if (!tracker.acceptScan(address, true, captured)) return false
            if (!open) closed = true // Same ordering as the host: filter before applying close.
            return tracker.observe(address, open, captured, true, count)
        }
        assertTrue(scan("ours", true, 1, 1000))
        assertTrue(scan("rotated", true, 2, 1300))
        assertFalse(scan("ours", false, 1, 1100))
        assertFalse(closed)
        assertFalse(scan("ours", true, 1, 1200))
        assertFalse(scan("rotated", true, 2, 1400))
        assertTrue(scan("rotated", true, 3, 1500))
    }

    @Test fun timestampHistoriesSeparateNeighboursFromVerifiedIdentity() {
        val tracker = LidOpeningTracker(addressLimit = 2)
        assertTrue(tracker.acceptScan("ours", true, 100))
        assertTrue(tracker.acceptScan("other", false, 900))
        assertTrue(tracker.acceptScan("rotated", true, 200))
        assertFalse(tracker.acceptScan("ours", true, 150))
        assertFalse(tracker.acceptScan("rotated", true, 200))
        assertFalse(tracker.acceptScan("other", false, 800))
        assertTrue(tracker.acceptScan("other2", false, 500))
    }

    @Test fun counterIsOnlyNewEvidenceForAnInCaseAdvertisement() {
        val data = ByteArray(27).apply {
            this[0] = 7; this[1] = 0x19; this[2] = 1; this[5] = 0x40
        }
        for (counter in 0..7) {
            data[8] = counter.toByte()
            assertEquals(counter, VerifiedLidState.proximity(data)!!.lidOpenCounter)
            assertTrue(VerifiedLidState.proximity(data)!!.lidOpen)
            data[8] = (counter or 8).toByte()
            assertEquals(counter, VerifiedLidState.proximity(data)!!.lidOpenCounter)
            assertFalse(VerifiedLidState.proximity(data)!!.lidOpen)
        }
        data[5] = 0
        assertNull(VerifiedLidState.proximity(data)!!.lidOpenCounter)
    }

    @Test fun ownedClosingEdgeAllowsImmediateReopeningWithoutChangingIdentityRules() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("ours", true, 1000, true))
        tracker.rearmAfterOwnedClose()
        assertFalse(tracker.observe("ours", false, 1100, true))
        assertTrue(tracker.observe("ours2", true, 1300, true))
        assertFalse(tracker.observe("neighbour", false, 1350))
        assertFalse(tracker.observe("ours3", true, 1400, true))
    }
    @Test fun verifiedClosingAndOpeningSurviveAddressRotation() {
        val tracker = LidOpeningTracker()
        assertFalse(tracker.observe("closed1", false, 1000, true))
        assertFalse(tracker.observe("closed2", false, 3000, true))
        assertTrue(tracker.observe("open1", true, 15000, true))
        assertFalse(tracker.observe("open2", true, 18000, true))
        assertFalse(tracker.observe("open3", true, 25000, true))
    }
    @Test fun neighboursCannotCloseOrRearmVerifiedCase() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("ours", true, 1000, true))
        assertFalse(tracker.observe("neighbour", false, 9000))
        assertFalse(tracker.observe("ours2", true, 10000, true))
        assertFalse(tracker.observe("ours2", false, 11000))
        assertFalse(tracker.observe("ours2", true, 12000, true))
    }
    @Test fun staleVerifiedClosedEdgeDoesNotTurnEveryNewAddressIntoAnOpening() {
        val tracker = LidOpeningTracker()
        tracker.observe("closed", false, 1000, true)
        tracker.observe("neighbour", true, 59000)
        assertFalse(tracker.observe("open", true, 60000, true))
    }
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun packet(key: ByteArray) = byteArrayOf(4, 0, 4, 0, 0x31, 0, 1, 1, 0, 16, 0) + key

    @Test fun bluetoothCoreAhVectorAndWrongIdentity() {
        // Bluetooth Core sample: IRK ec0234a357c8ad05341010a60a397d9b, prand 708194, hash 0dfbaa.
        val key = hex("ec0234a357c8ad05341010a60a397d9b").reversedArray()
        assertTrue(VerifiedLidState.verifies("70:81:94:0D:FB:AA", key))
        assertFalse(VerifiedLidState.verifies("70:81:94:0D:FB:AB", key))
        assertFalse(VerifiedLidState.verifies("30:81:94:0D:FB:AA", key))
        assertFalse(VerifiedLidState.verifies("not-a-device", key))
        assertFalse(VerifiedLidState.verifies("70:81:94:0D:FB:AA", ByteArray(15)))
    }
    @Test fun identityPacketMustBeCompleteAndUnambiguous() {
        val key = ByteArray(16) { it.toByte() }
        val full = packet(key)
        assertArrayEquals(key, VerifiedLidState.identityKey(full))
        for (size in 0 until full.size) assertNull(VerifiedLidState.identityKey(full.copyOf(size)))
        assertNull(VerifiedLidState.identityKey(full + byteArrayOf(0)))
        val duplicated = full.copyOf().apply { this[6] = 2 } + full.copyOfRange(7, full.size)
        assertNull(VerifiedLidState.identityKey(duplicated))
        assertNull(VerifiedLidState.identityKey(full.copyOf().apply { this[4] = 0x30 }))
        assertNull(VerifiedLidState.identityKey(full.copyOf().apply { this[7] = 4 }))
    }
    @Test fun observedPhoneLidValuesAndRepeatedManufacturerBlock() {
        val data = ByteArray(27).apply { this[0] = 7; this[1] = 0x19; this[2] = 1 }
        data[3] = 0x24; data[4] = 0x20
        for (closed in listOf(0x38, 0x19, 0x3A, 0x3B)) {
            data[8] = closed.toByte(); assertEquals(false, VerifiedLidState.proximity(data)!!.lidOpen)
        }
        for (open in listOf(0x31, 0x32, 0x33)) {
            data[8] = open.toByte()
            val repeated = VerifiedLidState.proximity(data + data)!!
            assertTrue(repeated.lidOpen)
            assertEquals(0x2420, repeated.model)
        }
        assertNull(VerifiedLidState.proximity(data.copyOf(26)))
        assertNull(VerifiedLidState.proximity(data.copyOf().apply { this[2] = 0 }))
    }
    @Test fun onePopupPerRealOpeningOfOneAddress() {
        val tracker = LidOpeningTracker()
        assertFalse(tracker.observe("CASE", false, 1000))
        assertTrue(tracker.observe("CASE", true, 2000))
        assertFalse(tracker.observe("CASE", true, 2200))
        assertFalse(tracker.observe("CASE", true, 14000)) // Silence is not evidence of closing.
        assertFalse(tracker.observe("CASE", false, 15000))
        assertTrue(tracker.observe("CASE", true, 25000))
    }
    @Test fun unresolvedAddressesWithoutClosedHistoryAndBudAdvertsNeverFire() {
        val tracker = LidOpeningTracker()
        assertFalse(tracker.observe("ROTATED", true, 1000)) // Unresolved: only an edge counts.
        assertFalse(tracker.observe("BUD", true, 1100)) // Lid bit that never reports closed.
        assertFalse(tracker.observe("BUD", true, 200000))
        assertFalse(tracker.observe("ROTATED", false, 202000))
        assertTrue(tracker.observe("ROTATED", true, 203000))
    }
    @Test fun resolvedAddressOpensFirstSeenOpenExactlyOnce() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("RESOLVED", true, 1000, trustedFirstSight = true))
        assertFalse(tracker.observe("RESOLVED", true, 1500, trustedFirstSight = true))
        assertFalse(tracker.observe("RESOLVED", false, 2000, trustedFirstSight = true))
        assertFalse(tracker.observe("RESOLVED", true, 3000, trustedFirstSight = true)) // Cooldown.
        assertFalse(tracker.observe("RESOLVED", false, 9000, trustedFirstSight = true))
        assertTrue(tracker.observe("RESOLVED", true, 10000, trustedFirstSight = true))
    }
    @Test fun resolvedAddressFirstSeenClosedIsNotAnOpening() {
        val tracker = LidOpeningTracker()
        assertFalse(tracker.observe("RESOLVED", false, 1000, trustedFirstSight = true))
        assertFalse(tracker.observe("RESOLVED", false, 2000, trustedFirstSight = true))
        assertTrue(tracker.observe("RESOLVED", true, 3000, trustedFirstSight = true))
    }
    /**
     * 用户报的"没开盖也弹窗"：壳体一直在广播时，随机地址轮换会让每一次都看起来像"首次见面"。
     * 真开盖的特征是先安静、再出现 —— 所以首次见面还要安静过 [LidOpeningTracker] 的窗口。
     */
    @Test fun rotatingAddressWhileTheCaseKeepsAdvertisingIsNotAnOpening() {
        val tracker = LidOpeningTracker()
        assertTrue(tracker.observe("A1", true, 1000, trustedFirstSight = true))
        assertFalse(tracker.observe("A2", true, 10_000, trustedFirstSight = true)) // 没安静过
        assertFalse(tracker.observe("A3", true, 20_000, trustedFirstSight = true))
        // 安静够久之后，新的首次见面才是真的开盖
        assertTrue(tracker.observe("A4", true, 60_000, trustedFirstSight = true))
    }

    @Test fun unverifiedFirstSightNeverFiresEvenAfterSilence() {
        val tracker = LidOpeningTracker()
        assertFalse(tracker.observe("RANDOM", true, 1000, trustedFirstSight = false))
        assertFalse(tracker.observe("RANDOM2", true, 60_000, trustedFirstSight = false))
    }

    @Test fun bounceIsSuppressedButFreshNextOpeningIsAllowed() {
        val tracker = LidOpeningTracker()
        tracker.observe("CASE", false, 900)
        assertTrue(tracker.observe("CASE", true, 1000))
        tracker.observe("CASE", false, 1100)
        assertFalse(tracker.observe("CASE", true, 1200))
        tracker.observe("CASE", false, 2000)
        assertFalse(tracker.observe("CASE", true, 4000))
        tracker.observe("CASE", false, 7000)
        assertTrue(tracker.observe("CASE", true, 8000))
    }
}
