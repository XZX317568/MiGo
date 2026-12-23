package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OpeningEarReportTest {
    private val token = DeviceSupportChannel.ConnectionReservationToken("AA:BB:CC:DD:EE:FF", 51L, 7L)
    private fun slot(id: Int, level: Int, status: Int = 2) =
        byteArrayOf(id.toByte(), 1, level.toByte(), status.toByte(), 0)
    private val left = slot(4, 37)
    private val right = slot(2, 89, 1)
    private val case = slot(8, 61)

    private fun packet(vararg slots: ByteArray) = slots.fold(
        byteArrayOf(4, 0, 4, 0, 4, 0, slots.size.toByte())
    ) { bytes, component -> bytes + component }

    private fun parse(bytes: ByteArray) = OpeningEarReport.fromPacket(bytes, token, 1234L)

    @Test fun exactZeroAndHundredPreserveReservationAndReceiptTime() {
        assertEquals(OpeningEarReport.Reading(token.address, 51L, 7L, 1234L, 0, 100),
            parse(packet(slot(4, 0), slot(2, 100, 5))))
        assertEquals(0, parse(packet(left, slot(2, 0, 1)))?.right)
    }

    @Test fun orderAndOptionalCaseDoNotChangeEarIdentity() {
        val expected = OpeningEarReport.Reading(token.address, 51L, 7L, 1234L, 37, 89)
        assertEquals(expected, parse(packet(right, left)))
        assertEquals(expected, parse(packet(right, case, left)))
        assertEquals(expected, parse(packet(case, left, right)))
    }

    @Test fun noJoiningPartialReportsOrUsingLastGoodValues() {
        assertNotNull(parse(packet(left, right)))
        assertNull(parse(packet(left)))
        assertNull(parse(packet(right, case)))
        assertNull(parse(packet(case, left)))
        assertNull(parse(packet(case)))
    }

    @Test fun duplicateAndUnknownComponentsAreAmbiguous() {
        assertNull(parse(packet(left, right, left)))
        assertNull(parse(packet(right, slot(2, 0), left)))
        assertNull(parse(packet(left, right, case, case)))
        assertNull(parse(packet(left, slot(1, 12))))
        assertNull(parse(packet(left, right, slot(0xff, 12))))
    }

    @Test fun unknownLevelsAndDisconnectedOrInvalidStatusesOnEitherEarFailClosed() {
        for (level in listOf(101, 128, 255)) {
            assertNull(parse(packet(slot(4, level), right)))
            assertNull(parse(packet(left, slot(2, level))))
        }
        for (status in listOf(0, 3, 4, 6, 255)) {
            assertNull(parse(packet(right, slot(4, 0, status))))
            assertNull(parse(packet(slot(2, 73, status), left)))
        }
    }

    @Test fun invalidHeaderOpcodeCountAndLengthAreRejected() {
        val valid = packet(left, right)
        assertNull(parse(byteArrayOf()))
        assertNull(parse(packet()))
        assertNull(parse(valid.copyOf(valid.size - 1)))
        assertNull(parse(valid + byteArrayOf(0)))
        for (index in 0..6) assertNull(parse(valid.copyOf().also { it[index] = 9 }))
    }

    @Test fun missingReservationFieldsOrReceiptTimeAreRejected() {
        val bytes = packet(left, right)
        assertNull(OpeningEarReport.fromPacket(bytes, token.copy(address = "00:00:00:00:00:00"), 1L))
        assertNull(OpeningEarReport.fromPacket(bytes, token.copy(publisher = 0L), 1L))
        assertNull(OpeningEarReport.fromPacket(bytes, token.copy(attempt = -1L), 1L))
        assertNull(OpeningEarReport.fromPacket(bytes, token, 0L))
    }
}
