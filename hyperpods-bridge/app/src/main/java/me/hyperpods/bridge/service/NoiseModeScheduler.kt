package me.hyperpods.bridge.service

import me.hyperpods.bridge.protocol.ListeningModeReadback

/**
 * Coalesces Settings listening-mode taps into at most one wire write per user intent.
 *
 * Single-thread confined; explicit time allows deterministic race tests.
 *
 * Contract (see NoiseModeSchedulerTest):
 *  - latest-wins: a newer tap always supersedes an older in-flight one, even before it is acked;
 *  - one write per settled intent: taps inside [burstGapMs] collapse to the mode the user stopped on,
 *    and that intent is written **at most once** — it is never replayed on any later signal;
 *  - [quietMs] is a floor between writes, so a burst can never walk the buds through every mode;
 *  - a write that is not read back within [timeoutMs] is reported, not re-sent: the readback is an
 *    asynchronous physical value that may legitimately sit on another mode (peer / stem / Conversation
 *    Awareness), so re-asserting here is the classic two-mode flip-flop;
 *  - a dropped link clears the intent instead of holding it for a replay after reconnect.
 *
 * Nothing in this class re-writes a mode. A transport failure or a missing readback does not prove
 * the command never reached the headset. [maxRetries] is therefore deliberately ignored.
 */
