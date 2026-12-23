package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.AdaptiveStrengthReadback

/**
 * 强度控件的显示状态。
 *
 * 2026-10-15 用户实测后改的口径：**耳机不会为每次写入回报 0x2E**，所以旧版"等回报、超时退回旧值并
 * 打一行「耳机未确认」"在真机上表现为：拖完等 6 秒 → 滑块弹回原处 + 一行报错。而用户已经确认
 * 强度和方向其实都生效了（系统页与 App 都能听出变化）。于是改成**目标值与物理回报分开**：
 *   · 写入被接受 → 立刻按用户选的值显示，并**一直保留**（不再回退）；
 *   · 只要耳机真的报了一个**更新的**观测值，就以设备为准（local 让位）；
 *   · 写入被拒 → 立刻回到已知值（rejected），这才是真的没生效。
 * 于是不再有"未确认"这个错误态，也不再需要 6 秒的等待。
 */
internal class AdaptiveStrengthFeedback {
    enum class Phase { UNKNOWN, EDITOR, REPORTED, PENDING }
    data class Display(val value: Int, val reported: Int?, val phase: Phase)
    private data class Request(
        val target: Int,
        val startedAt: Long,
        val baseline: AdaptiveStrengthReadback
    )

    private var report = AdaptiveStrengthReadback()
    private var request: Request? = null
    private var fallback: Int? = null
    private var requestGeneration = 0L

    /** 本地已接受的目标值：耳机不回报时也继续显示它，直到出现更新的物理观测。 */
    private var local: Int? = null

    /** 记录 local 时的物理观测序号：比它更新的观测才算"设备说话了"。 */
    private var localBaselineSequence = -1L
    @get:Synchronized val isPending get() = request != null

    @Synchronized fun begin(value: Int, previousDisplay: Int, now: Long): Long {
        require(value in 0..100)
        // A live drag can submit many targets before the first physical report.
        // Never promote its previous provisional target into the fallback.
        if (fallback == null) fallback = previousDisplay.coerceIn(0, 100)
        request = Request(value, now, report)
        // 用户的选择立刻生效并保留：耳机不回报也照样显示它（见类注释）。
        local = value
        localBaselineSequence = report.sequence
        return ++requestGeneration
    }

    /** 写入被服务端拒绝：这才是"没生效"，立刻回到已知值。 */
    @Synchronized fun rejected(expectedGeneration: Long) {
        // A detached editor's Binder call may finish after a replacement editor writes.
        if (expectedGeneration != requestGeneration) return
        request = null
        local = null
        localBaselineSequence = -1L
    }

    /** Returns whether a fresh physical observation changed the displayed state. */
    @Synchronized fun observe(next: AdaptiveStrengthReadback): Boolean {
        if (next.sessionId <= 0 || next.sequence <= 0 || next.strength !in 0..100) return false
        if (next.sessionId < report.sessionId ||
            (next.sessionId == report.sessionId && next.sequence <= report.sequence)) return false
        if (report.sessionId > 0 && next.sessionId != report.sessionId) {
            clear()
        }
        report = next
        val pending = request
        // 没有在途请求时，一个更新的物理观测就是设备现状 → 本地目标让位（例如在 iOS 上改过强度）。
        if (pending == null && local != null && next.sequence > localBaselineSequence) {
            local = null
            localBaselineSequence = -1L
        }
        // 有在途请求时：只有"设备在我们写入之后报了**同一个值**"才算确认；报别的值不动本地选择
        // （那多半是上一次写入的迟到回报，见 AdaptiveStrengthFeedbackTest.newerIntentSupersedes…）。
        if (pending != null &&
            (pending.baseline.sessionId == 0L || next.sessionId == pending.baseline.sessionId) &&
            next.sequence > pending.baseline.sequence && next.observedAtMs >= pending.startedAt &&
            next.strength == pending.target
        ) {
            request = null
        }
        return true
    }

    @Synchronized fun display(legacyValue: Int, now: Long): Display {
        // 过了确认窗口就不再显示"正在确认…"，但**保留用户选的值**（不再回退到旧回报）。
        request?.let { if (now - it.startedAt !in 0 until CONFIRM_MS) request = null }
        val known = report.strength.takeIf { report.sessionId > 0 && it in 0..100 }
        val phase = when {
            request != null -> Phase.PENDING
            local != null && local != known -> Phase.EDITOR
            known != null -> Phase.REPORTED
            else -> Phase.UNKNOWN
        }
        return Display(request?.target ?: local ?: known ?: fallback ?: legacyValue.coerceIn(0, 100),
            known, phase)
    }

    @Synchronized fun clear() {
        requestGeneration++
        report = AdaptiveStrengthReadback()
        request = null
        fallback = null
        local = null
        localBaselineSequence = -1L
    }

    /** 从"正在确认…"到恢复常显的窗口。旧值 6000ms 真机上表现为"拖完要等 6 秒"。 */
    companion object { const val CONFIRM_MS = 1200L }
}
