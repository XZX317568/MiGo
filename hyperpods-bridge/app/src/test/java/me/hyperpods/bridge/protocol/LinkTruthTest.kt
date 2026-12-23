package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [LinkTruth] / [LinkState] 的纯函数契约。
 *
 * 要修的历史缺陷：AACP 控制通道断掉**不等于**耳机断开。多设备（多点）模式下本模块刻意
 * 只在"系统链路在、且没在放本地音频"时不主动开控制通道，此时 ACL 明明连着、音乐照常从
 * 耳机出，界面却统一写「未连接」—— 用户看到的就是"它自己断连了"。这是**假信息**，
 * 与"看着有、其实不动"同族。所以三态判据必须单独测死：
 *  - 控制通道在 → CONTROL_READY（能读能写真值）；
 *  - 控制通道不在但 ACL 在 → SYSTEM_ONLY（可以说"接管控制"，**不能**说未连接）；
 *  - 两者都不在 → OFFLINE（才是真未连接）。
 *
 * 另测 AIDL 码值 0/1/2 的往返与未知码回落：这是跨进程/跨版本通讯的对齐点，
 * 码值错一位就会把"已连接"和"未连接"显示反。
 */
class LinkTruthTest {

    @Test
    fun `三态映射：控制通道优先，其次系统链路，最后才是真未连接`() {
        assertEquals(
            "控制通道在线 = 能读能写，电量/模式都是真值",
            LinkState.CONTROL_READY,
            LinkTruth.of(controlConnected = true, systemLinkUp = true)
        )
        assertEquals(
            "控制通道在线时它就是唯一真值，即使系统链路标志暂时滞后（查询有竞态）",
            LinkState.CONTROL_READY,
            LinkTruth.of(controlConnected = true, systemLinkUp = false)
        )
        assertEquals(
            "AACP 断了但 ACL 还在：只能说'系统已连接·控制待命'，不能说未连接",
            LinkState.SYSTEM_ONLY,
            LinkTruth.of(controlConnected = false, systemLinkUp = true)
        )
        assertEquals(
            "两者都不在才是真正的未连接",
            LinkState.OFFLINE,
            LinkTruth.of(controlConnected = false, systemLinkUp = false)
        )
    }

    @Test
    fun `SYSTEM_ONLY 绝不等于 OFFLINE：AACP 断了不等于耳机断开`() {
        val state = LinkTruth.of(controlConnected = false, systemLinkUp = true)
        assertNotEquals(
            "把'控制待命'显示成'未连接'正是 LinkTruth 要修的假信息（用户会以为耳机掉了/去重新配对）",
            LinkState.OFFLINE,
            state
        )
        assertEquals(LinkState.SYSTEM_ONLY, state)
    }

    @Test
    fun `码值是 AIDL 契约：0 控制就绪、1 仅系统链路、2 离线`() {
        assertEquals(
            "0 必须保持 CONTROL_READY：IAirPodsControl.getLinkState 的文档与客户端已按此写死",
            0,
            LinkState.CONTROL_READY.code()
        )
        assertEquals("1 = SYSTEM_ONLY（ACL 在、控制待命）", 1, LinkState.SYSTEM_ONLY.code())
        assertEquals("2 = OFFLINE（真未连接）", 2, LinkState.OFFLINE.code())

        assertEquals(LinkState.CONTROL_READY, LinkState.fromCode(0))
        assertEquals(LinkState.SYSTEM_ONLY, LinkState.fromCode(1))
        assertEquals(LinkState.OFFLINE, LinkState.fromCode(2))
    }

    @Test
    fun `code 到 fromCode 对每个状态往返一致`() {
        for (state in LinkState.entries) {
            assertEquals(
                "$state 经 Binder 码值往返后必须还是自己：服务端 code()、客户端 fromCode() 错一位，" +
                    "界面上的'已连接'与'未连接'就会互换",
                state,
                LinkState.fromCode(state.code())
            )
        }
    }

    @Test
    fun `未知码一律回落 OFFLINE，不抛异常也不越界`() {
        for (unknown in listOf(-1, -100, 3, 4, 99, 1_000, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertEquals(
                "未知码 $unknown 必须安全回落 OFFLINE：跨版本客户端通讯不能崩，" +
                    "更不能把未知状态误报成'控制就绪'",
                LinkState.OFFLINE,
                LinkState.fromCode(unknown)
            )
        }
    }

    @Test
    fun `三态数量与顺序稳定（新增状态必须同步评审 AIDL 码值）`() {
        assertEquals(
            "LinkState 只能是三态；新增状态意味着 AIDL 的 0/1/2 契约要重新评审",
            3,
            LinkState.entries.size
        )
        assertEquals(
            "枚举顺序是码值的兜底假设（fromCode 用 when 而非 ordinal，但顺序变化仍需人工评审）",
            listOf(LinkState.CONTROL_READY, LinkState.SYSTEM_ONLY, LinkState.OFFLINE),
            LinkState.entries.toList()
        )
    }
}
