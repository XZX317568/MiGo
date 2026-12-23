package me.hyperpods.bridge.protocol.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接管音频的判据回归（挑刺第 4 轮 N3）。
 *
 * 修的是：这个函数原先只有 **两个** 入参、且**生产代码零调用**，而真正在跑的判据
 * （`ProtocolSession.takeOverAudio`）一直是 **三个** 条件（多一个 `!otherDeviceTookOver`）。
 * 于是它的单测钉住的契约与实际生效的不同 —— 读测试会得出「已拥有+音源为本机就跳过」的错误结论。
 * 现在签名补齐到三个条件，并由生产代码真正调用；本测试同时守住**接线**，防止它再次变成孤儿。
 */
class TakeoverDecisionTest {

    @Test
    fun `already owns, source is local, peer did not take over - connect audio only`() {
        assertEquals(
            TakeoverDecision.CONNECT_AUDIO_ONLY,
            decideTakeover(ownsAlready = true, sourceIsLocal = true, peerTookOver = false),
        )
    }

    @Test
    fun `does not own - full hijack`() {
        assertEquals(
            TakeoverDecision.FULL_HIJACK,
            decideTakeover(ownsAlready = false, sourceIsLocal = true, peerTookOver = false),
        )
    }

    @Test
    fun `owns but source is remote - full hijack`() {
        assertEquals(
            TakeoverDecision.FULL_HIJACK,
            decideTakeover(ownsAlready = true, sourceIsLocal = false, peerTookOver = false),
        )
    }

    @Test
    fun `does not own and source is remote - full hijack`() {
        assertEquals(
            TakeoverDecision.FULL_HIJACK,
            decideTakeover(ownsAlready = false, sourceIsLocal = false, peerTookOver = false),
        )
    }

    /**
     * 这是本轮补上的第三个条件，也是原先单测**完全测不到**的那一格：
     * 已拥有 + 音源为本机，但**对端刚抢走过** → 必须**完整 hijack**（不能跳过）。
     */
    @Test
    fun `peer just took over - full hijack even when we own and the source is local`() {
        assertEquals(
            "对端刚抢走时必须抢回来，不能因为 ownsAlready 就跳过",
            TakeoverDecision.FULL_HIJACK,
            decideTakeover(ownsAlready = true, sourceIsLocal = true, peerTookOver = true),
        )
    }

    /** 穷尽 8 种组合，把三种条件的关系钉死。 */
    @Test
    fun `only the all-clear case skips the heavy hijack`() {
        for (owns in listOf(false, true)) {
            for (srcLocal in listOf(false, true)) {
                for (peer in listOf(false, true)) {
                    val expected =
                        if (owns && srcLocal && !peer) TakeoverDecision.CONNECT_AUDIO_ONLY
                        else TakeoverDecision.FULL_HIJACK
                    assertEquals(
                        "owns=$owns srcLocal=$srcLocal peer=$peer",
                        expected,
                        decideTakeover(owns, srcLocal, peer),
                    )
                }
            }
        }
    }

    /**
     * 执行生产协调器的八种组合，核对实际命令和路由效果。
     *
     * 它曾经零调用（孤儿纯函数 + 全绿单测），这是比"少一个条件"更隐蔽的问题：
     * 读者会以为它在跑。复活即红。
     */
    @Test
    fun `the production path obeys all three decision inputs`() {
        for (owns in listOf(false, true)) for (local in listOf(false, true)) for (peer in listOf(false, true)) {
            val f = me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture()
            f.owns = owns; f.state.otherDeviceTookOver = peer
            f.audioSource = me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource(
                if (local) f.state.localMac else "11:22:33:44:55:66",
                me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType.MEDIA)
            assertEquals(0, f.coordinator.takeOverAudio())
            assertTrue(f.events.contains("route:connect")); assertTrue(f.events.contains("route:hfp"))
            assertEquals("owns=$owns local=$local peer=$peer", !(owns && local && !peer),
                f.commands.any { it.second == listOf(1) })
        }
    }
}
