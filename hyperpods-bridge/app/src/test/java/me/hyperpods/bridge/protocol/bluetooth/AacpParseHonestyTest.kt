package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261021-aacpparse1：AACP 报文解析里的「整包丢 / 假成功 / 状态丢」。
 */
class AacpParseHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val manager: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/protocol/bluetooth/AACPManager.kt"
        ).readText()

    /** 0x2E 帧的 type 只能从上一包继承：原来在正在构建的新列表里找，永远找不到。 */
    @Test
    fun connectedDevicesKeepTheTypeLearnedFromThePreviousPacket() {
        val previous = listOf(
            AACPManager.Companion.ConnectedDevice("AA:BB:CC:DD:EE:FF", 0, 0, "iPad")
        )
        val data = ByteArray(17)
        data[4] = AACPManager.Companion.Opcodes.CONNECTED_DEVICES
        data[8] = 1
        val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        mac.copyInto(data, 9)
        val devices = AacpParsers.parseConnectedDevices(data, previous)
        assertEquals(1, devices.size)
        assertEquals("iPad", devices[0].type)
    }

    @Test
    fun withoutAPreviousPacketTheTypeStaysUnknown() {
        val data = ByteArray(17)
        data[4] = AACPManager.Companion.Opcodes.CONNECTED_DEVICES
        data[8] = 1
        val devices = AacpParsers.parseConnectedDevices(data)
        assertEquals(1, devices.size)
        assertNull(devices[0].type)
    }

    /** 空字符串区是合法帧：原来 removeAt(0) 会抛异常，整个 INFORMATION 包被丢。 */
    @Test
    fun anEmptyInformationStringBlockIsGuarded() {
        assertTrue(
            "取首个空串前要先判空",
            manager.contains("if (strings.isNotEmpty()) strings.removeAt(0)")
        )
        assertFalse(manager.contains("strings.removeAt(0) // I'm too lazy"))
    }

    /** EQ 电平必须按无符号读并且范围校验：固件回 0xFF 时原来是 -1 → require 抛异常。 */
    @Test
    fun eqBandsAreReadUnsignedAndRangeChecked() {
        assertTrue(manager.contains("val low = data[4].toInt() and 0xFF"))
        assertTrue(manager.contains("if (low !in 0..100 || mid !in 0..100 || high !in 0..100)"))
    }

    /** 发送成功才落本地状态。 */
    @Test
    fun theEqWriteOnlyCachesAfterTheSendSucceeded() {
        assertTrue(manager.contains("val sent = sendPacket(packet)"))
        assertTrue(manager.contains("if (!sent) return false"))
    }

    /** 断开只清状态表，不清监听表（清了之后重连再也不回调）。 */
    @Test
    fun disconnectingKeepsTheRegisteredListeners() {
        val disconnected = manager.substringAfter("fun disconnected()").substringBefore("fun parseInformationPacket")
        assertFalse("监听表不许在这里清", disconnected.contains("controlCommandListeners.clear()"))
        assertTrue("状态表照旧清", disconnected.contains("controlCommandStatusList.clear()"))
    }
}