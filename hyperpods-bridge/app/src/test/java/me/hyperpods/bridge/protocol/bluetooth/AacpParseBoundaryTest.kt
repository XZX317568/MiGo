package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * AACP 报文边界的**行为**测试（W2 缺陷台账 CONC-03）。
 *
 * 修的是什么：两个解析方法的长度判据按「最小可用长度」写、读取位置按「完整包」写 ——
 *  - parseConnectedDevicesResponse 曾是 if (data.size < 8) 却读 data[8]      -> 8 字节包必抛 AIOOBE
 *  - parseAudioSourceResponse     曾是 if (data.size < 9) 却读 6..11 / data[12] -> 9..12 字节包必抛 AIOOBE
 * 现在都按实际读取上界判定（>=9 / >=13），短包统一得到 IllegalArgumentException，由上层丢弃并记日志。
 *
 * 为什么测 [AacpParsers] 而不是 AACPManager 的同名方法：那两个方法第一行就是 Log.d，而本工程没开
 * testOptions.unitTests.returnDefaultValues，JVM 单测里调用 android.util.Log 会抛 "not mocked"。
 * AACPManager 的同名方法只保留原来的日志行、随后单表达式委托到这里，所以本文件测的正是它真正执行的
 * 解析逻辑（defects/verify.md 第 2 节的「最小可测化」做法）。
 */
class AacpParseBoundaryTest {

    /** 造一个指定长度、指定 opcode 的包：AACP 头的第 5 字节（index 4）是 opcode。 */
    private fun packet(size: Int, opcode: Byte): ByteArray = ByteArray(size).also {
        require(size > 4) { "packet must have room for the opcode" }
        it[4] = opcode
    }

