package me.hyperpods.bridge.protocol.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 20261021-battparse1：电量字节解码、尺寸不符、ANC 名与状态符号。 */
class BatteryPacketHonestyTest {

    private fun packet(levelLeft: Int, statusLeft: Int, levelRight: Int, levelCase: Int): ByteArray {
        val d = ByteArray(22)
        byteArrayOf(4, 0, 4, 0, 4, 0, 3).copyInto(d)
        d[7] = 4; d[9] = levelLeft.toByte(); d[10] = statusLeft.toByte()
        d[12] = 2; d[14] = levelRight.toByte(); d[15] = 2
        d[17] = 8; d[19] = levelCase.toByte(); d[20] = 2
        return d
    }

    /** 0xFF = 未知（-1），不能被上层弄成 0%。 */
    @Test
    fun anUnknownLevelStaysUnknown() {
        val n = AirPodsNotifications.BatteryNotification()
        assertTrue(n.setBattery(packet(0xFF, 2, 0xFF, 0xFF)))
        val all = n.getBattery()
        assertEquals(-1, all[0].level)
        assertEquals(-1, all[1].level)
        assertEquals(-1, all[2].level)
    }

    /** 正常值原样透出（不因 and 0xFF 变成别的数）。 */
    @Test
    fun normalLevelsSurviveTheUnsignedRead() {
        val n = AirPodsNotifications.BatteryNotification()
        assertTrue(n.setBattery(packet(88, 2, 87, 20)))
        val all = n.getBattery()
        assertEquals(88, all[0].level)
        assertEquals(87, all[1].level)
        assertEquals(20, all[2].level)
    }

    @Test
    fun allUnsignedByteValuesRespectTheBatteryRange() {
        val parser = AirPodsNotifications.BatteryNotification()
        for (raw in 0..255) {
            assertTrue(parser.setBattery(packet(raw, 2, raw, raw)))
            val expected = if (raw <= 100) raw else -1
            parser.getBattery().forEach { assertEquals("raw=$raw", expected, it.level) }
        }
    }

    /** 尺寸不符要返回 false，让调用方跳过发布（否则旧电量被反复当新值确认）。 */
    @Test
    fun aWrongSizedPacketIsRejected() {
        val n = AirPodsNotifications.BatteryNotification()
        assertFalse(n.setBattery(ByteArray(18)))
        assertFalse(n.setBattery(ByteArray(24)))
    }
}
