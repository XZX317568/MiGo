package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只去重本项目自己发出的请求；系统/用户/通话的蓝牙行为不受影响。 */
class ProfileCommandPolicyTest {

    private fun cmd(policy: Int, disconnect: Boolean = false, connect: Boolean = false) =
        ProfileCommand(policy, disconnect, connect)

    @Test
    fun aLinkedProfileIsNeverAskedToConnectAgain() {
        val linked = ProfileCommandPolicy.plan(STATE_CONNECTED, 100, cmd(100, connect = true))
        assertNull("策略没变就不写", linked.policy)
        assertEquals(false, linked.connect)
        assertEquals(false, linked.disconnect)

        val connecting = ProfileCommandPolicy.plan(STATE_CONNECTING, 100, cmd(100, connect = true))
        assertNull(connecting.policy)
        assertEquals("正在连就别再叫一次", false, connecting.connect)
    }

    @Test
    fun aDisconnectedProfileGetsOneConnectEvenWithoutAPolicyChange() {
        val idle = ProfileCommandPolicy.plan(STATE_DISCONNECTED, 100, cmd(100, connect = true))
        assertNull("策略本来就对", idle.policy)
        assertTrue("状态是断开时可以连一次", idle.connect)

        val unknown = ProfileCommandPolicy.plan(STATE_DISCONNECTED, null, cmd(100, connect = true))
        assertEquals("策略读不到就补一次", 100, unknown.policy)
    }

    @Test
    fun thePolicySetterCarriesTheTransitionInsteadOfDuplicatingIt() {
        val forbidden = ProfileCommandPolicy.plan(STATE_CONNECTED, 100, cmd(0, disconnect = true))
        assertEquals(0, forbidden.policy)
        assertEquals("写策略本身就会断，不用再叫一次", false, forbidden.disconnect)

        val allowed = ProfileCommandPolicy.plan(STATE_DISCONNECTED, 0, cmd(100, connect = true))
        assertEquals(100, allowed.policy)
        assertEquals("写策略本身就会连，不用再叫一次", false, allowed.connect)
    }

    @Test
    fun anUnreadablePolicyOnALiveLinkIsNotReasserted() {
        val live = ProfileCommandPolicy.plan(STATE_CONNECTED, null, cmd(100, connect = true))
        assertNull("重写 ALLOWED 可能把链路重连一遍，宁可不动", live.policy)
        assertEquals(false, live.connect)
    }

    @Test
    fun onlyOneProxyRequestIsOutstandingPerDeviceAndProfile() {
        val queue = ProfileCommandQueue()
        val first = queue.offer("AA:BB:CC:DD:EE:FF", 2, cmd(100, connect = true))
        assertTrue(first != null)
        assertNull("同一个 key 再来就是合并，不再开第二条", queue.offer("aa:bb:cc:dd:ee:ff", 2, cmd(0, disconnect = true)))
        val merged = queue.take("AA:BB:CC:DD:EE:FF", 2, first!!)
        assertEquals("最新意图生效", 0, merged?.policy)
        assertTrue("取走之后就空了", queue.take("AA:BB:CC:DD:EE:FF", 2, first) == null)
    }

    @Test
    fun aLateCallbackCannotConsumeANewerRequest() {
        val queue = ProfileCommandQueue()
        val stale = queue.offer("AA:BB:CC:DD:EE:FF", 1, cmd(100, connect = true))!!
        val merged = queue.offer("AA:BB:CC:DD:EE:FF", 1, cmd(0, disconnect = true))
        assertNull("第二次只合并，不再开新请求", merged)
        assertNull("旧票据不能消费", queue.take("AA:BB:CC:DD:EE:FF", 1, stale + 1))
        assertEquals(0, queue.take("AA:BB:CC:DD:EE:FF", 1, stale)?.policy)
        assertEquals("另一个 profile 互不影响", true, queue.offer("AA:BB:CC:DD:EE:FF", 0, cmd(100)) != null)
    }

    @Test fun automaticRetriesCannotOverwriteExplicitIntent() {
        val queue = ProfileCommandQueue()
        val ticket = queue.offer("target", 2, cmd(0, disconnect = true))!!
        assertNull(queue.offer("target", 2, ProfileCommand(100, false, true, automatic = true)))
        assertEquals(0, queue.take("target", 2, ticket)?.policy)
    }

    private companion object {
        const val STATE_DISCONNECTED = 0
        const val STATE_CONNECTING = 1
        const val STATE_CONNECTED = 2
    }
}
