package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自定义开盖卡片的显示判据（权限 / 亮屏 / 锁屏 / 节流）。 */
class CustomLidPopupPolicyTest {

    private fun show(
        enabled: Boolean = true,
        overlay: Boolean = true,
        screenOn: Boolean = true,
        locked: Boolean = false,
        now: Long = 100_000L,
        last: Long = 0L
    ) = CustomLidPopupPolicy.shouldShow(enabled, overlay, screenOn, locked, now, last)

    @Test
    fun showsWhenEverythingIsFine() {
        assertTrue(show())
    }

    @Test
    fun userSwitchOffWins() {
        assertFalse("关掉开关就不弹", show(enabled = false))
    }

    @Test
    fun withoutOverlayPermissionItFallsBack() {
        assertFalse("没授权悬浮窗 → 交给原生面板", show(overlay = false))
    }

    @Test
    fun screenOffOrLockedDoesNotPop() {
        assertFalse("熄屏不弹", show(screenOn = false))
        assertFalse("锁屏不弹", show(locked = true))
    }

    @Test
    fun throttleStopsRepeatPops() {
        assertFalse("6 秒内不重复", show(now = 105_999L, last = 100_000L))
        assertTrue("与开盖跟踪器一致", show(now = 106_000L, last = 100_000L))
        assertTrue("10 秒后重开不再被吞", show(now = 110_000L, last = 100_000L))
    }
}
