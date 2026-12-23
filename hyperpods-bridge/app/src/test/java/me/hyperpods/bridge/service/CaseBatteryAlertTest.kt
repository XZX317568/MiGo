package me.hyperpods.bridge.service

import me.hyperpods.bridge.backend.CaseBatteryObservation
import me.hyperpods.bridge.protocol.data.BatteryStatus
import org.junit.Assert.*
import org.junit.Test

class CaseBatteryAlertTest {
    private class Harness(val cycles: MutableMap<String, Boolean> = mutableMapOf()) {
        val posts = mutableListOf<String>()
        var cancels = 0
        var mayNotify = true
        var mayPersist = true
        var sequence = 0L
        val alert = CaseBatteryAlert(
            { cycles[it] == true },
            { address, notified -> if (mayPersist) { cycles[address] = notified; true } else false },
            { if (mayNotify) { posts += it; true } else false },
            { cancels++ }
        )
        fun report(level: Int = 20, status: Int = BatteryStatus.NOT_CHARGING,
                   address: String = A, session: Long = 1, at: Long = 1_000) =
            CaseBatteryObservation(address, session, ++sequence, at, level, status)
        fun receive(level: Int = 20, status: Int = BatteryStatus.NOT_CHARGING,
                    address: String = A, session: Long = 1, enabled: Boolean = true) =
            alert.onObservation(report(level, status, address, session), enabled, 1_000)
    }

    @Test fun exactThresholdsIncludeZeroButNotTwentyOneOrAbove() {
        for (level in listOf(0, 20, 21, 25, 26)) {
            val h = Harness()
            h.receive(level)
            assertEquals("level=$level", if (level <= 20) 1 else 0, h.posts.size)
        }
    }

    @Test fun chargingOptimizedDisconnectedAndUnknownDoNotAlert() {
        for (status in listOf(1, 4, 5, 0, 3, 255)) {
            val h = Harness()
            h.receive(0, status)
            assertTrue("status=$status", h.posts.isEmpty())
        }
    }

    @Test fun invalidLevelsDoNotAlertOrRearm() {
        for (level in listOf(-1, 101, 255)) {
            val h = Harness()
            h.receive(level)
            assertTrue(h.posts.isEmpty())
            h.receive()
            h.receive(level)
            h.receive()
            assertEquals(1, h.posts.size)
        }
    }

    @Test fun repeatedLowReportsIncludingDifferentProbeSessionsAlertOnlyOnce() {
        val h = Harness()
        h.receive()
        h.receive(19)
        h.receive(0, session = 2)
        assertEquals(listOf(A), h.posts)
    }

    @Test fun dismissalAndRestartRetainTheLowCycle() {
        val cycles = mutableMapOf<String, Boolean>()
        Harness(cycles).receive()
        val restarted = Harness(cycles)
        restarted.receive(10)
        assertTrue(restarted.posts.isEmpty())
    }

    @Test fun twentyFiveDoesNotRearmAndTwentySixDoesEvenWhileCharging() {
        for (recoveryStatus in listOf(1, 2, 5)) {
            val h = Harness()
            h.receive()
            h.receive(25)
            h.receive(20)
            assertEquals(1, h.posts.size)
            h.receive(26, recoveryStatus)
            h.receive(20)
            assertEquals("status=$recoveryStatus", 2, h.posts.size)
        }
    }

    @Test fun unknownOrDisconnectedStatusCannotRearm() {
        for (status in listOf(0, 4, 255)) {
            val h = Harness()
            h.receive()
            h.receive(90, status)
            h.receive()
            assertEquals(1, h.posts.size)
        }
    }

    @Test fun chargingCancelsWithoutRearming() {
        for (status in listOf(1, 5)) {
            val h = Harness()
            h.receive()
            h.receive(20, status)
            assertEquals(1, h.cancels)
            h.receive(10)
            assertEquals(1, h.posts.size)
            assertTrue(h.cycles[A] == true)
        }
    }

    @Test fun knownChargingWithUnknownLevelStillCancelsWithoutRearming() {
        for (status in listOf(1, 5)) for (level in listOf(-1, 101, 255)) {
            val h = Harness()
            h.receive()
            h.receive(level, status)
            assertEquals("level=$level status=$status", 1, h.cancels)
            assertTrue(h.cycles[A] == true)
            h.receive(10)
            assertEquals(1, h.posts.size)
        }
    }

