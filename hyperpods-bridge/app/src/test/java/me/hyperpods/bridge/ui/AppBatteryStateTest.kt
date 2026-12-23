package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.protocol.data.Battery
import me.hyperpods.bridge.protocol.data.BatteryComponent
import me.hyperpods.bridge.protocol.data.BatteryStatus
import org.junit.Assert.*
import org.junit.Test

class AppBatteryStateTest {
    @Test fun freshPacketKeepsSeparateLevelsChargingAndUnknownSlots() {
        val report = AppBatterySnapshot.fromReport(5, 1, listOf(
            Battery(BatteryComponent.LEFT, 76, BatteryStatus.NOT_CHARGING),
            Battery(BatteryComponent.RIGHT, 100, BatteryStatus.CHARGING),
            Battery(BatteryComponent.CASE, 8, BatteryStatus.NOT_CHARGING)))
        assertEquals(76, report.left.level)
        assertFalse(report.left.charging)
        assertEquals(100, report.right.level)
        assertTrue(report.right.charging)
        assertEquals(8, report.case.level)
    }

    @Test fun disconnectedInvalidAndAbsentSlotsAreUnknownRatherThanZero() {
        val report = AppBatterySnapshot.fromReport(5, 2, listOf(
            Battery(BatteryComponent.LEFT, 93, BatteryStatus.DISCONNECTED),
            Battery(BatteryComponent.RIGHT, -1, BatteryStatus.CHARGING)))
        assertEquals(AppBatterySnapshot.Slot(), report.left)
        assertEquals(AppBatterySnapshot.Slot(), report.right)
        assertEquals(AppBatterySnapshot.Slot(), report.case)
    }

    @Test fun newPhysicalSessionCannotReuseAnOldChargingReport() {
        val old = AppBatterySnapshot(5, 3, left = AppBatterySnapshot.Slot(90, true))
        assertEquals(old, old.forSession(5))
        assertEquals(AppBatterySnapshot(6), old.forSession(6))
    }

    @Test fun initialRequestAndPhysicalSessionRejectDelayedMessages() {
        val state = AppBatteryState()
        val old = AppBatterySnapshot(5, 3, left = AppBatterySnapshot.Slot(90, true))
        state.beginRequest("first")
        assertFalse(state.accept(null, old))
        assertTrue(state.accept("first", old))
        state.beginRequest("reconnected")
        assertFalse(state.accept("first", old))
        assertFalse(state.accept(null, old))
        assertTrue(state.accept("reconnected", AppBatterySnapshot(6)))
        assertFalse(state.accept(null, old))
        assertEquals(-1, state.snapshot.left.level)
    }

    @Test fun repeatedRefreshCannotMoveTheBatteryReportBackwards() {
        val state = AppBatteryState()
        state.beginRequest("current")
        assertTrue(state.accept("current", AppBatterySnapshot(8, 4)))
        val latest = AppBatterySnapshot(8, 5, right = AppBatterySnapshot.Slot(100, true))
        assertTrue(state.accept(null, latest))
        assertFalse(state.accept(null, AppBatterySnapshot(8, 4)))
        assertEquals(latest, state.snapshot)
        state.clear()
        assertFalse(state.accept("current", latest))
    }

    @Test fun physicalReconnectCanBeDetectedWithoutAnAidlDisconnectCallback() {
        val state = AppBatteryState()
        state.beginRequest("before")
        assertTrue(state.accept("before", AppBatterySnapshot(5, 8, right = AppBatterySnapshot.Slot(100, true))))
        assertFalse(state.hasNewPhysicalSession(AppBatterySnapshot(4, 9)))
        assertFalse(state.hasNewPhysicalSession(AppBatterySnapshot(5, 9)))
        assertTrue(state.hasNewPhysicalSession(AppBatterySnapshot(7)))
        state.beginRequest("new-physical-session")
        assertEquals(-1, state.snapshot.right.level)
        assertFalse(state.accept("before", AppBatterySnapshot(5, 8)))
        assertTrue(state.accept("new-physical-session", AppBatterySnapshot(7)))
        assertFalse(state.accept(null, AppBatterySnapshot(5, 10)))
    }
}
