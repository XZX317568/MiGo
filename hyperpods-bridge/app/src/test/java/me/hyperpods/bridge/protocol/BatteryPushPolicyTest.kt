package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空闲补推的省电契约。
 *
 * 这一层曾经是"每 10 秒无条件唤醒一次"：断开、灭屏、耳机在仓里，全都照打三发广播。
 * 现在只允许在**已连接且屏幕亮**时补推；其余时间靠事件（AACP 状态变化、亮屏、页面请求）触发。
 */
class BatteryPushPolicyTest {

    @Test fun theIdleRepeatOnlyRunsWhileConnectedAndWithTheScreenOn() {
        assertTrue(BatteryPushPolicy.shouldTick(connected = true, screenInteractive = true))
        assertFalse("断开时没有可补的东西", BatteryPushPolicy.shouldTick(connected = false, screenInteractive = true))
        assertFalse(
            "灭屏时设置页不可能在看，低频唤醒纯浪费",
            BatteryPushPolicy.shouldTick(connected = true, screenInteractive = false),
        )
        assertFalse(BatteryPushPolicy.shouldTick(connected = false, screenInteractive = false))
    }

    /** 真实状态变化仍立即发布；这里只检查晚注册/宿主重启的低频兜底。 */
    @Test fun theSettingsCatchUpCadenceIsFastForThirtySecondsThenStable() {
        val epoch = 10_000L
        for (age in listOf(0L, 10_000L, 20_000L, 29_999L))
            assertEquals(10_000L, BatteryPushPolicy.nextDelayMs(epoch, epoch + age))
        for (age in listOf(30_000L, 60_000L, 120_000L))
            assertEquals(30_000L, BatteryPushPolicy.nextDelayMs(epoch, epoch + age))
        assertEquals(60_000L, BatteryPushPolicy.KEEPALIVE_MS)
    }

    /**
     * 宿主重启后的补推可以慢：宿主重启会连带断掉 AACP 会话，重连时会立刻重发一次
     * （[FastConnectBattery.forget] + 状态变化派发）。所以这里只要求"足够慢"，别为它继续每秒醒。
     */
    @Test fun theUnchangedReadingIsRepeatedSlowly() {
        assertTrue("未变化的补推不应快于 30 秒", BatteryPushPolicy.KEEPALIVE_MS >= 30_000L)
    }

    @Test fun chargingTruthOutlivesTheVisibleScreenCatchUpIntervalButStillExpires() {
        val at = 10_000L
        assertTrue(ChargingSignalFreshness.isFresh(at, at + BatteryPushPolicy.STABLE_TICK_MS))
        assertTrue(ChargingSignalFreshness.isFresh(
            at, at + BatteryPushPolicy.STABLE_TICK_MS + ChargingSignalFreshness.DELIVERY_GRACE_MS))
        assertFalse(ChargingSignalFreshness.isFresh(
            at, at + ChargingSignalFreshness.MAX_AGE_MS + 1L))
        assertFalse(ChargingSignalFreshness.isFresh(at, at - 1L))
    }
}
