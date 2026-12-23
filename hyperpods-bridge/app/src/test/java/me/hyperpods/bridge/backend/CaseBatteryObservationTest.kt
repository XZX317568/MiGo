package me.hyperpods.bridge.backend

import me.hyperpods.bridge.protocol.data.BatteryStatus
import org.junit.Assert.*
import org.junit.Test

class CaseBatteryObservationTest {
    private fun packet(component: Int = 8, level: Int = 20, status: Int = 2): ByteArray =
        byteArrayOf(4, 0, 4, 0, 4, 0, 3, 4, 0, 80, 2, 0, 2, 0, 90, 2, 0,
            component.toByte(), 0, level.toByte(), status.toByte(), 0)

    private fun observe(bytes: ByteArray, address: String = "aa:bb:cc:dd:ee:ff") =
        CaseBatteryObservation.fromPacket(address, 7, 9, 1_000, bytes)

    @Test fun capturesImmutableIdentityAndRawStatus() {
        val bytes = packet(status = BatteryStatus.OPTIMIZED_CHARGING)
        val report = requireNotNull(observe(bytes))
        bytes.fill(0)
        assertEquals("AA:BB:CC:DD:EE:FF", report.deviceAddress)
        assertEquals(7L, report.sessionId)
        assertEquals(9L, report.sequence)
        assertEquals(1_000L, report.receivedAtElapsedMs)
        assertEquals(20, report.level)
        assertEquals(BatteryStatus.OPTIMIZED_CHARGING, report.status)
    }

    @Test fun missingCaseDoesNotInferItFromTheThirdSlot() {
        assertNull(observe(packet(component = 99)))
    }

    @Test fun allUnknownComponentsDoNotBecomeACase() {
        val bytes = packet(component = 99).apply { this[7] = 99; this[12] = 99 }
        assertNull(observe(bytes))
    }

    @Test fun caseIsLocatedByExplicitComponentNotPosition() {
        val bytes = packet(component = 4).apply { this[7] = 8; this[9] = 0 }
        assertEquals(0, requireNotNull(observe(bytes)).level)
    }

    @Test fun keepsInvalidLevelAndUnknownStatusForThePolicyToReject() {
        assertEquals(255, requireNotNull(observe(packet(level = 255))).level)
        assertEquals(255, requireNotNull(observe(packet(status = 255))).status)
    }

    @Test fun requiresFreshWireFormatAndAddress() {
        assertNull(observe(packet().copyOf(18)))
        assertNull(observe(packet().copyOf(24)))
        assertNull(observe(packet().apply { this[4] = 9 }))
        assertNull(observe(packet(), " "))
    }
}
