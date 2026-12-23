package me.hyperpods.bridge.utils

import me.hyperpods.bridge.utils.FindToneRoutePolicy.OutputDevice
import me.hyperpods.bridge.utils.FindToneRoutePolicy.OutputType
import me.hyperpods.bridge.utils.FindToneRoutePolicy.RouteAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯策略回归：证明「只有地址精确匹配的 Bluetooth A2DP / BLE 才会被选中并放声」，
 * 以及路由复核该在什么情况下解除静音 / 立即停止。无 Robolectric，纯 JUnit。
 */
class FindToneRoutePolicyTest {

    private val target = "AA:BB:CC:DD:EE:FF"

    private fun device(
        type: OutputType,
        address: String?,
        id: Int
    ) = OutputDevice(type = type, address = address, id = id)

    // ── 地址校验 ──────────────────────────────────────────────────────────────

    @Test fun `target must be a well formed bluetooth mac`() {
        assertTrue(FindToneRoutePolicy.isValidTargetAddress("AA:BB:CC:DD:EE:FF"))
        assertTrue(FindToneRoutePolicy.isValidTargetAddress("aa:bb:cc:dd:ee:ff"))
        assertTrue(FindToneRoutePolicy.isValidTargetAddress("  AA:BB:CC:DD:EE:FF  "))
    }

