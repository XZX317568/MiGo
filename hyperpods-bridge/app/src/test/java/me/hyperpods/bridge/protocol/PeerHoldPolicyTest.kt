package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** K180：peerHoldsAudio 的记忆必须有 TTL，不能把 A2DP 的 10 分钟窗口反复续期。 */
class PeerHoldPolicyTest {

    private val now = 10_000_000L

    @Test fun freshMemoryIsActive() {
        assertTrue(PeerHoldPolicy.active(true, now - 1_000L, now))
    }

    @Test fun memoryOlderThanTtlIsExpired() {
        assertFalse(PeerHoldPolicy.active(true, now - PeerHoldPolicy.TTL_MS - 1L, now))
    }

    @Test fun falseOrMissingTimestampIsInactive() {
        assertFalse(PeerHoldPolicy.active(false, now, now))
        assertFalse(PeerHoldPolicy.active(true, 0L, now))
    }

    @Test fun clockSkewDoesNotInstantlyExpire() {
        assertTrue(PeerHoldPolicy.active(true, now + PeerHoldPolicy.CLOCK_TOLERANCE_MS, now))
    }
}