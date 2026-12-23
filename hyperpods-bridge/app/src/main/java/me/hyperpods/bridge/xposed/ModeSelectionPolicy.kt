package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode

/** A UI-only grace period; device reports must never cause a protocol write. */
internal object ModeSelectionPolicy {
    fun deferReport(pending: Int?, requestedAt: Long, reported: Int, now: Long, graceMs: Long): Boolean =
        pending != null && pending != reported && now - requestedAt < graceMs

    /** 服务已经明确判定的失败类型。 */
    enum class Failure { UNCONFIRMED, SEND_FAILED }

    /**
     * 这个失败该不该说给用户听。
     *
     * 只认**服务自己给出的结论**（[me.hyperpods.bridge.ListeningModePresentation]），不在注入侧
     * 另造一套"我觉得失败了"的判断 —— 误判比对失败不作声更糟（见 retractions R17）。
     * 手上没有本地待确认的那次点击就不提示：那只是页面打开时读到的历史状态，不是这次操作。
     */
    fun failureToAnnounce(status: String?, pending: Int?): Failure? {
        if (pending == null) return null
        return when (status) {
            me.hyperpods.bridge.ListeningModePresentation.SEND_FAILED_STATUS -> Failure.SEND_FAILED
            me.hyperpods.bridge.ListeningModePresentation.UNCONFIRMED_STATUS -> Failure.UNCONFIRMED
            else -> null
        }
    }

    /**
     * Which mode the noise-control row may show right now.
     *
     * A disconnected headset has no true mode to show, so nothing is invented for it. While
     * connected, a valid optimistic tap (0..3) that is still inside its grace window - measured
     * from its request time, and only for a non-negative age below the window - stands in for the
     * not-yet-confirmed mode, even before the service has reported anything. Everywhere else the
     * row falls back to a valid reported mode, or to nothing.
     */
    fun displayMode(
        connected: Boolean,
        reported: Int?,
        pending: Int?,
        requestedAt: Long,
        now: Long,
        graceMs: Long
    ): Int? {
        return me.hyperpods.bridge.ListeningModePresentation.display(
            connected, reported, pending, requestedAt, now, graceMs
        )
    }
}
