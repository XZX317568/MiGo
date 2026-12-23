package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ChoiceSettingWriter` 行为回归 —— 修的是与 [BooleanSettingWriter] 同型的「**先存 prefs 再发送**」。
 *
 * 旧实现 `ProtocolSession.setChoiceFeature` 在发送前就写 prefs，于是发送失败时：
 *   · 界面弹出「设置失败」，但注入页摘要 / 内联单选读 prefs 回显，显示的是**刚改成的新档**；
 *   · 断连重连后的握手回放会把这条**失败值**真的补写进耳机。
 *
 * 与新实现对照的三条：失败不落盘 · 断连仍保存（保留旧行为） · 成功在发送**之后**落盘。
 */
class ChoiceSettingWriterTest {

    private class Log {
        val saved = mutableListOf<Pair<String, Int>>()
        val sent = mutableListOf<Pair<Byte, Int>>()
        var refuse = false
        var boom = false
    }

    private fun writer(log: Log) = ChoiceSettingWriter(
        save = { key, index -> log.saved += key to index },
        send = { cmd, value ->
            log.sent += cmd to value
            if (log.boom) throw IllegalStateException("socket gone")
            !log.refuse
        }
    )

    @Test
    fun `a failed or throwing send is not saved`() {
        for (boom in listOf(false, true)) {
            val log = Log().apply { refuse = true; this.boom = boom }
            val code = writer(log).write(CMD, KEY, index = 2, wireValue = 0x02, connected = true)
            assertEquals("boom=$boom", AirPodsResult.ERR_PROTOCOL, code)
            assertEquals(1, log.sent.size)
            assertTrue("boom=$boom 失败不得写 prefs（否则界面会回显一个没生效的新档）", log.saved.isEmpty())
        }
    }

    @Test
    fun `a connected success saves only after the send`() {
        val order = mutableListOf<String>()
        ChoiceSettingWriter(
            save = { key, index -> order += "save:$key=$index" },
            send = { _, _ -> order += "send"; true }
        ).write(CMD, KEY, index = 1, wireValue = 0x01, connected = true)
        assertEquals(listOf("send", "save:$KEY=1"), order)
    }

    @Test
    fun `a connected success saves the chosen index once`() {
        val log = Log()
        val code = writer(log).write(CMD, KEY, index = 2, wireValue = 0x02, connected = true)
        assertEquals(AirPodsResult.OK, code)
        assertEquals(listOf(CMD to 0x02), log.sent)
        assertEquals(listOf(KEY to 2), log.saved)
    }

    /** 断连是「先存、连接后生效」的既有行为，**不在**本次修复范围内，必须保持不变。 */
    @Test
    fun `a disconnected choice still saves and never sends`() {
        val log = Log()
        val code = writer(log).write(CMD, KEY, index = 2, wireValue = 0x02, connected = false)
        assertEquals(AirPodsResult.OK, code)
        assertTrue("断连不该发包", log.sent.isEmpty())
        assertEquals(listOf(KEY to 2), log.saved)
    }

    private companion object {
        /** 真实的 choice 命令之一：DOUBLE_CLICK_INTERVAL = 0x17。 */
        const val CMD: Byte = 0x17
        const val KEY = "double_click_interval"
    }
}
