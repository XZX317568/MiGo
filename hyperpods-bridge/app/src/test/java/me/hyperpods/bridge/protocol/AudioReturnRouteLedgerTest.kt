package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class AudioReturnRouteLedgerTest {
    private fun command(id: Long, start: Long = 100, end: Long = start + 20_000) =
        AudioReturnRouteCommand(AudioReturnRouteRequest(id, "AA:BB:CC:DD:EE:FF", 7, 4, start, end), 12)

    @Test fun cancelBeforeConnectLeavesATombstoneAndDuplicateConnectCannotReactivateIt() {
        val ledger = AudioReturnRouteLedger()
        val old = command(1)
        ledger.revoke(old, 200)
        assertFalse(ledger.admit(old, 201))
        assertFalse(ledger.current(old, 202))
        val fresh = command(2, 300)
        assertTrue(ledger.admit(fresh, 300))
        ledger.revoke(old, 301)
        assertTrue(ledger.current(fresh, 302))
    }

    @Test fun newerIntentSupersedesAnOldCallbackAndDelayedConnect() {
        val ledger = AudioReturnRouteLedger()
        val old = command(1)
        val fresh = command(2, 150)
        assertTrue(ledger.admit(old, 100))
        assertTrue(ledger.admit(fresh, 150))
        assertFalse(ledger.current(old, 151))
        assertFalse(ledger.admit(old, 152))
        assertTrue(ledger.current(fresh, 153))
    }

    @Test fun shorterNewDeadlineStillRetainsTheOlderGenerationTombstone() {
        val ledger = AudioReturnRouteLedger()
        val old = command(1)
        val fresh = command(2, 200, 500)
        assertTrue(ledger.admit(old, 100))
        ledger.revoke(fresh, 200)
        assertFalse(ledger.admit(old, 600))
        assertFalse(ledger.current(fresh, 600))
        assertFalse(ledger.admit(old, 20_100))
    }

    @Test fun deadlineAndRevokedSupportAreFinalForTheSameIntent() {
        val ledger = AudioReturnRouteLedger()
        val request = command(1)
        assertTrue(ledger.admit(request, 100))
        ledger.revokeUnless(200) { false }
        assertFalse(ledger.admit(request, 201))
        assertFalse(ledger.current(request, 20_100))
        assertFalse(ledger.admit(request, 20_101))
        assertFalse(ledger.admit(command(2, 300, 30_000), 300))
        assertFalse(ledger.admit(command(3, 500), 499))
    }
}
