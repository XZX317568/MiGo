package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToggleUiValue] 的方向守卫:界面值 ↔ 设备值之间那道映射,**只有 allow_off 反向**。
 *
 * 这几条断言挡的是本轮最容易悄悄反掉的东西 —— 需求是「UI 上打开 = 设备 allow_off=false」,
 * 但 App 里 40+ 个开关全是同向的;谁把这一条也写成同向(或反过来把别的开关写成反向),
 * 编译都过,只有当用户真按了开关、发现耳机进了反的方向才会被注意到。
 */
class ToggleUiValueTest {

    private val inverted = "allow_off"

    // ── 1. 反向的只有 allow_off ────────────────────────────────────────────

    @Test
    fun onlyAllowOffIsInverted() {
        assertEquals("反向开关的名单里现在只该有 allow_off", setOf("allow_off"), ToggleUiValue.INVERTED_IDS)
        assertTrue("allow_off 必须反向", ToggleUiValue.isInverted(inverted))
    }

    @Test
    fun everyOtherToggleIsIdentity() {
        // 同一张 XML 里其余开关(与协议里其它 toggle)一个都不许反向。
        for (id in listOf("ear_detection", "in_case_tone", "multi_device", "auto_connect", "sleep_detection")) {
            assertFalse("$id 不该反向", ToggleUiValue.isInverted(id))
            for (v in listOf(true, false)) {
                assertEquals("$id 的 UI 方向应等于设备方向(v=$v)", v, ToggleUiValue.toUi(id, v))
                assertEquals("$id 的写回方向应等于界面方向(v=$v)", v, ToggleUiValue.toDevice(id, v))
            }
        }
    }

    // ── 2. allow_off:两个方向都反 ──────────────────────────────────────────

    @Test
    fun allowOffFlipsOnBothDirections() {
        // 读:设备/会话里 allow_off=true 表示「允许关闭」;界面上「禁用关闭聆听模式」要显示成关。
        assertEquals("设备 true(允许关闭) → 界面 false(按钮为关)", false, ToggleUiValue.toUi(inverted, true))
        assertEquals("设备 false(禁止关闭) → 界面 true", true, ToggleUiValue.toUi(inverted, false))
        // 写:用户在界面上打开「禁用关闭聆听模式」,设备必须收到 false。
        assertEquals("界面 true → 写给设备 false", false, ToggleUiValue.toDevice(inverted, true))
        assertEquals("界面 false → 写给设备 true", true, ToggleUiValue.toDevice(inverted, false))
    }

    // 两个方向互为逆运算:读出来的界面值再写回去,必须回到原设备值。
    @Test
    fun uiAndDeviceRoundTripBackToTheSameValue() {
        for (id in listOf(inverted, "ear_detection", "multi_device")) {
            for (device in listOf(true, false)) {
                val back = ToggleUiValue.toDevice(id, ToggleUiValue.toUi(id, device))
                assertEquals("$id:设备值 $device 绕一圈应原样回来", device, back)
            }
        }
    }

    // 反向就是取反,不是恒真/恒假 —— 否则 round-trip 也能碰巧通过。
    @Test
    fun inversionIsReallyNegationNotAConstant() {
        assertEquals(true, ToggleUiValue.toUi(inverted, false))
        assertEquals(false, ToggleUiValue.toUi(inverted, true))
        assertTrue(
            "toUi(allow_off) 必须是取反,不能两种输入都给同一个值",
            ToggleUiValue.toUi(inverted, true) != ToggleUiValue.toUi(inverted, false)
        )
    }
}