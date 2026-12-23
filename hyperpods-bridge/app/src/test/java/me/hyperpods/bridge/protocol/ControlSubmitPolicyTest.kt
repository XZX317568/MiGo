package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.ControlSubmitPolicy.SubmitDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「断连禁发」守卫的纯逻辑回归（普通 JUnit，无 Robolectric）。
 *
 * 背景（2026-10-11）：submitControl 原会在**未连接**时把设置动作排队、顺手触发一次重连，然后返回 OK ——
 * 于是「蓝牙已经断了」这条状态被一次普通设置悄悄绕过（开关看着生效，实际把上一会话的动作塞进队列并拉起了链路）。
 * 本测试钉住三件事：
 *   1. 未连接 → 立即 REJECT_NOT_CONNECTED：**不排队、不因设置动作重连**；
 *   2. 已连接但握手未完成 → 只 QUEUE（排队等当前这次握手，不再附带任何「请求连接」）；
 *   3. 出队必须「同会话代次 + 同目标设备」，断连重连后不许把上一会话的设置串到当前会话。
 */
class ControlSubmitPolicyTest {

    // ── 该不该发 ──────────────────────────────────────────────────────────────

    @Test
    fun `disconnected fails fast and never queues`() {
        assertEquals(
            SubmitDecision.REJECT_NOT_CONNECTED,
            ControlSubmitPolicy.decideSubmit(connected = false, controlReady = false)
        )
        // 握手标志即便是 true，只要没有连接也必须拒绝（不能凭一个旧标志就发出去）
        assertEquals(
            SubmitDecision.REJECT_NOT_CONNECTED,
            ControlSubmitPolicy.decideSubmit(connected = false, controlReady = true)
        )
    }

    @Test
    fun `connected but handshaking only queues`() {
        assertEquals(
            SubmitDecision.QUEUE,
            ControlSubmitPolicy.decideSubmit(connected = true, controlReady = false)
        )
    }

    @Test
    fun `connected and ready runs now`() {
        assertEquals(
            SubmitDecision.RUN_NOW,
            ControlSubmitPolicy.decideSubmit(connected = true, controlReady = true)
        )
    }

    @Test fun synchronousSwitchesRejectHandshakeWithoutQueuing() {
        assertEquals(SubmitDecision.REJECT_NOT_READY, ControlSubmitPolicy.decideSubmit(true, false, false))
        assertEquals(SubmitDecision.REJECT_NOT_CONNECTED, ControlSubmitPolicy.decideSubmit(false, true, false))
        assertEquals(SubmitDecision.RUN_NOW, ControlSubmitPolicy.decideSubmit(true, true, false))
    }

    // ── 出队对账（防串会话）────────────────────────────────────────────────────

    @Test
    fun `same session and same target is drainable`() {
        assertTrue(
            ControlSubmitPolicy.isSameSession(7L, "AA:BB:CC:DD:EE:FF", 7L, "AA:BB:CC:DD:EE:FF")
        )
    }

    @Test
    fun `address compare ignores case and surrounding spaces`() {
        assertTrue(
            ControlSubmitPolicy.isSameSession(7L, "  aa:bb:cc:dd:ee:ff ", 7L, "AA:BB:CC:DD:EE:FF")
        )
    }

    @Test
    fun `a new session drops the previous session's queued action`() {
        assertFalse(
            ControlSubmitPolicy.isSameSession(7L, "AA:BB:CC:DD:EE:FF", 8L, "AA:BB:CC:DD:EE:FF")
        )
    }

    @Test
    fun `a different target in the same session is not drainable`() {
        assertFalse(
            ControlSubmitPolicy.isSameSession(7L, "AA:BB:CC:DD:EE:FF", 7L, "11:11:11:11:11:11")
        )
    }

    @Test
    fun `a missing address never counts as the same session`() {
        // 两边都缺地址也算「不同会话」：地址不是可选项，宁可丢掉也不猜。
        assertFalse(ControlSubmitPolicy.isSameSession(7L, null, 7L, null))
        assertFalse(ControlSubmitPolicy.isSameSession(7L, "", 7L, ""))
        assertFalse(ControlSubmitPolicy.isSameSession(7L, "   ", 7L, "   "))
        assertFalse(ControlSubmitPolicy.isSameSession(7L, "AA:BB:CC:DD:EE:FF", 7L, null))
        assertFalse(ControlSubmitPolicy.isSameSession(7L, null, 7L, "AA:BB:CC:DD:EE:FF"))
    }
}
