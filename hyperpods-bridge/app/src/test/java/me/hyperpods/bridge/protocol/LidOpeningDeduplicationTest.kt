package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LidOpeningDeduplicationTest {
    private val tracker = LidOpeningTracker()
    private val owner = Any()
    private val events = LidEventState()
    private var current: LidEventState.Event? = null

    // Match the host's order: parse, reject stale scans, close owned work, then observe.
    private fun scan(address: String, open: Boolean, at: Long, counter: Int? = null): Boolean {
        val packet = ByteArray(27).apply {
            this[0] = 7; this[1] = 0x19; this[2] = 1
            this[3] = 0x24; this[4] = 0x20
            this[5] = if (counter != null) 0x40 else 0
            this[8] = ((counter ?: 0) or if (open) 0 else 8).toByte()
        }
        val proximity = VerifiedLidState.proximity(packet)!!
        if (!tracker.acceptScan(address, true, at * 1_000_000)) return false
        if (!proximity.lidOpen && events.close(owner, address, true)) tracker.rearmAfterOwnedClose()
        val opening = tracker.observe(address, proximity.lidOpen, at, true, proximity.lidOpenCounter)
        if (opening) current = events.open(owner, "target", address, true)
        return opening
    }

    @Test fun oldAddressClosedHistoryCannotReopenAnAlreadyOpenCaseWithoutCounter() {
        assertFalse(scan("oldRpa", false, 1000))
        assertTrue(scan("newRpa", true, 1200))
        val opening = current!!
        events.defer(opening, 90_000)
        assertFalse(scan("newRpa", true, 8000))
        assertFalse("An old address must not launch a second opening while the case stays open",
            scan("oldRpa", true, 8200))
        assertEquals("Deduplication must preserve the original opening's deferred work",
            opening, events.resume(owner, "target", 8300))
    }

    @Test fun missingCounterOnOldAddressCannotRepeatTheLastCountedOpening() {
        assertFalse(scan("oldRpa", false, 1000, 1))
        assertTrue(scan("newRpa", true, 1200, 2))
        assertFalse(scan("newRpa", true, 8000, 2))
        assertFalse("A packet without an in-case counter is not evidence of another opening",
            scan("oldRpa", true, 8200))
    }

    @Test fun freshOwnedCloseStillAllowsImmediateReopeningAcrossAddresses() {
        assertFalse(scan("oldRpa", false, 1000))
        assertTrue(scan("newRpa", true, 1200))
        assertFalse(scan("newRpa", false, 1300))
        assertTrue(scan("oldRpa", true, 1400))
        assertFalse(scan("newRpa", true, 8000))
    }

    @Test fun changedVerifiedCounterStillRecoversAMissedCloseOnOldAddress() {
        assertFalse(scan("oldRpa", false, 1000, 1))
        assertTrue(scan("newRpa", true, 1200, 2))
        assertTrue(scan("oldRpa", true, 1400, 3))
        assertFalse(scan("newRpa", true, 8000, 3))
    }

    @Test fun unverifiedOwnAddressEdgeRetainsItsExistingContract() {
        assertTrue(tracker.observe("verified", true, 1000, true))
        assertFalse(tracker.observe("provisional", false, 7000))
        assertTrue(tracker.observe("provisional", true, 8000))
        assertFalse(tracker.observe("provisional", true, 9000))
    }
}
