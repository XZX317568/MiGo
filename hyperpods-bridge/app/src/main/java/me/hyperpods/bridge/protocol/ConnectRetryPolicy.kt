package me.hyperpods.bridge.protocol

/**
 * Sleep policy for the AACP reconnect loop.
 *
 * A failed page costs the controller its whole page timeout (~5.1s on this stack), and the
 * headset only answers once it is back in range. Sleeping the full retry delay *after* such a
 * failure left the link dead for an extra 2.5s per attempt - measured on the 20:36 run:
 * attempt 32.160s -> HCI_ERR_PAGE_TIMEOUT 37.299s -> retry only at 39.816s -> up 40.945s.
 *
 * So: a connect that blocked at least [pageTimeoutMinMs] burns a page timeout, and the next
 * attempt goes out almost immediately. Attempts that fail fast (stack refused, socket busy)
 * keep the normal delay - those can return instantly and would otherwise spin. The fast streak
 * is capped so a headset that stays away for hours cannot turn this into a hot loop.
 */
internal class ConnectRetryPolicy(
    private val idleMs: Long = 8000L,
    private val retryMs: Long = 2500L,
    private val fastRetryMs: Long = 250L,
    private val pageTimeoutMinMs: Long = 3000L,
    private val fastRetryLimit: Int = 6
) {
    /** Consecutive page-timeout retries; reset by any normal-paced result. */
    var fastStreak: Int = 0
        private set

    /**
     * @param attempted true when this iteration actually called connect on the socket.
     * @param connectedNow link state *after* the attempt.
     * @param attemptMs how long the blocking connect call took (0 when not attempted).
     * @param recoveryDelayMs ordinary failure backoff; long blocking failures retain their
     * bounded short retry. The caller may still apply a separate inactive-earbud backoff.
     * @param systemLinkUp whether the platform had an ACL to this device when the attempt
     * started. A blocking failure with no ACL is not a page timeout: the controller paged a
     * device the stack had not connected, so retrying in 250ms can only burn another full
     * page timeout. Measured on 2026-11-11 (HFP connect timed out while A2DP came up):
     * 79 consecutive 5.1–5.4s attempts at 250ms spacing. Those fall back to the ordinary
     * backoff instead; a link return still wakes the loop immediately.
     */
    fun nextDelay(
        attempted: Boolean,
        connectedNow: Boolean,
        attemptMs: Long,
        recoveryDelayMs: Long = 0L,
        systemLinkUp: Boolean = true,
    ): Long {
        if (connectedNow) {
            fastStreak = 0
            return idleMs
        }
        if (!attempted) return maxOf(retryMs, recoveryDelayMs)
        // Without an ACL the headset was never reachable: no page timeout was spent on the
        // headset, so the short-retry allowance must not apply.
        if (!systemLinkUp) {
            fastStreak = 0
            return maxOf(retryMs, recoveryDelayMs)
        }
        if (attemptMs >= pageTimeoutMinMs && fastStreak < fastRetryLimit) {
            fastStreak++
            return fastRetryMs
        }
        fastStreak = 0
        return maxOf(retryMs, recoveryDelayMs)
    }
}