    /**
     * 断言抛出 IllegalArgumentException，并在错误类型不符时把真实类型写进断言消息 ——
     * 这样「短包抛 AIOOBE」这个原缺陷会明确失败，而不是被泛泛的 catch 吞掉。
     */
    private fun assertIllegalArgument(block: () -> Unit): IllegalArgumentException {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            return e
        } catch (t: Throwable) {
            throw AssertionError(
                "expected IllegalArgumentException but got ${t.javaClass.name}: ${t.message}"
            )
        }
        throw AssertionError("expected IllegalArgumentException but nothing was thrown")
    }

    // ---- AUDIO_SOURCE (0x0E)：读取上界是 13，9..12 字节以前会 AIOOBE ----

    @Test
    fun audioSourceMinSizeIsTheRealReadBound() {
        assertEquals(13, AacpParsers.AUDIO_SOURCE_MIN_SIZE)
    }

    @Test
    fun audioSourceShortPacketsThrowIllegalArgumentInsteadOfAioobe() {
        for (size in 9..12) {
            val e = assertIllegalArgument {
                AacpParsers.parseAudioSource(packet(size, AACPManager.Companion.Opcodes.AUDIO_SOURCE))
            }
            assertTrue(
                "size=$size should say the array is too short, was: ${e.message}",
                e.message.orEmpty().contains("too short")
            )
        }
    }

    @Test
    fun audioSourceEightBytePacketStillRejected() {
        assertIllegalArgument {
            AacpParsers.parseAudioSource(packet(8, AACPManager.Companion.Opcodes.AUDIO_SOURCE))
        }
    }

    @Test
    fun audioSourceWrongOpcodeStillRejected() {
        assertIllegalArgument {
            AacpParsers.parseAudioSource(packet(13, 0x7F.toByte()))
        }
    }

    @Test
    fun audioSourceMinimalValidPacketStillParses() {
        val data = packet(13, AACPManager.Companion.Opcodes.AUDIO_SOURCE)
        for (i in 0..5) data[6 + i] = (i + 1).toByte() // mac 在 6..11，解析时整体反转
        data[12] = 0x02.toByte() // AudioSourceType.MEDIA

        val (mac, type) = AacpParsers.parseAudioSource(data)

        assertEquals("06:05:04:03:02:01", mac)
        assertEquals(AACPManager.Companion.AudioSourceType.MEDIA, type)
    }

    // ---- CONNECTED_DEVICES (0x2E)：读取上界是 9，8 字节以前会 AIOOBE ----

    @Test
    fun connectedDevicesMinSizeIsTheRealReadBound() {
        assertEquals(9, AacpParsers.CONNECTED_DEVICES_MIN_SIZE)
    }

    @Test
    fun connectedDevicesEightBytePacketThrowsIllegalArgumentInsteadOfAioobe() {
        val e = assertIllegalArgument {
            AacpParsers.parseConnectedDevices(
                packet(8, AACPManager.Companion.Opcodes.CONNECTED_DEVICES)
            )
        }
        assertTrue(e.message.orEmpty().contains("too short"))
    }

    @Test
    fun connectedDevicesShorterPacketsStillRejected() {
        for (size in 5..8) {
            assertIllegalArgument {
                AacpParsers.parseConnectedDevices(
                    packet(size, AACPManager.Companion.Opcodes.CONNECTED_DEVICES)
                )
            }
        }
    }

    @Test
    fun connectedDevicesWrongOpcodeStillRejected() {
        assertIllegalArgument {
            AacpParsers.parseConnectedDevices(packet(9, 0x7F.toByte()))
        }
    }

    @Test
    fun connectedDevicesMinimalValidPacketStillParsesToEmptyList() {
        val data = packet(9, AACPManager.Companion.Opcodes.CONNECTED_DEVICES)
        data[8] = 0.toByte() // 零台对端

        assertTrue(AacpParsers.parseConnectedDevices(data).isEmpty())
    }

    @Test
    fun connectedDevicesNormalPacketStillParses() {
        val data = packet(9 + 16, AACPManager.Companion.Opcodes.CONNECTED_DEVICES)
        data[8] = 2.toByte()
        // 第 1 台：mac 解析时**不**反转；info1 / info2 跟在 mac 后面
        byteArrayOf(
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        ).copyInto(data, 9)
        data[15] = 0x11.toByte()
        data[16] = 0x22.toByte()
        // 第 2 台
        byteArrayOf(1, 2, 3, 4, 5, 6).copyInto(data, 17)
        data[23] = 0x33.toByte()
        data[24] = 0x44.toByte()

        val devices = AacpParsers.parseConnectedDevices(data)

        assertEquals(2, devices.size)
        assertEquals("AA:BB:CC:DD:EE:FF", devices[0].mac)
        assertEquals(0x11.toByte(), devices[0].info1)
        assertEquals(0x22.toByte(), devices[0].info2)
        assertEquals("01:02:03:04:05:06", devices[1].mac)
        assertEquals(0x33.toByte(), devices[1].info1)
        assertEquals(0x44.toByte(), devices[1].info2)
    }

    @Test
    fun connectedDevicesTruncatedCountRejectsTheWholeReport() {
        val data = packet(9 + 8, AACPManager.Companion.Opcodes.CONNECTED_DEVICES)
        data[8] = 2.toByte() // 声明 2 台，实际只够 1 台
        byteArrayOf(1, 2, 3, 4, 5, 6).copyInto(data, 9)
        var truncated = 0

        assertThrows(IllegalArgumentException::class.java) {
            AacpParsers.parseConnectedDevices(data) { truncated++ }
        }
        assertEquals(1, truncated)
    }

    @Test fun connectedDevicesCountIsUnsigned() {
        val data = packet(9, AACPManager.Companion.Opcodes.CONNECTED_DEVICES)
        data[8] = 0xff.toByte()
        assertThrows(IllegalArgumentException::class.java) { AacpParsers.parseConnectedDevices(data) }
    }

    // ---- PROXIMITY_KEYS_RSP (0x31)：读取上界至少 7，且每个 entry 头部 4 字节与长度均按无符号检查 ----

    @Test
    fun proximityKeysShortPacketsThrowIllegalArgumentInsteadOfAioobe() {
        for (size in 5..6) {
            assertIllegalArgument {
                AacpParsers.parseProximityKeys(packet(size, AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP))
            }
        }
    }

    @Test
    fun proximityKeysTruncatedEntryHeaderOrPayloadThrowsIllegalArgument() {
        // keyCount = 1, but only 2 bytes after count (need 4-byte entry header)
        val truncHeader = packet(9, AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP)
        truncHeader[6] = 1
        assertIllegalArgument { AacpParsers.parseProximityKeys(truncHeader) }

        // keyCount = 1, entry header present (keyLength = 16), but only 4 bytes of payload
        val truncBody = packet(7 + 4 + 4, AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP)
        truncBody[6] = 1
        truncBody[7] = AACPManager.Companion.ProximityKeyType.IRK.value
        truncBody[9] = 16
        assertIllegalArgument { AacpParsers.parseProximityKeys(truncBody) }
    }

    @Test
    fun proximityKeysCountAndLengthAreUnsigned() {
        // keyCount = 0x80 (-128 signed) must not silently return empty map
        val highCount = packet(7, AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP)
        highCount[6] = 0x80.toByte()
        assertIllegalArgument { AacpParsers.parseProximityKeys(highCount) }

        // keyLength = 0x80 (-128 signed) must not throw NegativeArraySizeException
        val highLen = packet(7 + 4 + 16, AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP)
        highLen[6] = 1
        highLen[7] = AACPManager.Companion.ProximityKeyType.IRK.value
        highLen[9] = 0x80.toByte()
        assertIllegalArgument { AacpParsers.parseProximityKeys(highLen) }
    }

    @Test
    fun proximityKeysValidPacketParses() {
        val data = packet(7 + 4 + 16, AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP)
        data[6] = 1
        data[7] = AACPManager.Companion.ProximityKeyType.IRK.value
        data[9] = 16
        for (i in 0 until 16) data[11 + i] = (i + 1).toByte()

        val parsed = AacpParsers.parseProximityKeys(data)
        assertEquals(1, parsed.size)
        val irk = parsed[AACPManager.Companion.ProximityKeyType.IRK]!!
        assertEquals(16, irk.size)
        assertEquals(1.toByte(), irk[0])
        assertEquals(16.toByte(), irk[15])
    }
}
