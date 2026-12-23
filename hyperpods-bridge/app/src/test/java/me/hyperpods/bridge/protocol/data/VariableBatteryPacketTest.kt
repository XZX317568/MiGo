package me.hyperpods.bridge.protocol.data

import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.backend.CaseBatteryObservation
import org.junit.Assert.*
import org.junit.Test

class VariableBatteryPacketTest {
    private fun packet(vararg ids: Int) = (byteArrayOf(4, 0, 4, 0, 4, 0, ids.size.toByte()) +
        ids.flatMap { listOf(it.toByte(), 1, 75, 2, 1) }.toByteArray())

    @Test fun oneTwoAndThreeComponentsUseTheirIdentityAndClearAbsentSlots() {
        val parser = AirPodsNotifications.BatteryNotification()
        for (ids in listOf(intArrayOf(4, 2, 8), intArrayOf(2, 4), intArrayOf(2))) {
            assertTrue(parser.setBattery(packet(*ids)))
            val report = AppBatterySnapshot.fromReport(1, 1, parser.getBattery())
            assertEquals(if (4 in ids) 75 else -1, report.left.level)
            assertEquals(75, report.right.level)
            assertEquals(if (8 in ids) 75 else -1, report.case.level)
        }
    }

    @Test fun onlyConfirmedOverEarModelsConvertASingleNonCaseComponentToHeadsetBattery() {
        val parser = AirPodsNotifications.BatteryNotification()
        assertTrue(parser.setBattery(packet(1), singleUnit = true))
        val report = AppBatterySnapshot.fromReport(1, 1, parser.getBattery())
        assertEquals(75, report.left.level)
        assertEquals(-1, report.right.level)
        assertEquals(-1, report.case.level)
        assertTrue(parser.setBattery(packet(8), singleUnit = true))
        assertEquals(-1, parser.getBattery()[0].level)
        assertEquals(75, parser.getBattery()[2].level)
    }

    @Test fun malformedCountHeaderAndTruncationNeverRefreshCachedData() {
        val parser = AirPodsNotifications.BatteryNotification()
        assertTrue(parser.setBattery(packet(4, 2, 8)))
        val before = parser.getBattery()
        for (bad in listOf(packet(4).dropLast(1).toByteArray(), packet(4) + 0.toByte(),
            packet(4).also { it[6] = 3 }, packet(4).also { it[0] = 0 }, packet())) {
            assertFalse(parser.setBattery(bad))
            assertEquals(before, parser.getBattery())
        }
    }

    @Test fun caseObservationUsesTheSameVariableLayoutWithoutInventingAMaxCase() {
        fun read(vararg ids: Int) = CaseBatteryObservation.fromPacket("00:11:22:33:44:55", 1, 1, 1, packet(*ids))
        assertNull(read(1))
        assertEquals(75, read(8)!!.level)
        assertEquals(75, read(2, 8)!!.level)
        assertNull(read(8, 8))
    }
}
