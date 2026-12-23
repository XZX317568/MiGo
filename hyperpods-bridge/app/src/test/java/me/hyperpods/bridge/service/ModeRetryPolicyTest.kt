package me.hyperpods.bridge.service

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「控制通道刚好在待命」时的模式下发重试节奏。
 *
 * 规则只有一条：**只对"未连接"重试**。其它错误（协议错、参数错、未就绪）一律不重发 ——
 * 把一次失败变成两次写入，正是 mode-loop 那批修掉的问题。
 */
class ModeRetryPolicyTest {

    @Test
    fun `not-connected gets two bounded retries then gives up`() {
        assertEquals(1_500L, ModeRetryPolicy.nextDelayMs(0, AirPodsResult.ERR_NOT_CONNECTED))
        assertEquals(3_500L, ModeRetryPolicy.nextDelayMs(1, AirPodsResult.ERR_NOT_CONNECTED))
        assertNull("第二次重试用完就放弃", ModeRetryPolicy.nextDelayMs(2, AirPodsResult.ERR_NOT_CONNECTED))
        assertEquals("首次 + 2 次重试", 3, ModeRetryPolicy.maxAttempts())
    }

    @Test
    fun `any other error is never retried`() {
        for (code in intArrayOf(
            AirPodsResult.OK,
            AirPodsResult.ERR_NOT_READY,
            AirPodsResult.ERR_INVALID_ARG,
            AirPodsResult.ERR_PROTOCOL,
            AirPodsResult.ERR_UNSUPPORTED,
            AirPodsResult.ERR_BACKEND_MISSING,
            AirPodsResult.ERR_CASE_NOT_CONNECTED
        )) {
            assertNull("code=$code 不得重试", ModeRetryPolicy.nextDelayMs(0, code))
        }
    }

    @Test
    fun `delays grow so the channel has time to come up`() {
        val first = ModeRetryPolicy.nextDelayMs(0, AirPodsResult.ERR_NOT_CONNECTED)!!
        val second = ModeRetryPolicy.nextDelayMs(1, AirPodsResult.ERR_NOT_CONNECTED)!!
        assertEquals(true, second > first)
    }
}
