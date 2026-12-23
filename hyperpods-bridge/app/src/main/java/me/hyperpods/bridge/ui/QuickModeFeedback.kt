package me.hyperpods.bridge.ui

import me.hyperpods.bridge.ListeningModePresentation
import me.hyperpods.bridge.NoiseMode

/** The selected mode is always a headset report; accepting a request only adds pending feedback. */
internal class QuickModeFeedback {
    var selected: Int? = null
        private set
    var pending: Int? = null
        private set
    var failed = false
        private set
    private var session = ""
    private var deadlineMs = 0L

    fun requested(mode: Int, accepted: Boolean, nowMs: Long) {
        pending = mode.takeIf { accepted && it in NoiseMode.OFF..NoiseMode.ADAPTIVE }
        failed = pending == null
        deadlineMs = nowMs + ListeningModePresentation.GRACE_MS
    }

    fun observe(connected: Boolean, address: String, reported: Int, status: String?, nowMs: Long) {
        if (!connected || address.isBlank()) { clear(); return }
        if (session.isNotEmpty() && session != address) clear()
        session = address
        selected = reported.takeIf { it in NoiseMode.OFF..NoiseMode.ADAPTIVE }
        val target = pending
        if (target == null) {
            // 请求已经结束（成功/超时/断连清空）之后，失败标记不能一直挂着：只要来一条**没有
            // 失败标记**的新推送就复位。原先是直接 return，于是任何一次失败都会让面板长期显示
            // 「模式未确认」—— 即使高亮早就跟上了，直到用户再点一次或断连。
            if (!ListeningModePresentation.requestFailed(status)) failed = false
            return
        }
        when {
            ListeningModePresentation.requestFailed(status) -> { pending = null; failed = true }
            // The service keeps this status until its scheduler sees a fresh session/sequence readback.
            status?.startsWith("Changing noise mode:") != true && selected == target -> pending = null
            nowMs >= deadlineMs -> { pending = null; failed = true }
        }
    }

    fun clear() {
        selected = null
        pending = null
        failed = false
        session = ""
        deadlineMs = 0L
    }
}
