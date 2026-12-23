package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.xposed.BindRetryPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/** 20261030-stable2：电量卡绑定控制服务的重试判据（行为测试，纯 JVM）。 */
class BindRetryPolicyTest {

    private val cooldown = 3_000L

    private fun decide(bound: Boolean, control: Boolean, now: Long, last: Long) =
        BindRetryPolicy.decide(bound, control, now, last, cooldown)

    @Test
    fun aLiveBindingNeedsNothing() {
        assertEquals(Action.READY, decide(bound = true, control = true, now = 10_000L, last = 9_999L))
    }

    @Test
    fun theFirstTickOfAPageBindsImmediately() {
        // last = 0：本页还没试过（releasePage 会清零），不能等冷却。
        assertEquals(Action.BIND, decide(bound = false, control = false, now = 500L, last = 0L))
    }

    @Test
    fun aBindThatIsStillInFlightIsNotTornDown() {
        // 真机 bind → control lost → bind 三连：bindService 返回 true 之后、onServiceConnected 之前
        // 的下一拍（200 ms 后）不许把它当成"服务死了"。
        for (dt in longArrayOf(1L, 200L, 1_000L, 2_999L)) {
            assertEquals("dt=$dt", Action.WAIT, decide(bound = true, control = false, now = 10_000L + dt, last = 10_000L))
        }
    }

    @Test
    fun aBindingThatNeverConnectedIsRebuiltAfterTheCooldown() {
        assertEquals(Action.REBIND, decide(bound = true, control = false, now = 13_000L, last = 10_000L))
    }

    @Test
    fun anUnbindableServiceIsRetriedOncePerCooldownNotEveryTick() {
        // 服务绑不上：原来每拍（200 ms）都 startForegroundService + bindService。
        var last = 0L
        var attempts = 0
        var now = 1_000L
        val end = now + 60_000L
        while (now < end) {
            val action = decide(bound = false, control = false, now = now, last = last)
            if (action == Action.BIND) { attempts++; last = now }
            // Host repaint events can still arrive every 200 ms even though the safety
            // poll is slower. Exercise that burst so the three-second guard stays covered.
            now += 200L
        }
        // 60 秒 / 3 秒冷却 = 20 次；旧写法是 300 次。
        assertEquals(20, attempts)
    }

    @Test
    fun aClockThatWentBackwardsDoesNotBlockRetriesForever() {
        assertEquals(Action.BIND, decide(bound = false, control = false, now = 1_000L, last = 5_000L))
    }
}