    @Test fun disablingAndReenablingDoNotRepeatTheCycle() {
        val h = Harness()
        h.receive()
        h.alert.onDisabled()
        h.receive(15, enabled = false)
        h.receive(15, enabled = true)
        assertEquals(1, h.posts.size)
        assertEquals(1, h.cancels)
    }

    @Test fun disabledObservationCanRearmButCannotNotify() {
        val h = Harness()
        h.receive(enabled = false)
        assertTrue(h.posts.isEmpty())
        h.receive()
        h.receive(26, enabled = false)
        h.receive()
        assertEquals(2, h.posts.size)
    }

    @Test fun physicalDisconnectOnlyCancelsTheMatchingAddress() {
        val h = Harness()
        h.receive()
        h.alert.onDisconnected(B, 1_000)
        assertEquals(0, h.cancels)
        h.alert.onDisconnected(A.lowercase(), 1_000)
        assertEquals(1, h.cancels)
        h.receive(session = 2)
        assertEquals(1, h.posts.size)
    }

    @Test fun eachDeviceHasItsOwnCycleAndRecovery() {
        val h = Harness()
        h.receive(address = A)
        h.receive(address = B)
        h.receive(80, address = A)
        assertEquals(0, h.cancels)
        h.receive(10, address = B)
        h.receive(10, address = A)
        assertEquals(listOf(A, B, A), h.posts)
    }

    @Test fun duplicateAndOutOfOrderReportsAreConsumedOnlyOnce() {
        val h = Harness()
        val low = h.report()
        h.alert.onObservation(low, true, 1_000)
        h.receive(80)
        h.alert.onObservation(low, true, 1_000)
        assertEquals(1, h.posts.size)
        h.receive()
        assertEquals(2, h.posts.size)
    }

    @Test fun olderSessionReportsCannotRearmANewerCycle() {
        val h = Harness()
        h.receive(session = 2)
        h.receive(80, session = 1)
        h.receive(session = 2)
        assertEquals(1, h.posts.size)
    }

    @Test fun aQueuedReportCannotRecreateTheReminderAfterPhysicalDisconnect() {
        val h = Harness()
        val beforeDisconnect = h.report()
        h.alert.onDisconnected(A, 1_001)
        h.alert.onObservation(beforeDisconnect, true, 1_002)
        assertTrue(h.posts.isEmpty())
        val reconnected = h.report(session = 2, at = 1_003)
        h.alert.onObservation(reconnected, true, 1_004)
        assertEquals(1, h.posts.size)
    }

    @Test fun missingOrExpiredReportsAndFutureClockDoNotAlert() {
        for (now in listOf(999L, 6_001L)) {
            val h = Harness()
            h.alert.onObservation(null, true, now)
            h.alert.onObservation(h.report(), true, now)
            assertTrue("now=$now", h.posts.isEmpty())
        }
        val boundary = Harness()
        boundary.alert.onObservation(boundary.report(), true, 6_000)
        assertEquals(1, boundary.posts.size)
    }

    @Test fun staleRecoveryDoesNotRearm() {
        val h = Harness()
        h.receive()
        h.alert.onObservation(h.report(80), true, 6_001)
        h.receive()
        assertEquals(1, h.posts.size)
    }

    @Test fun permissionOrChannelFailureDoesNotMarkAsNotified() {
        val h = Harness()
        h.mayNotify = false
        h.receive()
        assertTrue(h.cycles.isEmpty())
        h.mayNotify = true
        h.receive(18)
        assertEquals(1, h.posts.size)
        assertTrue(h.cycles[A] == true)
    }

    @Test fun theSamePacketIsNotReplayedAfterPermissionOrSettingChanges() {
        val h = Harness()
        val report = h.report()
        h.alert.onObservation(report, false, 1_000)
        h.alert.onObservation(report, true, 1_000)
        assertTrue(h.posts.isEmpty())
        h.receive()
        assertEquals(1, h.posts.size)
    }

    @Test fun persistenceFailureWithdrawsTheUnrecordedReminder() {
        val h = Harness()
        h.mayPersist = false
        h.receive()
        assertEquals(1, h.cancels)
        assertTrue(h.cycles.isEmpty())
        h.mayPersist = true
        h.receive()
        assertTrue(h.cycles[A] == true)
    }

    companion object {
        private const val A = "AA:BB:CC:DD:EE:FF"
        private const val B = "11:22:33:44:55:66"
    }
}
