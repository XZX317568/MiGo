package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BooleanSettingWriter 行为回归:失败/异常不 save、离线 readback 不发不存、普通离线 save、成功一次 0x01/0x02。 */
class BooleanSettingWriterTest {

    private class Log {
        val saved = mutableListOf<Pair<String, Boolean>>()
        val sent = mutableListOf<Pair<Int, Int>>()
        var refuse = false
        var boom = false
    }

    private fun writer(log: Log) = BooleanSettingWriter(
        save = { key, value -> log.saved += key to value },
        send = { cmd, wire ->
            log.sent += cmd to wire
            if (log.boom) throw IllegalStateException("socket gone")
            !log.refuse
        }
    )

    @Test
    fun `a failed or throwing send is not saved`() {
        for (boom in listOf(false, true)) {
            for (readback in listOf(false, true)) {
                val log = Log().apply { refuse = true; this.boom = boom }
                val code = writer(log).write(CMD, KEY, readback, enabled = true, connected = true)
                assertEquals("boom=$boom readback=$readback", AirPodsResult.ERR_PROTOCOL, code)
                assertEquals(1, log.sent.size)
                assertTrue("boom=$boom readback=$readback 失败不得写记忆", log.saved.isEmpty())
            }
        }
    }

    @Test
    fun `a disconnected readback-owned setting is neither sent nor saved`() {
        val log = Log()
        val code = writer(log).write(CMD, KEY, readbackOwned = true, enabled = true, connected = false)
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, code)
        assertTrue(log.sent.isEmpty())
        assertTrue("断连 readback 不得写记忆", log.saved.isEmpty())
    }

    @Test
    fun `a plain setting still saves while disconnected`() {
        val log = Log()
        val code = writer(log).write(CMD, KEY, readbackOwned = false, enabled = true, connected = false)
        assertEquals(AirPodsResult.OK, code)
        assertTrue(log.sent.isEmpty())
        assertEquals(listOf(KEY to true), log.saved)
    }

    @Test
    fun `a connected success sends 0x01 on and 0x02 off exactly once`() {
        for (readback in listOf(false, true)) {
            val onLog = Log()
            assertEquals(AirPodsResult.OK, writer(onLog).write(CMD, KEY, readback, true, true))
            assertEquals(listOf(CMD to 0x01), onLog.sent)
            assertEquals(listOf(KEY to true), onLog.saved)

            val offLog = Log()
            assertEquals(AirPodsResult.OK, writer(offLog).write(CMD, KEY, readback, false, true))
            assertEquals(listOf(CMD to 0x02), offLog.sent)
            assertEquals(listOf(KEY to false), offLog.saved)
        }
    }

    @Test
    fun `a connected success saves only after the send`() {
        val order = mutableListOf<String>()
        BooleanSettingWriter(
            save = { key, value -> order += "save:$key=$value" },
            send = { _, _ -> order += "send"; true }
        ).write(CMD, KEY, false, true, true)
        assertEquals(listOf("send", "save:$KEY=true"), order)
    }

    @Test
    fun `long-press mask drops off when allow-off is false and rejects under two modes`() {
        assertEquals(0x0E, LongPressMaskPolicy.gate(0x0F, allowOff = false))
        assertEquals(0x0F, LongPressMaskPolicy.gate(0x0F, allowOff = true))
        assertTrue(LongPressMaskPolicy.isUsable(0x0E))
        // 关闭 + 一种模式:禁掉关闭后只剩一位 → 不可用(仅 reject/stop,不补默认模式)。
        assertFalse(LongPressMaskPolicy.isUsable(LongPressMaskPolicy.gate(0x03, allowOff = false)))
    }

    private companion object {
        /** allow_off 的真实 AACP 命令 0x34。 */
        const val CMD = 0x34
        const val KEY = "allow_off"
    }
}