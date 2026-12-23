package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示声音量 / 充电盒提示音量的纯逻辑回归(普通 JUnit,无 Robolectric)。
 *
 * 背景(2026-10-12):无障碍页的「提示声音量」原本接到 setInCaseToneVolume,而那个方法同时发
 * 0x40 + 0x1F 并用 `||` 判成功 —— 两种设置互相污染,失败也被记成成功。[ToneVolumeWriter] 把
 * 「发哪个 opcode」与「什么时候才落盘」分开,这里钉死三件事:
 *   1. 各发各的 opcode(提示声 0x1F / 盒 0x40),互不夹带;
 *   2. 断连拒发、失败不落盘 —— 只有成功才保存;
 *   3. 值一律夹到 0..100。
 */
class ToneVolumeWriterTest {

    private class Recorder {
        val sent = ArrayList<Pair<Int, Int>>()
        val saved = ArrayList<Pair<String, Int>>()
        var result = true
        var throwOnSend = false

        fun writer() = ToneVolumeWriter(
            save = { k, v -> saved += k to v },
            send = { cmd, v ->
                sent += cmd to v
                if (throwOnSend) throw RuntimeException("boom")
                result
            }
        )
    }

    @Test
    fun `tone volume writes only the 0x1F chime command`() {
        val r = Recorder()
        val code = r.writer().write("tone_volume", ToneVolumeChannels.TONE_CMD, 60, connected = true)
        assertEquals(AirPodsResult.OK, code)
        assertEquals(listOf(ToneVolumeChannels.TONE_CMD to 60), r.sent)
        assertEquals(0x1F, ToneVolumeChannels.TONE_CMD)
        assertTrue(r.sent.none { it.first == ToneVolumeChannels.CASE_CMD })
    }

    @Test
    fun `case volume writes only the 0x40 command and never 0x1F`() {
        val r = Recorder()
        val code = r.writer().write("in_case_tone_volume", ToneVolumeChannels.CASE_CMD, 40, connected = true)
        assertEquals(AirPodsResult.OK, code)
        assertEquals(listOf(ToneVolumeChannels.CASE_CMD to 40), r.sent)
        assertEquals(0x40, ToneVolumeChannels.CASE_CMD)
        assertTrue("the case channel must not smuggle 0x1F", r.sent.none { it.first == ToneVolumeChannels.TONE_CMD })
    }

    @Test
    fun `disconnected never sends and never saves`() {
        val r = Recorder()
        val code = r.writer().write("tone_volume", ToneVolumeChannels.TONE_CMD, 60, connected = false)
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, code)
        assertTrue(r.sent.isEmpty())
        assertTrue(r.saved.isEmpty())
    }

    @Test
    fun `failed send does not save`() {
        val r = Recorder().apply { result = false }
        val code = r.writer().write("tone_volume", ToneVolumeChannels.TONE_CMD, 60, connected = true)
        assertEquals(AirPodsResult.ERR_PROTOCOL, code)
        assertEquals(1, r.sent.size)
        assertTrue("a failed write is not a saved setting", r.saved.isEmpty())
    }

    @Test
    fun `throwing send does not save and reports protocol error`() {
        val r = Recorder().apply { throwOnSend = true }
        val code = r.writer().write("tone_volume", ToneVolumeChannels.TONE_CMD, 60, connected = true)
        assertEquals(AirPodsResult.ERR_PROTOCOL, code)
        assertTrue(r.saved.isEmpty())
    }

    @Test
    fun `value is clamped into 0 to 100 before sending and saving`() {
        val hi = Recorder()
        assertEquals(AirPodsResult.OK, hi.writer().write("tone_volume", ToneVolumeChannels.TONE_CMD, 240, true))
        assertEquals(100, hi.sent.single().second)
        assertEquals(100, hi.saved.single().second)

        val lo = Recorder()
        assertEquals(AirPodsResult.OK, lo.writer().write("tone_volume", ToneVolumeChannels.TONE_CMD, -9, true))
        assertEquals(0, lo.sent.single().second)
        assertEquals(0, lo.saved.single().second)
    }

    @Test
    fun `defaults distinguish the two channels`() {
        assertEquals(75, ToneVolumeChannels.DEFAULT_TONE)
        assertEquals(80, ToneVolumeChannels.DEFAULT_CASE)
    }
}
