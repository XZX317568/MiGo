package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectRetryPolicyTest {

    private val policy = ConnectRetryPolicy()

    @Test fun slowFailureKeepsShortRetryButFastRefusalAndCapKeepRecoveryBackoff() {
        repeat(6) {
            assertEquals(250L, policy.nextDelay(true, false, 12_000L, 60_000L))
        }
        assertEquals(60_000L, policy.nextDelay(true, false, 12_000L, 60_000L))
        assertEquals(4_000L, policy.nextDelay(true, false, 40L, 4_000L))
        assertEquals(8_000L, policy.nextDelay(false, false, 0L, 8_000L))
        assertEquals(8_000L, policy.nextDelay(false, true, 0L, 60_000L))
    }

    @Test
    fun connectedLinkWaitsFullIdleWindow() {
        assertEquals(8000L, policy.nextDelay(attempted = false, connectedNow = true, attemptMs = 0L))
    }

    @Test
    fun missingDeviceKeepsNormalRetryPace() {
        assertEquals(2500L, policy.nextDelay(attempted = false, connectedNow = false, attemptMs = 0L))
    }

    @Test
    fun failedPageRetriesImmediately() {
        // 5.1s blocking connect = controller page timeout, the headset was simply not scanning.
        assertEquals(250L, policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 5120L))
    }

    @Test
    fun fastRefusalKeepsNormalRetryPace() {
        // Instant failure (stack refused / socket busy) must not spin.
        assertEquals(2500L, policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 40L))
        assertEquals(0, policy.fastStreak)
    }

    @Test
    fun fastRetriesAreCapped() {
        repeat(6) {
            assertEquals(250L, policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 5100L))
        }
        // 7th page timeout in a row falls back to the normal pace instead of hammering.
        assertEquals(2500L, policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 5100L))
        assertEquals(0, policy.fastStreak)
    }

    @Test
    fun blockingAttemptWithoutSystemLinkFallsBackToNormalPace() {
        // 2026-11-11 现场：HFP 建链超时（HEADSET CONNECTING->DISCONNECTED，6.5s），A2DP 却连上，
        // 于是 systemLink=false 而连接调用照样阻塞满一个分页超时。旧策略把它当成分页超时，
        // 每 5.1–5.4s 重来一次，连续 79 次。这类尝试根本没有把分页超时花在耳机上。
        assertEquals(2500L, policy.nextDelay(
            attempted = true, connectedNow = false, attemptMs = 5120L, systemLinkUp = false))
        // 而且不能因此把 fastStreak 抬高，否则下一次真分页超时会挤进受限的短重试额度。
        assertEquals(0, policy.fastStreak)
        // 链路正常时，同一次阻塞仍然是分页超时，短重试照旧。
        assertEquals(250L, policy.nextDelay(
            attempted = true, connectedNow = false, attemptMs = 5120L, systemLinkUp = true))
    }

    @Test
    fun linkDownBackoffYieldsToTheCallersRecoveryDelay() {
        // 会话层在断开时会把普通退避作为 recoveryDelayMs 传进来；链路没通时它必须生效。
        assertEquals(30_000L, policy.nextDelay(
            attempted = true, connectedNow = false, attemptMs = 5200L,
            recoveryDelayMs = 30_000L, systemLinkUp = false))
        // 没有更长的退避时仍然用普通节奏，而不是 250ms 空转。
        assertEquals(2500L, policy.nextDelay(
            attempted = true, connectedNow = false, attemptMs = 5200L, systemLinkUp = false))
    }

    @Test
    fun reconnectResetsTheStreak() {
        policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 5100L)
        policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 5100L)
        assertEquals(8000L, policy.nextDelay(attempted = false, connectedNow = true, attemptMs = 0L))
        assertEquals(0, policy.fastStreak)
        assertEquals(250L, policy.nextDelay(attempted = true, connectedNow = false, attemptMs = 5100L))
    }
}
