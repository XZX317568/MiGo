package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.AppBatterySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 20261021-labels1：滚动位置与 App 电量快照的"假状态"。 */
class StateHonestyTest {

    /** 恢复被放弃时必须解掉 pending，否则这一页的滚动位置从此不再记录。 */
    @Test
    fun anAbandonedRestoreStopsBlockingCaptures() {
        val state = PageScrollState(initialY = 100)
        val restore = state.beginRestore()
        state.capture(999)
        assertEquals("恢复期间不许覆盖 y", 100, state.y)
        assertTrue(state.abandon(restore))
        state.capture(250)
        assertEquals("放弃之后 capture 要恢复生效", 250, state.y)
        assertFalse("已经放弃过的不能再放弃", state.abandon(restore))
    }

    /** 连接保持但快照不再更新时，头图必须按未知渲染。 */
    @Test
    fun aStaleBatterySnapshotIsUnknown() {
        val state = AppBatteryState()
        assertTrue("从未收到就是过期", state.isStale(0L, STALE, TOLERANCE))
        state.beginRequest("req")
        assertTrue("请求刚发出、还没回包 → 仍未知", state.isStale(System.currentTimeMillis(), STALE, TOLERANCE))
        assertTrue(state.accept("req", AppBatterySnapshot(sessionId = 7, sequence = 1)))
        val now = System.currentTimeMillis()
        assertFalse("刚收到是新鲜的", state.isStale(now, STALE, TOLERANCE))
        assertTrue("超过阈值就算过期", state.isStale(now + STALE + 1, STALE, TOLERANCE))
        assertTrue("时钟倒错超出宽限也算过期", state.isStale(now - TOLERANCE - 1, STALE, TOLERANCE))
    }

    private companion object {
        const val STALE = 20L * 60_000L
        const val TOLERANCE = 60_000L
    }
}