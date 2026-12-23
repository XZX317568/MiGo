package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AppRowVisibility] 的行为：型号未知时**不要 default show** —— 只留基线行；
 * 而「已知但能力为空」（AirPods 1）**不算未知**。
 */
class AppRowVisibilityTest {

    private fun visible(
        kind: String,
        feature: String? = null,
        capability: String? = null,
        known: Boolean,
        supported: Boolean = false
    ) = AppRowVisibility.visible(capabilityName = capability, kindName = kind, featureName = feature,
        modelKnown = known, capabilitySupported = supported)

    // ── 型号未知：只留基线 ───────────────────────────────────────────────────

    @Test
    fun unknownModelKeepsOnlyBaselineRows() {
        for (kind in listOf("NAV", "INFO", "STATUS", "VOLUME")) {
            assertTrue("未知型号下 $kind 是基线行，应保留", visible(kind, known = false))
        }
        for (action in listOf("reconnect", "system_settings", "takeover", "find_pods")) {
            assertTrue("未知型号下基线动作 $action 应保留", visible("ACTION", feature = action, known = false))
        }
    }

    @Test
    fun findPodsStaysVisibleWhenUnknownButStillNeedsAConnection() {
        // 查找耳机**不依赖型号**（目标地址 / route 运行时实时确认）—— 未知型号时保留，否则"查找"页空白；
        // 但它是写设备的动作：断连时由 DeviceConfigGate 置灰（可见 ≠ 可点）。
        assertTrue("未知型号下 find_pods 仍要显示", visible("ACTION", feature = "find_pods", known = false))
        assertTrue("find_pods 仍要求连接", DeviceConfigGate.writesDevice("ACTION", "find_pods"))
        assertFalse(
            "断连时 find_pods 必须置灰",
            DeviceConfigGate.enabled(
                kindName = "ACTION", featureName = "find_pods",
                connected = false, caseConnected = true,
                requiresCase = false, requiresConnected = false, enabledByGate = true
            )
        )
    }

    @Test
    fun unknownModelHidesGenericAdvancedRows() {
        // 用户点名的两行：软件静音 / 自动接听（通用 toggle，没有能力映射）
        assertFalse("软件静音不得默认显示", visible("SWITCH", feature = "software_mute", known = false))
        assertFalse("自动接听不得默认显示", visible("SWITCH", feature = "auto_answer", known = false))
        assertFalse(visible("SWITCH", feature = "siri_multitone", known = false))
        assertFalse(visible("SWITCH", feature = "multi_device", known = false))
        assertFalse(visible("CHOICE", feature = "press_hold_left", known = false))
        assertFalse(visible("SLIDER", feature = "chime_volume", known = false))
        // 2026-10-22 改判：添加小组件 / 修复官方电池小组件动的是本机，跟耳机在不在线无关。
        // 断连时把这两行收起来，等于「小组件空着」的时候恰恰点不到修它的按钮（真机踩到）。
        assertFalse("App 小组件添加入口已删除", visible("ACTION", feature = "add_widget", known = false))
        assertTrue("修复官方电池小组件：断连也要能点", visible("ACTION", feature = "patch_widget", known = false))
        assertFalse("find_case 依赖充电盒 / 设备，未知时仍收起", visible("ACTION", feature = "find_case", known = false))
        // 2026-11-13 B1b / D-16：磁贴取消，App 的「如何添加快捷设置」行整行退役
        // （ui 已删 layout / 文案 / 动作）。这里钉住「不会回来」：它既不该被登记，也不该再显示。
        assertFalse("add_tile 已随磁贴退役", "add_tile" in AppFeature.ACTIONS)
        assertFalse("磁贴帮助行不许再显示", visible("ACTION", feature = "add_tile", known = false))
    }

    // ── 已知型号：空能力 ≠ 未知 ─────────────────────────────────────────────

    @Test
    fun knownModelKeepsRowsWithoutCapability() {
        // AirPods 1：已知但能力集为空 —— 通用行不能因此被收起
        assertTrue(visible("SWITCH", feature = "software_mute", known = true))
        assertTrue(visible("CHOICE", feature = "press_hold_left", known = true))
    }

    // ── 有能力映射的行：永远按能力判 ─────────────────────────────────────────

    @Test
    fun capabilityRowsFollowSupportRegardlessOfKnown() {
        assertTrue(visible("SWITCH", feature = "hrm", capability = "HRM", known = true, supported = true))
        assertFalse(visible("SWITCH", feature = "hrm", capability = "HRM", known = true, supported = false))
        assertFalse(visible("SWITCH", feature = "hrm", capability = "HRM", known = false, supported = false))
    }

    private fun hearingPageVisible(page: String, model: String): Boolean {
        val capability = requireNotNull(AppFeatureTable.pageCapabilityOf(page))
        return visible("NAV", capability = capability, known = AirPodsModels.isKnown(model),
            supported = AirPodsModels.supports(model, Capability.valueOf(capability)))
    }

    @Test
    fun pro2KeepsHearingAidButNeverOffersThePro3PpePage() {
        for (model in listOf("A2931", "A3049")) {
            assertFalse(hearingPageVisible("hpp", model))
            assertTrue(hearingPageVisible("hha", model))
        }
    }

    @Test
    fun pro3KeepsBothImplementedHearingPages() {
        assertTrue(hearingPageVisible("hpp", "A3063"))
        assertTrue(hearingPageVisible("hha", "A3063"))
    }

    @Test
    fun unsupportedAndUnknownModelsDoNotOfferEmptyHearingPages() {
        for (model in listOf("A1523", "A2084", "", "unknown-model")) {
            assertFalse(hearingPageVisible("hpp", model))
            assertFalse(hearingPageVisible("hha", model))
        }
    }
}
