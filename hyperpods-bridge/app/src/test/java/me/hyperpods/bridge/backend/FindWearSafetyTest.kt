package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

class FindWearSafetyTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private fun report(at: String = "1000", session: Long = 7, connected: Boolean = true) =
        ControlUiSnapshot(session, 2000, address, connected, 0,
            mapOf("wear_observed_at" to at), mapOf("wear_left" to true, "wear_right" to false))

    @Test fun blocksOnlyTheReportedWornEar() {
        assertTrue(FindWearSafety.isWorn(report(), address, 7, true, 2000))
        assertFalse(FindWearSafety.isWorn(report(), address, 7, false, 2000))
    }
    @Test fun ignoresOldFutureMissingAndDisconnectedEvidence() {
        listOf(report("0"), report("bad"), report("2001"), report(connected = false), null).forEach {
            assertFalse(FindWearSafety.isWorn(it, address, 7, true, 2000))
        }
        assertFalse(FindWearSafety.isWorn(report(), address, 7, true, 11001))
        assertTrue(FindWearSafety.isWorn(report(), address, 7, true, 11000))
    }
    @Test fun neverBorrowsEvidenceFromAnotherTargetOrSession() {
        assertFalse(FindWearSafety.isWorn(report(), "11:22:33:44:55:66", 7, true, 2000))
        assertFalse(FindWearSafety.isWorn(report(session = 8), address, 7, true, 2000))
        assertFalse(FindWearSafety.isWorn(report(), "", 7, true, 2000))
    }
}
