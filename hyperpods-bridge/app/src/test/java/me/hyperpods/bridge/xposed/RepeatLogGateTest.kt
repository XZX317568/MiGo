package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 20261029-stable1：宿主进程每拍日志的闸（行为测试，纯 JVM）。 */
class RepeatLogGateTest {

    private val window = BatteryUiInjector.ICON_LOG_REPEAT_MS

    @Test
    fun theFirstLineAlwaysGoesOut() {
        assertTrue(RepeatLogGate.shouldLog("a", null, nowMs = 1_000L, lastAtMs = 0L, windowMs = window))
    }

    @Test
    fun aChangedMessageGoesOutImmediately() {
        assertTrue(RepeatLogGate.shouldLog("b", "a", nowMs = 1_001L, lastAtMs = 1_000L, windowMs = window))
    }

    @Test
    fun theSameMessageInsideTheWindowIsDropped() {
        // 200 ms 一拍：同一句话在 5 秒内的第 2…25 拍都不该再打。
        for (tick in 1..24) {
            val now = 1_000L + tick * 200L
            assertFalse("第 $tick 拍", RepeatLogGate.shouldLog("a", "a", now, lastAtMs = 1_000L, windowMs = window))
        }
    }

    @Test
    fun theSameMessageAfterTheWindowGoesOutAgain() {
        // 宿主一直把图标改回去时，仍要隔一段留一行证据，不能永久沉默。
        assertTrue(RepeatLogGate.shouldLog("a", "a", nowMs = 1_000L + window, lastAtMs = 1_000L, windowMs = window))
    }

    @Test
    fun aClockThatWentBackwardsDoesNotSilenceTheLogForever() {
        assertTrue(RepeatLogGate.shouldLog("a", "a", nowMs = 500L, lastAtMs = 1_000L, windowMs = window))
    }

    /** 稳态 43 秒（真机 qs1 那段的长度）：旧写法 215 行，新写法同一句最多 9 行。 */
    @Test
    fun aSteadyRepaintIsCappedToOneLinePerWindow() {
        var last: String? = null
        var lastAt = 0L
        var lines = 0
        var now = 10_000L
        val end = now + 43_000L
        while (now < end) {
            if (RepeatLogGate.shouldLog("repainted=2", last, now, lastAt, window)) {
                last = "repainted=2"; lastAt = now; lines++
            }
            now += BatteryPollPolicy.VISIBLE_MS
        }
        assertTrue("43 秒稳态只许 ≤ 9 行，实际 $lines", lines <= 9)
        assertTrue("但不能一行都没有", lines >= 1)
    }
}
