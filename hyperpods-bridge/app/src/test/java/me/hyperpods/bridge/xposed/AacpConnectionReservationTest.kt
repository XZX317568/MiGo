package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.protocol.DeviceSupportChannel
import org.junit.Assert.*
import org.junit.Test

class AacpConnectionReservationTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private fun registry() = DeviceSupportRegistry { it == "A3049" }
    private fun DeviceSupportRegistry.reserve(
        attempt: Long = 1, sequence: Long = 1, publisher: Long = 3, active: Boolean = true,
        target: String = address, model: String = "A3049", at: Long = 100,
        now: Long = at, leaseAt: Long = at
    ) = receiveConnection(target, model, attempt, active, publisher, sequence, at, now, leaseAt)

    @Test fun pendingConnectionProtectsOnlyTheVendorControlSocketWithoutAdmittingAnything() {
        val state = registry()
        assertTrue(state.reserve())
        val owns: (String?) -> Boolean = { state.ownsAacpChannel(it, 100) }
        assertTrue(blocksVendorAacpSocket("com.xiaomi.bluetooth", 3, 4097, address, owns))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 3, 4097, other, owns))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 3, 4097, null, owns))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 1, 4097, address, owns))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 3, 31, address, owns))
        assertFalse(blocksVendorAacpSocket("me.hyperpods.bridge.debug", 3, 4097, address, owns))
        assertNull(state.lease(100))
        assertNull(state.model(address))
        assertNull(state.remembered(address))
        assertFalse(state.isActive(address, 100))
        assertNull(state.activeAddress(100))
    }

    @Test fun reservationExpiresWithoutAProcessOrReceiverCallback() {
        val state = registry()
        assertTrue(state.reserve())
        val deadline = 100 + DeviceSupportChannel.CONNECTION_RESERVATION_MS
        assertTrue(state.isConnectionReserved(address.lowercase(), deadline - 1))
        assertFalse(state.isConnectionReserved(address, deadline))
        assertFalse(state.isConnectionReserved(address, 99))
    }

    @Test fun replayCannotExtendOrReviveTheAttempt() {
        val state = registry()
        assertTrue(state.reserve())
        assertTrue(state.reserve(sequence = 2, at = 10_000, leaseAt = 100))
        assertFalse(state.reserve(sequence = 3, at = 10_001, leaseAt = 10_001))
        assertFalse(state.reserve(sequence = 4, at = 32_100, leaseAt = 100))
        assertFalse(state.isConnectionReserved(address, 32_100))
        assertTrue(state.reserve(attempt = 2, sequence = 5, at = 32_100))
        assertTrue(state.isConnectionReserved(address, 32_100))
    }

    @Test fun oldOrWrongTargetReleaseCannotClearReplacement() {
        val state = registry()
        assertTrue(state.reserve())
        assertTrue(state.reserve(attempt = 2, sequence = 2, target = other))
        assertFalse(state.isConnectionReserved(address, 100))
        assertFalse(state.reserve(sequence = 3, active = false))
        assertFalse(state.reserve(attempt = 2, sequence = 4, active = false))
        assertTrue(state.isConnectionReserved(other, 100))
        assertTrue(state.reserve(attempt = 2, sequence = 5, target = other, active = false))
        assertFalse(state.isConnectionReserved(other, 100))
        assertFalse(state.reserve(attempt = 2, sequence = 6, target = other))
    }

    @Test fun supportAdmissionConsumesReservationAndKeepsItsOriginalContract() {
        val state = registry()
        assertTrue(state.reserve())
        assertTrue(state.ownsAacpChannel(address, 100))
        assertTrue(state.receive(address, "A3049", 7, false, false, 3, 2, 100, 100))
        assertTrue(state.isConnectionReserved(address, 100))
        assertTrue(state.ownsAacpChannel(address, 100))
        assertFalse(state.isActive(address, 100))
        assertTrue(state.receive(address, "A3049", 7, true, false, 3, 3, 100, 100))
        assertFalse(state.isConnectionReserved(address, 100))
        assertTrue(state.ownsAacpChannel(address, 100))
        assertTrue(state.isActive(address, 100))
        assertEquals(7L, state.lease(100)?.session)
        assertFalse(state.reserve(sequence = 4))
        assertTrue(state.isActive(address, 100))
    }

    @Test fun invalidationRetiresOnlyItsOwnReservation() {
        val state = registry()
        assertTrue(state.reserve())
        assertTrue(state.receive(other, "", 7, false, true, 3, 2, 100, 100))
        assertTrue(state.isConnectionReserved(address, 100))
        assertTrue(state.receive(address, "", 7, false, true, 3, 3, 100, 100))
        assertFalse(state.isConnectionReserved(address, 100))
        assertFalse(state.reserve(sequence = 4))
        assertNull(state.model(address))
    }

    @Test fun supportAndReservationSharePublisherAndSequenceOrdering() {
        val state = registry()
        assertTrue(state.receive(address, "A3049", 7, true, false, 3, 10, 100, 100))
        assertFalse(state.reserve(sequence = 9))
        assertTrue(state.reserve(publisher = 4, target = other))
        assertFalse(state.isActive(address, 100))
        assertTrue(state.isConnectionReserved(other, 100))
        assertFalse(state.reserve(publisher = 3, sequence = 100, attempt = 100, active = false))
        assertFalse(state.receive(address, "A3049", 8, true, false, 3, 101, 100, 100))
        assertTrue(state.isConnectionReserved(other, 100))
        assertTrue(state.receive(address, "A3049", 1, false, false, 5, 1, 100, 100))
        assertFalse(state.isConnectionReserved(other, 100))
    }

    @Test fun malformedFutureExpiredAndUnsupportedMessagesCannotProtectASocket() {
        val state = registry()
        for (target in listOf("", "unknown", "00:00:00:00:00:00", "AA:BB:CC:DD:EE"))
            assertFalse(state.reserve(target = target))
        for (model in listOf("", "A2096", "Beats", "unknown"))
            assertFalse(state.reserve(model = model))
        assertFalse(state.reserve(attempt = -1))
        assertFalse(state.reserve(publisher = -1))
        assertFalse(state.reserve(sequence = -1))
        assertFalse(state.reserve(at = 101, now = 100))
        assertFalse(state.reserve(leaseAt = 101))
        assertFalse(state.reserve(now = 32_100))
        assertFalse(state.isConnectionReserved(address, 100))
    }
}
