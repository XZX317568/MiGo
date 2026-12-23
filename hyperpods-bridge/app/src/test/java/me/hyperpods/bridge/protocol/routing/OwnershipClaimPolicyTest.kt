package me.hyperpods.bridge.protocol.routing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「控制连接不得顺带接管媒体」的判据 —— 只依赖连接是多设备还是单设备,**不依赖任何 peer 历史**。
 *
 * 旧判据 `shouldAutoClaimOwnership(multiDeviceEnabled, peerHoldsAudio)` 已被冻结接口移除:
 * 对端音频报告可能是缺失/过期的,一条 stale 报告不该被当成"可以去抢媒体"。multi 场景的
 * 控制连接一律只订阅状态(不 attach A2DP/HFP、不声明 OWNS_CONNECTION);single 场景保持原有
 * profile 建链。
 */
class OwnershipClaimPolicyTest {

    @Test
    fun `multipoint control never attaches audio`() {
        assertFalse(mayAttachAudioForControl(multiDeviceEnabled = true))
    }

    @Test
    fun `single device keeps its profile setup`() {
        assertTrue(mayAttachAudioForControl(multiDeviceEnabled = false))
    }
}