    @Test fun `names blanks and malformed addresses are rejected without guessing`() {
        assertFalse(FindToneRoutePolicy.isValidTargetAddress(null))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress(""))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("   "))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("AirPods Pro"))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("AA:BB:CC:DD:EE"))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("AA:BB:CC:DD:EE:FF:00"))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("AABBCCDDEEFF"))
    }

    // ── 音量校验 / 收敛 ────────────────────────────────────────────────────────

    @Test fun `volume must be finite and within unit range`() {
        assertTrue(FindToneRoutePolicy.isValidVolume(0f))
        assertTrue(FindToneRoutePolicy.isValidVolume(0.5f))
        assertTrue(FindToneRoutePolicy.isValidVolume(1f))
        assertFalse(FindToneRoutePolicy.isValidVolume(-0.01f))
        assertFalse(FindToneRoutePolicy.isValidVolume(1.01f))
        assertFalse(FindToneRoutePolicy.isValidVolume(Float.NaN))
        assertFalse(FindToneRoutePolicy.isValidVolume(Float.POSITIVE_INFINITY))
        assertFalse(FindToneRoutePolicy.isValidVolume(Float.NEGATIVE_INFINITY))
    }

    @Test fun `clamp keeps the buffer gain inside unit range`() {
        assertEquals(0f, FindToneRoutePolicy.clampVolume(-3f), 0f)
        assertEquals(0f, FindToneRoutePolicy.clampVolume(Float.NaN), 0f)
        assertEquals(1f, FindToneRoutePolicy.clampVolume(9f), 0f)
        assertEquals(0.3f, FindToneRoutePolicy.clampVolume(0.3f), 0f)
    }

    // ── 选路 ──────────────────────────────────────────────────────────────────

    @Test fun `selects the a2dp device whose address matches`() {
        val devices = listOf(
            device(OutputType.BLUETOOTH_A2DP, "11:11:11:11:11:11", 1),
            device(OutputType.BLUETOOTH_A2DP, target, 2),
            device(OutputType.BLE_HEADSET, target, 3)
        )
        assertEquals(2, FindToneRoutePolicy.selectTarget(devices, target)?.id)
    }

    @Test fun `address match ignores case and surrounding spaces`() {
        val devices = listOf(device(OutputType.BLUETOOTH_A2DP, "aa:bb:cc:dd:ee:ff", 7))
        assertEquals(7, FindToneRoutePolicy.selectTarget(devices, "  AA:BB:CC:DD:EE:FF ")?.id)
    }

    @Test fun `falls back to ble only for the exact address`() {
        val devices = listOf(
            device(OutputType.BLUETOOTH_A2DP, "11:11:11:11:11:11", 1),
            device(OutputType.BLE_HEADSET, target, 2)
        )
        assertEquals(2, FindToneRoutePolicy.selectTarget(devices, target)?.id)
    }

    @Test fun `non bluetooth or mismatched addresses are never selected`() {
        val devices = listOf(
            device(OutputType.OTHER, target, 1),                        // 同地址但类型不对
            device(OutputType.BLUETOOTH_A2DP, "11:11:11:11:11:11", 2)   // 类型对但地址不对
        )
        assertNull(FindToneRoutePolicy.selectTarget(devices, target))
    }

    @Test fun `no address means nothing is ever selected even if a device has a blank address`() {
        val devices = listOf(device(OutputType.BLUETOOTH_A2DP, "", 1))
        assertNull(FindToneRoutePolicy.selectTarget(devices, ""))
        assertNull(FindToneRoutePolicy.selectTarget(devices, "AirPods"))
        assertNull(FindToneRoutePolicy.selectTarget(devices, target))
    }

    // ── 路由复核 ──────────────────────────────────────────────────────────────

    @Test fun `route match requires same type id and address`() {
        val expected = device(OutputType.BLUETOOTH_A2DP, target, 5)
        assertTrue(FindToneRoutePolicy.routeMatches(device(OutputType.BLUETOOTH_A2DP, target, 5), expected))
        assertFalse(FindToneRoutePolicy.routeMatches(device(OutputType.BLUETOOTH_A2DP, target, 6), expected))
        assertFalse(FindToneRoutePolicy.routeMatches(device(OutputType.BLE_HEADSET, target, 5), expected))
        assertFalse(FindToneRoutePolicy.routeMatches(device(OutputType.BLUETOOTH_A2DP, "11:11:11:11:11:11", 5), expected))
        assertFalse(FindToneRoutePolicy.routeMatches(device(OutputType.BLUETOOTH_A2DP, "", 5), expected))
        assertFalse(FindToneRoutePolicy.routeMatches(null, expected))
    }

    // ── 复核 -> 动作（静音 / 放声 / 停止）────────────────────────────────────────

    @Test fun `a fresh match unmutes while a confirmed match keeps playing`() {
        assertEquals(RouteAction.UNMUTE, FindToneRoutePolicy.decideRoute(confirmed = false, actualMatches = true))
        assertEquals(RouteAction.WAIT, FindToneRoutePolicy.decideRoute(confirmed = true, actualMatches = true))
    }

    @Test fun `an unknown route only waits before confirmation`() {
        assertEquals(RouteAction.WAIT, FindToneRoutePolicy.decideRoute(confirmed = false, actualMatches = null))
        assertEquals(RouteAction.STOP, FindToneRoutePolicy.decideRoute(confirmed = true, actualMatches = null))
    }

    @Test fun `a mismatched route waits while muted before confirmation and stops immediately after`() {
        assertEquals(RouteAction.WAIT, FindToneRoutePolicy.decideRoute(confirmed = false, actualMatches = false))
        assertEquals(RouteAction.STOP, FindToneRoutePolicy.decideRoute(confirmed = true, actualMatches = false))
    }

    // ── 地址占位 / routeMatches 契约自足 ────────────────────────────────────────

    @Test fun `all zero and privacy placeholder addresses are rejected`() {
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("00:00:00:00:00:00"))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("02:00:00:00:00:00"))
        assertFalse(FindToneRoutePolicy.isValidTargetAddress("  02:00:00:00:00:00  "))
        assertTrue(
            "a real mac must still be accepted",
            FindToneRoutePolicy.isValidTargetAddress("02:00:00:00:00:01")
        )
    }

    @Test fun `a placeholder target never selects anything`() {
        val devices = listOf(device(OutputType.BLUETOOTH_A2DP, "00:00:00:00:00:00", 1))
        assertNull(FindToneRoutePolicy.selectTarget(devices, "00:00:00:00:00:00"))
    }

    @Test fun `routeMatches is self sufficient about type and target address`() {
        val good = device(OutputType.BLUETOOTH_A2DP, target, 5)
        // expected 类型非蓝牙 -> 拒绝
        assertFalse(FindToneRoutePolicy.routeMatches(good, device(OutputType.OTHER, target, 5)))
        // expected 地址非法 / 占位 -> 拒绝
        assertFalse(FindToneRoutePolicy.routeMatches(good, device(OutputType.BLUETOOTH_A2DP, null, 5)))
        assertFalse(
            FindToneRoutePolicy.routeMatches(
                good, device(OutputType.BLUETOOTH_A2DP, "02:00:00:00:00:00", 5)
            )
        )
        // actual 类型非蓝牙 -> 拒绝（即使 type/id/地址都对得上）
        assertFalse(FindToneRoutePolicy.routeMatches(device(OutputType.OTHER, target, 5), good))
        // 正常命中
        assertTrue(FindToneRoutePolicy.routeMatches(device(OutputType.BLUETOOTH_A2DP, target, 5), good))
    }
}