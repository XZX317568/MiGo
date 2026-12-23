package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 缓存本身的行为：命中、过期、失效。控制器层（HpControlBus）另有接线测试。 */
class ConnectedReadCacheTest {

    @Test
    fun theFirstReadAlwaysMisses() {
        assertNull(ConnectedReadCache().hit(1_000L))
    }

    @Test
    fun aFreshValueIsServedInsideTheWindow() {
        val cache = ConnectedReadCache(120L)
        cache.store(1_000L, true)
        assertEquals(true, cache.hit(1_000L))
        assertEquals(true, cache.hit(1_119L))
    }

    @Test
    fun theValueExpiresAtTheBoundary() {
        val cache = ConnectedReadCache(120L)
        cache.store(1_000L, false)
        assertNull("满窗口即过期", cache.hit(1_120L))
    }

    @Test
    fun invalidateForgetsTheValue() {
        val cache = ConnectedReadCache(120L)
        cache.store(1_000L, true)
        cache.invalidate()
        assertNull(cache.hit(1_001L))
    }

    @Test
    fun aClockThatGoesBackwardsDoesNotServeStaleDataForever() {
        val cache = ConnectedReadCache(120L)
        cache.store(10_000L, true)
        // 时钟回拨：年龄为负 → 已过期，必须重新读。
        assertNull(cache.hit(5_000L))
        assertTrue("回拨后仍能正常写入", run { cache.store(5_000L, false); cache.hit(5_001L) == false })
    }
}