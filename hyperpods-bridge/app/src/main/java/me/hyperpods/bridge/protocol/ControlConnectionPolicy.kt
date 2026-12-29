package me.hyperpods.bridge.protocol

/**
 * 控制链路为什么掉的 —— 只用于**诊断与界面解释**，不参与鉴权判定（见 R17 的教训：
 * 判据写错会把正常路径一起挡死）。
 */
internal enum class LinkDropReason {
    NONE,
    /** ACL 没了（耳机合盖 / 走远 / 耳机侧主动拆链）。 */
    SYSTEM_LINK_LOST,
    /** ACL 还在，但配件通道被耳机关掉（换主耳、重建 A2DP；OI-K39 的现场）。 */
    CONTROL_EOF,
    /** 建链失败（page timeout、socket busy、厂商占着通道）。 */
    CONNECT_FAILED,
    /** 用户主动断开 / 服务被要求停止。 */
    USER_DISCONNECTED,
    /** 让出给另一台设备。 */
    YIELDED,
    /** 空闲恢复连续失败，主动停手（不再唤醒耳机）。 */
    IDLE_STOP
}

/**
 * 控制通道「能不能开」的状态机 —— 纯逻辑，可单测。
 *
 * 2026-10-18 的改动（connect1）：
 * 旧实现只有两个时间窗（用户请求 20 s / 掉线恢复 20 s），窗口一过就**永久被动**，
 * 只能等用户去点「重连」。真机上表现为"戴一下、取一下就一直断着"。
 * 新实现把判据换成**状态**：
 *
 *  1. 单设备模式、或系统链路在线且本地正在播放 → 允许（与旧行为一致，且优先于 cancel）；
 *  2. 用户刚请求过（有界窗口）→ 允许；
 *  3. 被 [cancel] 过（让出 / 用户断开 / 服务停止）→ **拒绝**，只有 [request] 或
 *     [observeInUse] 的 false→true 能解禁；**真实的系统链路 false→true 不解禁**
 *     （用户主动断开后不能被一次重连替他决定，R17 同款误判防线）；
 *  4. 系统链路在 + 界面在前台（[observeInUse]）→ 允许；
 *  5. 系统链路在 + 真实 false→true 后的有界宽限（[linkUpGraceMs]）→ 允许
 *     （蓝牙进程重建 / 冷启动时 ACL 早已在，靠这条自愈）；
 *  6. 系统链路在 + 控制通道刚掉线的宽限（[idleGraceMs]）→ 允许（"刚摘下又戴上"靠这条自愈）；
 *  7. 其余（链路在但空闲）→ 拒绝，避免反复唤醒盒里的耳机。
 *
 * 另外加了**有界性**：空闲恢复连续失败 [maxIdleAttempts] 次后停手（[LinkDropReason.IDLE_STOP]），
 * 恢复耗时超过 [recoveryBudgetMs] 也停手；任何一次成功 / 真实链路恢复（只清停手与失败计数，
 * 不清 [cancel] 建立的 blocked）/ 用户动作都会重置。
 *
 * 允许重开控制通道**不等于**取得媒体权：[me.hyperpods.bridge.protocol.routing.mayAttachAudioForControl]
 * 与握手分支（多设备时不发 OWNS=1）各自独立把关。
 */
