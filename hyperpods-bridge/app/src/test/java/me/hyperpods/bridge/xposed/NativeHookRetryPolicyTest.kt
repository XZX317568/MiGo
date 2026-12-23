package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** OI-C10：native hook 有界重试的纯策略。 */
class NativeHookRetryPolicyTest {

    @Test fun attemptsAreBounded() {
        assertEquals(4, NativeHookRetryPolicy.attempts())
        assertEquals(1_000L, NativeHookRetryPolicy.delayFor(0))
        assertEquals(4_000L, NativeHookRetryPolicy.delayFor(1))
        assertEquals(12_000L, NativeHookRetryPolicy.delayFor(2))
        assertNull("重试到上限就必须停", NativeHookRetryPolicy.delayFor(3))
    }

    @Test fun delaysGrowSoEarlyFailuresDoNotSpin() {
        val d = NativeHookRetryPolicy.DELAYS_MS
        assertEquals(3, d.size)
        for (i in 1 until d.size) assertEquals(true, d[i] > d[i - 1])
    }
}