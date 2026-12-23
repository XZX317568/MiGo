package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ConnectedDevice
import org.junit.Assert.*
import org.junit.Test

class WearHandoffTest {
    private fun battery(rightFirst: Boolean): ByteArray {
        val left = byteArrayOf(4, 1, 68, 2, 1)
        val right = byteArrayOf(2, 1, 90, 2, 1)
        return byteArrayOf(4, 0, 4, 0, 4, 0, 3) +
            (if (rightFirst) right + left else left + right) + byteArrayOf(8, 1, 0, 4, 1)
    }

    private fun Fixture.order(rightFirst: Boolean) = coordinator.onWearBattery(battery(rightFirst), false)
    private fun Fixture.wire(primary: Int, secondary: Int) = coordinator.handleEarDetectionPacket(
        byteArrayOf(4, 0, 4, 0, 6, 0, primary.toByte(), secondary.toByte()))
    private fun Fixture.dual(rightFirst: Boolean = false) {
        order(rightFirst)
        wire(0, 0)
        run("ear-dwell")
        assertTrue(state.leftStablyWorn && state.rightStablyWorn)
        wear.clear()
    }
    private fun Fixture.peers(other: Boolean) {
        oldConnectedDevices = connectedDevices
        val ids = if (other) listOf(state.localMac, "AA:BB:CC:DD:EE:01") else listOf(state.localMac)
        connectedDevices = ids.map { ConnectedDevice(it, 0, 1, null) }
        coordinator.onConnectedDevicesReceived(connectedDevices)
    }

    @Test fun observedLeftRemovalAndMirroredRightKeepOneListenerAndOneRegistration() {
        for (rightFirst in listOf(false, true)) with(Fixture()) {
            dual(rightFirst)
            peers(true)
            val start = clock
            wire(1, 0)
            clock = start + 247
            peers(false)
            run("ear-pause")
            val plays = playCount
            clock = start + 1016
            wire(0, 1)
            assertTrue(state.wearReportLeft && state.wearReportRight)
            assertTrue(state.leftStablyWorn xor state.rightStablyWorn)
            clock = start + 1108
            order(!rightFirst)
            assertEquals(start + 1016, state.wearObservedAtMs)
            peers(false)
            wire(0, 1)
            clock = start + 2169
            peers(true)
            assertEquals(rightFirst, state.leftStablyWorn)
            assertEquals(!rightFirst, state.rightStablyWorn)
            assertEquals(rightFirst, state.wearReportLeft)
            assertEquals(!rightFirst, state.wearReportRight)
            assertFalse(wear.any { !it.worn || it.bothOut || it.inCase })
            assertEquals(1, pauseCount)
            assertEquals(plays, playCount)
            assertEquals(1, events.count { it.startsWith("tipi:") })
            assertEquals(1, events.count { it.startsWith("new:") })
            assertTrue(commands.isEmpty())
        }
    }

    @Test fun orderBeforeWearAndChargingArePhysicalNotPositional() = with(Fixture()) {
        dual()
        wire(1, 0)
        order(true)
        wire(0, 1)
        state.appBatteryReport = state.appBatteryReport.copy(left = AppBatterySnapshot.Slot(68, true))
        val charging = battery(true).apply { this[15] = 1 }
        coordinator.onWearBattery(charging, true)
        wire(0, 2)
        assertTrue(state.rightStablyWorn)
        assertFalse(state.leftStablyWorn)
        assertFalse(wear.any { it.bothOut || !it.worn })
        assertFalse(jobs.containsKey("HyperPods-wear-order"))
    }

    @Test fun lateBatteryWithoutAnotherWearReportDoesNotInventAResume() = with(Fixture()) {
        dual()
        wire(1, 0)
        run("ear-pause")
        val initialPlays = playCount
        clock += 760
        wire(0, 1)
        wire(0, 1)
        val observed = state.wearObservedAtMs
        clock += 4_500
        assertTrue(state.wearReportLeft && state.wearReportRight)
        assertTrue(state.rightStablyWorn && !state.leftStablyWorn)
        order(true)
        assertEquals(observed, state.wearObservedAtMs)
        assertTrue(state.wearReportRight && !state.wearReportLeft)
        assertTrue(state.rightStablyWorn && !state.leftStablyWorn)
        assertEquals(initialPlays, playCount)
        assertEquals(1, pauseCount)
        assertFalse(wear.any { it.bothOut || !it.worn })
    }

    @Test fun noBatteryKeepsOneListenerUntilUnambiguousWearArrives() = with(Fixture()) {
        dual()
        wire(1, 0)
        val initialPlays = playCount
        wire(0, 1)
        clock += 5_000
        wire(0, 1)
        assertTrue(state.wearReportLeft && state.wearReportRight)
        assertEquals(initialPlays, playCount)
        wire(0, 0)
        run("ear-dwell")
        assertTrue(state.leftStablyWorn && state.rightStablyWorn)
        order(true)
        assertTrue(state.leftStablyWorn && state.rightStablyWorn)
    }

    @Test fun unchangedOrderConfirmsARealSwap() = with(Fixture()) {
        dual()
        wire(1, 0)
        wire(0, 1)
        val before = cleared
        order(false)
        assertTrue(cleared > before)
        run("ear-dwell")
        assertTrue(state.leftStablyWorn && !state.rightStablyWorn)
        assertFalse(wear.any { it.bothOut })
    }

    @Test fun doubleRemovalAndSessionResetInvalidatePendingOrder() = with(Fixture()) {
        dual(true)
        wire(1, 0)
        wire(0, 1)
        wire(2, 2)
        assertTrue(wear.last().bothOut)
        coordinator.resetEarSessionWear()
        assertFalse(state.earStateInitialized)
        wire(0, 1)
        assertTrue(state.wearReportLeft && state.wearReportRight)
        order(false)
        assertTrue(state.wearReportLeft && !state.wearReportRight)
    }

    @Test fun firstBatteryAfterWearRemapsWithoutRenewingFindReport() = with(Fixture()) {
        wire(0, 1)
        val timestamp = state.wearObservedAtMs
        clock += 95
        order(true)
        run("ear-dwell")
        assertEquals(timestamp, state.wearObservedAtMs)
        assertTrue(state.rightStablyWorn && state.wearReportRight)
        assertFalse(state.leftStablyWorn || state.wearReportLeft)
    }

    @Test fun ambiguousOrTruncatedBatteryDoesNotGiveAnOrder() {
        assertEquals(true, WearSlots.rightFirst(battery(true)))
        assertEquals(false, WearSlots.rightFirst(battery(false)))
        assertNull(WearSlots.rightFirst(battery(false).copyOf(18)))
        assertNull(WearSlots.rightFirst(battery(true).apply { this[12] = 2 }))
        assertNull(WearSlots.rightFirst(battery(false).apply { this[10] = 4 }))
        assertNull(WearSlots.rightFirst(battery(true).apply { this[8] = 0 }))
        assertNull(WearSlots.rightFirst(battery(false).copyOf(12).apply { this[6] = 1 }))
    }
}