internal class NoiseModeScheduler(
    /**
     * 孤立单点（距上一次点击超过 [burstGapMs]、当前没有待发意图）用的宽限期。
     *
     * 为什么这里比 [burstMs] 短这么多：用户点一个模式是**一个意图**，不该被连点保护误伤。
     * 之前的实现里首个意图要等 [debounceMs] 才发（服务侧配的是 1000ms），于是"点一下"
     * 也要等一秒。这里只留一个刚够捕捉"紧接着又点了一下"的宽限；真出现第二下时
     * [request] 会把 [soloPending] 撤掉、改按 [burstMs] 挤压，所以**连点开头那一下
     * 仍然不会写出去**（那是 modefix1 治过的"快速点模式耳机来回切"）。
     */
    private val soloMs: Long = 450,
    private val burstMs: Long = 700,
    private val burstGapMs: Long = 450,
    private val quietMs: Long = 900,
    private val timeoutMs: Long = 4000,
    // Kept for source compatibility only and deliberately unused: this scheduler never replays a
    // write (see the class contract). The service passes 0.
    @Suppress("UNUSED_PARAMETER") maxRetries: Int = 0
) {
    // 写方在主线程、读方可能在 Binder 线程（服务在 dispatchState → notificationLine 里读它），
    // 普通字段会让通知漏掉「正在切到 X…」而停在旧模式。与 [diagnostic] 一样加 @Volatile。
    @Volatile
    var pendingMode: Int? = null
        private set
    @Volatile
    var failure = false
        private set
    private var dueAt = 0L
    private var sentAt: Long? = null
    private var quietUntil = 0L
    private var lastRequestAt: Long? = null

    /** 当前待发意图是不是"孤立单点"（选 [soloMs] 而不是 [burstMs]）。见构造参数注释。 */
    private var soloPending = false
    private var sentAfter = ListeningModeReadback()

    data class Diagnostic(
        val generation: Long = 0,
        val mode: Int? = null,
        val phase: String = "idle",
        val requestedAtMs: Long = 0,
        val attemptedAtMs: Long? = null,
        val baseline: ListeningModeReadback? = null,
        val latest: ListeningModeReadback = ListeningModeReadback()
    )
    @Volatile var diagnostic = Diagnostic()
        private set

    /**
     * A tap that lands shortly after the previous one is part of a burst: the user is hunting for
     * a mode, and every intermediate step used to be written to the headset because the send
     * window was shorter than the gap between two taps. A burst pushes the deadline out, so the
     * headset only sees the mode the user stopped on.
     */
    fun request(mode: Int, now: Long) = request(mode, now, null)

    fun request(mode: Int, now: Long, readback: ListeningModeReadback?) {
        val previous = lastRequestAt
        val burst = previous != null && now - previous < burstGapMs
        lastRequestAt = now
        if (pendingMode == mode) {
            if (burst && sentAt == null) dueAt = maxOf(now + burstMs, quietUntil)
            // A second entry may adopt the same in-flight write. Keep that one write,
            // but only a report newer than this new action can confirm its result.
            if (readback != null && sentAt != null) {
                sentAfter = readback
                sentAt = now
                diagnostic = diagnostic.copy(generation = diagnostic.generation + 1,
                    requestedAtMs = now, baseline = readback, latest = readback)
            }
            return
        }
        pendingMode = mode
        soloPending = !burst
        // 只有两种情形：连点（burst）与孤立单点。原来的 `debounceMs` 分支恒不可达，
        // 于是服务侧配的 1000ms 从来没生效过（真正生效的是 soloMs=120ms）—— 删掉这个死参数，
        // 免得以后有人调 `debounceMs` 以为能改变节奏。
        dueAt = maxOf(now + if (burst) burstMs else soloMs, quietUntil)
        // A fresh tap abandons the wait for the previous ack: the user has moved on, and holding
        // the new choice hostage to an ack that may never come is what made the page look stuck.
        sentAt = null
        failure = false
        diagnostic = Diagnostic(generation = diagnostic.generation + 1, mode = mode,
            phase = "queued", requestedAtMs = now, latest = diagnostic.latest)
    }

    fun advance(now: Long, connected: Boolean, readback: ListeningModeReadback,
                connectedAfterSend: () -> Boolean = { connected }, send: (Int) -> Boolean) {
        diagnostic = diagnostic.copy(latest = readback)
        val mode = pendingMode ?: return
        if (!connected) {
            // The buds are gone: drop the intent instead of holding it to replay on reconnect.
            // Replaying an old tap is how a superseded request reappears after the user moved on.
            clear("disconnected")
            return
        }
        val sent = sentAt
        if (sent != null) {
            if (readback.sessionId != sentAfter.sessionId) {
                clear("session_changed")
            } else if (readback.isNewerThan(sentAfter) && readback.mode == mode) {
                // Clear only this request: a fresher request that arrived while this one was in
                // flight must survive and go out next, or the user's last tap is lost.
                sentAt = null
                if (pendingMode == mode) pendingMode = null
                diagnostic = diagnostic.copy(phase = "observed_match")
            } else if (now - sent >= timeoutMs) {
                // Never re-sent. The readback is asynchronous and may legitimately sit on another
                // mode, so re-asserting the tap here is the two-mode flip-flop. Report and yield.
                sentAt = null
                soloPending = false
                if (pendingMode == mode) {
                    pendingMode = null
                    failure = true
                    diagnostic = diagnostic.copy(phase = if (readback.isNewerThan(sentAfter))
                        "expired_mismatch" else "expired_no_new_report")
                }
            }
            return
        }
        // A Handler waits on uptime. Its queued click must not become a fresh command
        // after deep sleep or a blocked main queue; only a new user action renews it.
        if (lastRequestAt?.let { now - it >= timeoutMs } == true) {
            pendingMode = null
            soloPending = false
            failure = true
            diagnostic = diagnostic.copy(phase = "expired_before_send")
            return
        }
        if (now < dueAt || now < quietUntil) return
        sentAt = now
        soloPending = false
        sentAfter = readback
        diagnostic = diagnostic.copy(attemptedAtMs = now, baseline = readback)
        if (send(mode)) {
            // The headset needs a moment to acknowledge and to physically switch. Commands sent
            // inside that window are what made a fast burst walk through several modes.
            quietUntil = now + quietMs
            diagnostic = diagnostic.copy(phase = "sent")
        } else {
            // Exactly one attempt per intent, and never a replay: a false return is not proof nothing
            // ran (the call expands into several writes) and the write may still have landed. Drop the
            // intent either way; only flag a failure while the link is still up.
            sentAt = null
            pendingMode = null
            failure = connectedAfterSend()
            diagnostic = diagnostic.copy(phase = if (failure) "send_failed" else "disconnected")
        }
    }

    fun clear(reason: String = "cleared") {
        if (pendingMode != null) diagnostic = diagnostic.copy(phase = reason)
        pendingMode = null
        sentAt = null
        soloPending = false
        quietUntil = 0L
        lastRequestAt = null
        failure = false
    }
}
