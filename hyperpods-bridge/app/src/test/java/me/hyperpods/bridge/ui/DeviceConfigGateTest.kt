package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「设备配置控件必须连着耳机才可点」这条规则的纯行为测试。
 * 两条豁免（系统媒体音量 / 显式重连）是重点 —— 改错了不会编译报错。
 */
class DeviceConfigGateTest {

    private fun canClick(
        kind: String,
        feature: String? = null,
        connected: Boolean = true,
        caseConnected: Boolean = true,
        requiresCase: Boolean = false,
        requiresConnected: Boolean = false,
        gate: Boolean = true
    ) = DeviceConfigGate.enabled(
        kindName = kind,
        featureName = feature,
        connected = connected,
        caseConnected = caseConnected,
        requiresCase = requiresCase,
        requiresConnected = requiresConnected,
        enabledByGate = gate
    )

    @Test
    fun switchChoiceSliderAreDisabledUntilConnected() {
        for (kind in listOf("SWITCH", "CHOICE", "SLIDER")) {
            assertFalse("$kind 断连时必须置灰", canClick(kind, connected = false))
            assertTrue("$kind 连上后应可点", canClick(kind, connected = true))
        }
    }

    @Test
    fun systemMediaVolumeIsNeverBlockedByConnection() {
        assertTrue("系统媒体音量不需要耳机", canClick("VOLUME", connected = false))
    }

    @Test
    fun explicitReconnectStaysClickableWhileDisconnected() {
        // requestConnect 是断连时的恢复动作 —— 绝不能因「没连上」而被置灰。
        assertTrue(canClick("ACTION", feature = "reconnect", connected = false))
    }

    @Test
    fun deviceActionsNeedAConnection() {
        for (action in listOf("find_pods", "find_case", "takeover", "eq_reset")) {
            assertFalse("$action 断连时必须置灰", canClick("ACTION", feature = action, connected = false))
            assertTrue("$action 连上后应可点", canClick("ACTION", feature = action, connected = true))
        }
    }

    @Test
    fun nonDeviceActionsAndNavigationStayUsableOffline() {
        for (action in listOf("patch_widget", "system_settings")) {
            assertTrue("$action 不需要耳机", canClick("ACTION", feature = action, connected = false))
        }
        for (kind in listOf("NAV", "INFO", "STATUS")) {
            assertTrue("$kind 不需要耳机", canClick(kind, connected = false))
        }
    }

    @Test
    fun caseGatedRowsAlsoNeedTheCase() {
        assertFalse("充电盒不在 → 置灰", canClick("SWITCH", caseConnected = false, requiresCase = true))
        assertTrue("盒在且连着 → 可点", canClick("SWITCH", caseConnected = true, requiresCase = true))
        assertFalse(
            "查找充电盒断连也要灰",
            canClick("ACTION", feature = "find_case", caseConnected = false, requiresCase = true)
        )
    }

    @Test
    fun requiresConnectedFlagStillAppliesToNonDeviceKinds() {
        assertFalse("hpRequiresConnected 的行断连要灰", canClick("NAV", connected = false, requiresConnected = true))
        assertTrue(canClick("NAV", connected = true, requiresConnected = true))
    }

    @Test
    fun enabledByGateCanOnlyDisable() {
        assertFalse("开关型门控为 false → 不可点", canClick("SLIDER", gate = false))
        assertTrue("门控为 true 不改变其它条件", canClick("SLIDER", gate = true))
    }
}