internal class ControlConnectionPolicy(
    private val requestWindowMs: Long = 20_000L,
    private val idleGraceMs: Long = 60_000L,
    /** 系统链路**真实**从断到连之后的一段宽限：冷启动/蓝牙进程重建时靠它自己回来。 */
    private val linkUpGraceMs: Long = 60_000L,
    private val maxIdleAttempts: Int = 5,
    private val recoveryBudgetMs: Long = 300_000L,
    private val minRetryMs: Long = 1_000L,
    private val maxRetryMs: Long = 60_000L,
    /**
     * 「连上耳机时读一次电量」的窗口。官方「设备电量」小组件平时也要有数，
     * 但我们不想为它常驻唤醒耳机 —— 开一次、读到就关。
     */
    private val probeWindowMs: Long = 15_000L,
    /** 两次探针之间的最短间隔：连上/亮屏很频繁，别每次都把盒里的耳机唤醒。 */
    private val probeCooldownMs: Long = 180_000L
) {
    private var requestedUntilMs = 0L
    private var systemLinkConnected = false
    private var inUse = false
    /** 被 cancel 过；必须等一次新的授权才能再开（让出 / 用户断开）。 */
    private var blocked = false
    /** 空闲恢复连续失败太多次 / 超预算，主动停手。 */
    private var recoveryStopped = false
    private var consecutiveFailures = 0
    private var recoveryStartedAtMs = 0L
    private var lastDropAtMs = 0L
    private var linkUpAtMs = 0L
    private var lastDropReason = LinkDropReason.NONE
    /** 探针窗口（>0 且未过期时允许开通道）。 */
    private var probeUntilMs = 0L
    private var openingProbe = false
    /** 刚读完电量、等下一轮把通道关掉。 */
    private var probeSatisfied = false
    /** A disconnected probe is already retired; a later ACL edge cannot promote it. */
    private var probeStoppedOnDisconnect = false
    private var probeCooldownUntilMs = 0L
    private var probeFinishedAtMs = 0L

    /** 用户/页面显式要一次（有界窗口）。 */
    @Synchronized fun request(nowMs: Long) {
        promoteProbe(nowMs)
        requestedUntilMs = nowMs + requestWindowMs
        authorize()
    }

    /** 提前检测到合盖断连时只清掉在途请求窗口，不置 blocked（开盖仍可立刻自动重连）。 */
    @Synchronized fun clearRequest() {
        requestedUntilMs = 0L
    }

    /** 显式请求仍在有效期内时，不用盒内/离耳的慢重试覆盖这次请求。 */
    @Synchronized fun hasControlRequest(nowMs: Long): Boolean = nowMs < requestedUntilMs

    /** A real control owns its session; a previous read-only probe must not close it later. */
    @Synchronized fun noteControlRequested(nowMs: Long) {
        promoteProbe(nowMs)
    }

    /**
     * 让出给对端、用户主动断开、或服务停止 —— 不再自动拉回，等新的授权。
     * 保留 [systemLinkConnected]，这样界面还能如实回答"系统还连着".
     */
    @Synchronized fun cancel(reason: LinkDropReason = LinkDropReason.YIELDED) {
        requestedUntilMs = 0L
        // 用户主动断开优先于探针：探针窗口一起清掉，否则下一轮又会把通道拉起来。
        probeUntilMs = 0L
        probeSatisfied = false
        probeStoppedOnDisconnect = false
        probeFinishedAtMs = 0L
        blocked = true
        recoveryStopped = false
        consecutiveFailures = 0
        if (reason != LinkDropReason.NONE) lastDropReason = reason
    }

    /**
     * 真实的系统链路变化。
     *
     * **误判防线（R17 同款）**：链路 false→true 只清掉"恢复停手/失败计数"并给一段
     * [linkUpGraceMs] 宽限（冷启动、蓝牙进程重建时靠它自己回来），**不解除** [blocked] ——
     * 用户主动断开 / 让出之后，即使链路又连上，也必须等用户动作，不能替他决定。
     */
    @Synchronized fun observeSystemLink(connected: Boolean, nowMs: Long) {
        val cameUp = connected && !systemLinkConnected
        val wentDown = !connected && systemLinkConnected
        if (wentDown && lastDropReason == LinkDropReason.NONE) {
            lastDropReason = LinkDropReason.SYSTEM_LINK_LOST
        }
        systemLinkConnected = connected
        if (cameUp) {
            // A transient ACL recovery cannot promote a read-only probe to an
            // ordinary 60-second control session, including a completed probe.
            linkUpAtMs = if (probeUntilMs > 0L || probeSatisfied || probeStoppedOnDisconnect) 0L else nowMs
            recoveryStopped = false
            consecutiveFailures = 0
            recoveryStartedAtMs = 0L
        }
        // A repeated false is not a new disconnect. In particular it must not erase a
        // request made while offline: connect() is the operation that can bring ACL back.
        if (wentDown) {
            // requestedUntilMs is deliberately NOT cleared here: a user's explicit reconnect
            // request must survive the ACL edge its own connect() attempt can cause. The window
            // is already bounded by requestWindowMs.
            linkUpAtMs = 0L
            // Preserve the established disconnect cancellation/cooldown. Retain its
            // ended state so a later ACL return cannot manufacture ordinary recovery.
            if (probeUntilMs > 0L || probeSatisfied) {
                if (probeUntilMs > 0L) finishProbe(nowMs)
                probeStoppedOnDisconnect = true
            }
            probeUntilMs = 0L
            probeSatisfied = false
            probeFinishedAtMs = 0L
        }
    }

    /** 界面是否在前台（本模块自己的页面/面板）。true 也是一次新授权。 */
    @Synchronized fun observeInUse(inUse: Boolean, nowMs: Long) {
        val becameActive = inUse && !this.inUse
        this.inUse = inUse
        if (inUse) promoteProbe(nowMs)
        if (becameActive) authorize()
    }

    /** 控制通道刚刚掉线（EOF / socket 死掉）。 */
    @Synchronized fun noteControlDropped(reason: LinkDropReason, nowMs: Long) {
        lastDropAtMs = nowMs
        lastDropReason = reason
        if (recoveryStartedAtMs == 0L) recoveryStartedAtMs = nowMs
    }

    @Synchronized fun noteAttemptSucceeded(nowMs: Long) {
        consecutiveFailures = 0
        recoveryStopped = false
        recoveryStartedAtMs = 0L
        lastDropAtMs = 0L
        lastDropReason = LinkDropReason.NONE
        requestedUntilMs = 0L
    }

    @Synchronized fun noteAttemptFailed(nowMs: Long) {
        consecutiveFailures++
        if (recoveryStartedAtMs == 0L) recoveryStartedAtMs = nowMs
        if (!inUse && consecutiveFailures >= maxIdleAttempts) {
            recoveryStopped = true
            lastDropReason = LinkDropReason.IDLE_STOP
        }
        if (!inUse && recoveryStartedAtMs > 0L && nowMs - recoveryStartedAtMs > recoveryBudgetMs) {
            recoveryStopped = true
            lastDropReason = LinkDropReason.IDLE_STOP
        }
    }

    /**
     * 能不能开控制通道。**只用内部 [inUse]**（由 [observeInUse] 更新），不再收一个同义的形参 ——
     * 两份输入迟早会不一致（前台时按空闲停手，或反过来）。
     */
    @Synchronized fun canOpen(
        multiDevice: Boolean,
        localPlayback: Boolean,
        nowMs: Long,
        automaticConnection: Boolean = true,
    ): Boolean {
        // The phone-local preference wins over visibility, playback and probe recovery.
        // Only an explicit, bounded user request may open a new channel while disabled.
        if (!automaticConnection) return nowMs < requestedUntilMs
        if (!multiDevice) return true
        // 本地外放（耳机未连 ACL）不能唤醒断连态的重连循环；仅系统链路在线时播放压过 cancel。
        if (localPlayback && systemLinkConnected) return true
        if (nowMs < requestedUntilMs) return true
        if (blocked) return false
        if (!systemLinkConnected) return false
        if (probeStoppedOnDisconnect) return false
        // 探针窗口：只为读一次电量，读到/超时就会关掉（[shouldCloseProbeSession]）。
        // A probe's EOF/failure must not fall through to the ordinary 60-second
        // recovery grace after its own 15-second deadline.
        if (probeUntilMs > 0L) return nowMs < probeUntilMs
        if (probeSatisfied) return false
        if (recoveryStopped) return false
        if (inUse) return true
        // 真实链路刚回来（冷启动 / 蓝牙进程重建）：给一段有界宽限自己恢复。
        if (linkUpAtMs > 0L && nowMs - linkUpAtMs <= linkUpGraceMs) return true
        return lastDropAtMs > 0L && nowMs - lastDropAtMs <= idleGraceMs
    }

    /** 普通失败的退避；[ConnectRetryPolicy] 对已经长时间阻塞的失败保留有界短重试。 */
    @Synchronized fun nextDelayMs(): Long {
        val exponent = consecutiveFailures.coerceIn(0, 6)
        val raw = minRetryMs shl exponent
        return raw.coerceIn(minRetryMs, maxRetryMs)
    }

    /**
     * 请求一次「只读电量」的短窗口。
     *
     * 被 [cancel] 拦住时**不生效** —— 用户主动断开 / 让出之后，
     * 不能靠一次系统重连替用户决定（R17 同款误判防线）。冷却期内也不重复开；
     * 前台/显式请求由用户持有会话，不接受探针关会话权。
     */
    @Synchronized fun requestProbe(nowMs: Long): Boolean {
        return requestProbeWindow(nowMs, nowMs + probeWindowMs, false)
    }

    /** A real opening has its own short budget; it does not authorize a cancelled session. */
    @Synchronized fun requestOpeningProbe(nowMs: Long, deadlineMs: Long): Boolean {
        if (deadlineMs <= nowMs || deadlineMs - nowMs > probeWindowMs) return false
        return requestProbeWindow(nowMs, deadlineMs, true)
    }

    @Synchronized fun isOpeningProbe(): Boolean = openingProbe && (probeUntilMs != 0L || probeSatisfied)

    @Synchronized fun cancelOpeningProbe(nowMs: Long): Boolean {
        if (!openingProbe || probeUntilMs == 0L) return false
        finishProbe(nowMs)
        probeSatisfied = true
        return true
    }

    private fun requestProbeWindow(nowMs: Long, deadlineMs: Long, opening: Boolean): Boolean {
        if (blocked) return false
        if (inUse || nowMs < requestedUntilMs) return false
        // An ordinary dropped session already owns its recovery window. A screen-on
        // event must not replace those 60 seconds with a probe's shorter close timer.
        if (probeUntilMs == 0L && !probeSatisfied && !recoveryStopped && systemLinkConnected &&
            lastDropAtMs > 0L && nowMs - lastDropAtMs <= idleGraceMs) return false
        if (probeUntilMs > 0L && nowMs >= probeUntilMs) {
            finishProbe(probeUntilMs)
            probeSatisfied = true
        }
        if (!opening && nowMs < probeCooldownUntilMs) return false
        if (probeUntilMs > nowMs) return false
        openingProbe = opening
        probeUntilMs = deadlineMs
        probeSatisfied = false
        probeStoppedOnDisconnect = false
        return true
    }

    /** 电量包到了：结束探针，等下一轮关通道。 */
    @Synchronized fun noteBatteryReceived(nowMs: Long) {
        if (probeUntilMs == 0L) return
        finishProbe(nowMs)
        probeSatisfied = true
        probeFinishedAtMs = nowMs
    }

    /**
     * 该不该把「只为读电量」打开的通道关掉。读到（[noteBatteryReceived]）或窗口超时都算结束；
     * 返回 true 后状态被清空，调用方下一轮不再重复关。
     */
    @Synchronized fun shouldCloseProbeSession(nowMs: Long, preservePending: Boolean = false): Boolean {
        if (inUse || nowMs < requestedUntilMs) {
            // Explicit control ownership wins even while the observation channel is retained.
            // Never leave an old probe-close token behind a promoted user session.
            promoteProbe(nowMs)
            return false
        }
        // Wear/head tracking may keep the physical observation channel alive after a
        // read-only probe completed.  Peek in that state; consume the close token only
        // after the observation reason disappears.  A promoted control request still
        // clears the probe through promoteProbe(), so it can never be closed by this lane.
        if (probeSatisfied) {
            if (preservePending) return true
            probeSatisfied = false
            return true
        }
        if (probeUntilMs > 0L && nowMs >= probeUntilMs) {
            if (preservePending) return true
            finishProbe(probeUntilMs)
            return true
        }
        return false
    }

    /** null = ordinary/user-owned connection; zero = this probe may not connect anymore. */
    @Synchronized fun probeConnectBudgetMs(nowMs: Long, automaticConnection: Boolean = true): Long? = when {
        !automaticConnection && nowMs >= requestedUntilMs -> 0L
        probeSatisfied || probeStoppedOnDisconnect -> 0L
        probeUntilMs > 0L -> (probeUntilMs - nowMs).coerceAtLeast(0L)
        else -> null
    }

    /** A completed probe retained for wear has no further deadline until an event or liveness poll. */
    @Synchronized fun probeWaitBudgetMs(nowMs: Long, retainedObservation: Boolean): Long? =
        probeConnectBudgetMs(nowMs)?.takeUnless { retainedObservation && it == 0L }

    /** End only the probe's permission; neither ACL nor control-drop grace can reopen it. */
    private fun finishProbe(nowMs: Long) {
        probeUntilMs = 0L
        linkUpAtMs = 0L
        lastDropAtMs = 0L
        probeCooldownUntilMs = nowMs + probeCooldownMs
        // Finishing the budget is not evidence that any battery packet arrived.
        probeFinishedAtMs = 0L
    }

    private fun promoteProbe(nowMs: Long) {
        if (probeUntilMs > 0L || probeSatisfied) {
            probeUntilMs = 0L
            probeSatisfied = false
            probeCooldownUntilMs = maxOf(probeCooldownUntilMs, nowMs + probeCooldownMs)
        }
        probeStoppedOnDisconnect = false
        probeFinishedAtMs = 0L
    }

    /** 刚收到探针电量并让出通道；超时和取消不能显示「电量已同步」。 */
    @Synchronized fun probeRecentlyFinished(nowMs: Long): Boolean =
        probeFinishedAtMs > 0L && nowMs - probeFinishedAtMs < 10_000L

    @Synchronized fun lastDropReason(): LinkDropReason = lastDropReason

    @Synchronized fun lastDropAtMs(): Long = lastDropAtMs

    @Synchronized fun isCancelled(): Boolean = blocked

    @Synchronized fun isRecoveryStopped(): Boolean = recoveryStopped

    @Synchronized fun recoveryAttempts(): Int = consecutiveFailures

    /** 一次新的授权：允许重开、清掉停手与失败计数。 */
    private fun authorize() {
        blocked = false
        recoveryStopped = false
        consecutiveFailures = 0
        recoveryStartedAtMs = 0L
    }
}
